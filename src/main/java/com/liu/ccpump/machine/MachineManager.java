package com.liu.ccpump.machine;

import com.liu.ccpump.CustomCropsPumpPlugin;
import com.liu.ccpump.config.ConfigManager;
import com.liu.ccpump.config.MachineConfig;
import com.liu.ccpump.data.BlockKey;
import com.liu.ccpump.data.MachineData;
import com.liu.ccpump.gui.MachineGui;
import com.liu.ccpump.listener.MachineDropListener;
import net.momirealms.customcrops.api.core.Registries;
import net.momirealms.customcrops.api.core.ExistenceForm;
import net.momirealms.customcrops.api.core.mechanic.crop.CropConfig;
import net.momirealms.customcrops.api.core.world.CustomCropsWorld;
import net.momirealms.customcrops.api.core.world.Pos3;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.Container;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 三台机器的生命周期与公共逻辑。
 *
 * <p>机器是 **CraftEngine 自定义方块**，不是实体：数据跟着方块坐标走，
 * 存在自己的 SQLite 库里（{@code machines} 表），和 CustomCrops 的方块状态无关。
 * 放置/破坏由 {@code MachineBlock} 转发进来，右键开界面由
 * {@code MachineInteractListener} 在 LOWEST 拦下。
 *
 * <p>每种机器“一个周期干什么”交给 {@link MachineBehavior}，这里只负责：
 * 周期调度、动力扣减、仓储写入、掉落捕获、失效校验、持久化。
 */
public final class MachineManager {

    /** CustomCrops 的掉落动作会晚一两个 tick 才触发，等这么久还没等到就不再认领。 */
    private static final long PENDING_DROP_TICKS = 8L;

    private final CustomCropsPumpPlugin plugin;
    private final ConfigManager config;
    private final MachineGui gui;

    private final Map<BlockKey, MachineData> machines = new LinkedHashMap<>();
    private final Map<BlockKey, PendingDrop> pendingDrops = new LinkedHashMap<>();
    private final ReplantQueue pendingReplants = new ReplantQueue();
    private final List<PendingCleanup> pendingCleanups = new ArrayList<>();

    private long tick;
    private long lastValidate;
    private long profileSamples;
    private long profileTickTotalNanos;
    private long profileTickMaxNanos;
    private long profileSaveCount;
    private long profileSaveTotalNanos;

    public MachineManager(CustomCropsPumpPlugin plugin, ConfigManager config) {
        this.plugin = plugin;
        this.config = config;
        this.gui = new MachineGui(plugin);
    }

    public CustomCropsPumpPlugin plugin() {
        return plugin;
    }

    public MachineGui gui() {
        return gui;
    }

    public void warn(String message) {
        plugin.getLogger().warning(message);
    }

    public void debug(java.util.function.Supplier<String> message) {
        plugin.debug(message);
    }

    // ------------------------------------------------------------------
    // 轻量性能统计（/ccpump profile）
    // ------------------------------------------------------------------

    public void recordTick(long nanos) {
        profileSamples++;
        profileTickTotalNanos += Math.max(0L, nanos);
        profileTickMaxNanos = Math.max(profileTickMaxNanos, nanos);
    }

    public void recordSave(long nanos) {
        profileSaveCount++;
        profileSaveTotalNanos += Math.max(0L, nanos);
    }

    public long profileSamples() {
        return profileSamples;
    }

    public double profileTickAverageMicros() {
        return profileSamples <= 0 ? 0.0D
                : profileTickTotalNanos / 1000.0D / profileSamples;
    }

    public double profileTickMaxMicros() {
        return profileTickMaxNanos / 1000.0D;
    }

    public long profileSaveCount() {
        return profileSaveCount;
    }

    public double profileSaveAverageMillis() {
        return profileSaveCount <= 0 ? 0.0D
                : profileSaveTotalNanos / 1_000_000.0D / profileSaveCount;
    }

    public void resetProfile() {
        profileSamples = 0;
        profileTickTotalNanos = 0;
        profileTickMaxNanos = 0;
        profileSaveCount = 0;
        profileSaveTotalNanos = 0;
    }

    /**
     * 机器调度已改为每 server tick 跑一次，这里直接返回 tick 数。
     *
     * <p>保留方法名是为了让配置项（cycle、validate-interval 等）继续以 tick 为单位，
     * 不再受 tick-interval 粗粒度循环的取整影响。
     */
    public long cycles(long ticks) {
        return Math.max(1L, ticks);
    }

    // ------------------------------------------------------------------
    // 放置 / 破坏 / 交互
    // ------------------------------------------------------------------

    /** CraftEngine 方块放下后由 {@code MachineBlock} 调进来。 */
    public void place(Location location, String itemId, Player placer) {
        MachineConfig machineConfig = config.machineByItem(itemId);
        if (machineConfig == null) {
            warn("未配置的机器物品 ID: " + itemId);
            return;
        }
        BlockKey key = BlockKey.of(location);
        MachineData existing = machines.get(key);
        if (existing != null && existing.typeKey().equals(machineConfig.key())) {
            return;
        }
        MachineData machine = new MachineData(key, machineConfig.key(),
                new ItemStack[machineConfig.bufferSlots()], 0, 0, true);
        if (placer != null) {
            machine.owner(placer.getUniqueId(), placer.getName());
        }
        // 新放置的机器也随机错开第一个周期，避免同一秒一大批机器同时扫描。
        long interval = cycles(machineConfig.cycle());
        machine.nextTick(tick + (interval <= 1 ? 1 : ThreadLocalRandom.current().nextLong(1, interval + 1)));
        machines.put(key, machine);
        debug(() -> "放置" + machineConfig.kind().displayName() + " @ " + key);
        if (machineConfig.needsWater()) {
            // 洒水机是水管网络的一个接口：拓扑变了，让相邻水管换模型、水泵重建管网
            plugin.pumpManager().invalidateNetworks();
            plugin.pumpManager().schedulePipeRefresh(key);
        }
    }

    /**
     * 方块被拆掉：记录删除，界面关闭，仓储里的东西掉在原地。
     *
     * <p>机器本体由 CraftEngine 的战利品表掉回来（每种机器只有一个方块 ID），
     * 这里只负责仓储内容，避免玩家拆机器时把里面的收获物/肥料一起弄丢。
     */
    public void breakAt(Location location) {
        breakAt(BlockKey.of(location));
    }

    public void breakAt(BlockKey key) {
        MachineData machine = machines.remove(key);
        gui.closeViewers(key);
        if (machine == null) {
            return;
        }
        MachineConfig machineConfig = config.machine(machine.typeKey());
        if (machineConfig != null && machineConfig.needsWater()) {
            // 少了一个取水点：相邻水管的模型和水泵的管网都要重算
            plugin.pumpManager().invalidateNetworks();
            plugin.pumpManager().schedulePipeRefresh(key);
        }
        World world = Bukkit.getWorld(key.world());
        if (world == null) {
            return;
        }
        Location dropAt = key.toLocation(world).add(0.5D, 0.5D, 0.5D);
        for (ItemStack stack : machine.buffer()) {
            if (stack == null || stack.getType().isAir() || stack.getAmount() <= 0) {
                continue;
            }
            dropAt(world, dropAt, stack);
        }
        machine.clearBuffer();
    }

    public boolean isMachineBlock(Location location) {
        BlockKey key = BlockKey.of(location);
        if (machines.containsKey(key)) {
            return true;
        }
        String itemId = blockId(location);
        return itemId != null && config.machineByItem(itemId) != null;
    }

    public MachineData machineAt(BlockKey key) {
        return machines.get(key);
    }

    /** 命令/调试用：传坐标，记录丢了也会按 CustomCrops 方块 ID 补登记。 */
    public MachineData machineAt(Location location) {
        return ensure(location);
    }

    public void interact(Player player, Location location) {
        MachineData machine = ensure(location);
        if (machine == null) {
            return;
        }
        if (!canUse(player, machine)) {
            config.messages().send(player, "machine-not-owner");
            return;
        }
        // 玩家刚打开或操作过，取消空闲退避，下一 tick 就重新评估（例如刚清完仓储）。
        machine.idleStreak(0);
        machine.nextTick(Math.min(machine.nextTick(), tick + 1));
        gui.open(player, machine);
    }

    /** 归属 + 信任名单 + 全局 use 权限的统一检查。旧机器没有主人时保持公开。 */
    public boolean canUse(Player player, MachineData machine) {
        if (player == null || machine == null) {
            return false;
        }
        if (player.hasPermission("customcropspump.admin")
                || player.hasPermission("customcropspump.bypass")) {
            return true;
        }
        if (!config.ownershipEnabled() || machine.owner() == null) {
            return player.hasPermission("customcropspump.use");
        }
        return machine.isTrusted(player.getUniqueId())
                && player.hasPermission("customcropspump.use");
    }

    public boolean canUse(Player player, Location location) {
        if (player == null) {
            return false;
        }
        MachineData machine = machines.get(BlockKey.of(location));
        if (machine == null) {
            return true;
        }
        return canUse(player, machine);
    }

    /**
     * 这个位置是不是“用水机器”（水箱容量 &gt; 0，能当水管网络的终点）。
     *
     * <p>先查内存记录（绝大多数情况一击命中），查不到再读一次方块 ID：
     * 记录丢了但方块还在时（换库、崩服），管道依然能接上去，不用玩家先右键自愈。
     */
    public boolean isWaterMachine(BlockKey key) {
        MachineData machine = machines.get(key);
        if (machine != null) {
            MachineConfig machineConfig = config.machine(machine.typeKey());
            return machineConfig != null && machineConfig.needsWater();
        }
        World world = Bukkit.getWorld(key.world());
        if (world == null || !world.isChunkLoaded(key.x() >> 4, key.z() >> 4)) {
            return false;
        }
        String itemId = blockId(key.toLocation(world));
        MachineConfig machineConfig = itemId == null ? null : config.machineByItem(itemId);
        return machineConfig != null && machineConfig.needsWater();
    }

    /**
     * 水管网络往机器水箱里灌水（不消耗水桶、不发消息）。
     *
     * @return 实际灌进去的水量，0 表示这台机器不需要水或者已经满了
     */
    public int fillFromNetwork(BlockKey key, int amount) {
        if (amount <= 0) {
            return 0;
        }
        MachineData machine = machines.get(key);
        if (machine == null) {
            return 0;
        }
        MachineConfig machineConfig = config.machine(machine.typeKey());
        if (machineConfig == null || !machineConfig.needsWater()) {
            return 0;
        }
        int space = machineConfig.water().capacity() - machine.water();
        if (space <= 0) {
            return 0;
        }
        int give = Math.min(space, amount);
        machine.water(machine.water() + give);
        machine.lastNetworkFill(System.currentTimeMillis());
        return give;
    }

    /** 记录丢了（换库/崩服）但方块还在时，补一条空记录，至少界面能开。 */
    private MachineData ensure(Location location) {
        BlockKey key = BlockKey.of(location);
        MachineData machine = machines.get(key);
        if (machine != null) {
            return machine;
        }
        String itemId = blockId(location);
        MachineConfig machineConfig = itemId == null ? null : config.machineByItem(itemId);
        if (machineConfig == null) {
            return null;
        }
        machine = new MachineData(key, machineConfig.key(),
                new ItemStack[machineConfig.bufferSlots()], 0, 0, true);
        long interval = cycles(machineConfig.cycle());
        machine.nextTick(tick + (interval <= 1 ? 1 : ThreadLocalRandom.current().nextLong(1, interval + 1)));
        machines.put(key, machine);
        debug(() -> "补登记机器 @ " + key);
        return machine;
    }

    // ------------------------------------------------------------------
    // 主循环
    // ------------------------------------------------------------------

    public void tick() {
        tick++;
        gui.tick();
        if (!machines.isEmpty()) {
            for (MachineData machine : new ArrayList<>(machines.values())) {
                try {
                    tickMachine(machine);
                } catch (Throwable throwable) {
                    warn("机器 " + machine.key() + " 工作异常: " + throwable);
                }
            }
        }
        long validateInterval = cycles(Math.max(1L, config.validateInterval()));
        if (tick - lastValidate >= validateInterval) {
            lastValidate = tick;
            validate();
        }
        sweepPendingDrops();
        tickReplants();
        tickCleanups();
    }

    private void tickMachine(MachineData machine) {
        if (machine.nextTick() > tick) {
            return;
        }
        MachineConfig machineConfig = config.machine(machine.typeKey());
        if (machineConfig == null) {
            return;
        }
        World world = Bukkit.getWorld(machine.key().world());
        if (world == null) {
            return;
        }
        BlockKey key = machine.key();
        if (!world.isChunkLoaded(key.x() >> 4, key.z() >> 4)) {
            machine.statusReason("chunk-unloaded");
            return;
        }
        if (machine.bufferSlots() != machineConfig.bufferSlots()) {
            gui.closeViewers(key);
            if (machines.get(key) != machine) return;
            resizeBuffer(machine, machineConfig.bufferSlots(), world);
        }
        long interval = cycles(machineConfig.cycle());
        machine.nextTick(tick + interval);
        if (!machine.enabled()) {
            applyStatus(machine, machineConfig, "disabled");
            return;
        }
        // 界面开着的时候以界面为准，先把玩家刚放进去的肥料等同步回机器。
        gui.syncFromView(machine);
        pushToAdjacent(machine, machineConfig);
        int budget = budget(machine, machineConfig);
        if (budget <= 0) {
            applyStatus(machine, machineConfig, "no-charge");
            machine.idleStreak(0);
            return;
        }
        MachineBehavior behavior = MachineBehaviors.of(machineConfig.kind());
        if (behavior == null) {
            return;
        }
        int actions = behavior.run(new MachineContext(this, machine, machineConfig, world, tick,
                Math.min(budget, machineConfig.maxPerCycle())));
        if (actions > 0) {
            int fuelUsed = consume(machine, machineConfig, actions);
            machine.recordWork(actions, fuelUsed);
            applyStatus(machine, machineConfig, "working");
            return;
        }

        String reason = idleReason(machine, machineConfig);
        applyStatus(machine, machineConfig, reason);
        if (config.idleBackoff() && "no-target".equals(reason)) {
            int streak = machine.idleStreak() + 1;
            machine.idleStreak(streak);
            if (streak >= 3) {
                int shift = Math.min(3, streak - 2);
                long delay = Math.min(interval * (1L << shift), Math.max(interval, 200L));
                machine.nextTick(tick + delay);
            }
        } else {
            machine.idleStreak(0);
        }
    }

    /** 给 GUI / 状态提示用的空闲原因；只在确实没做任何动作时调用。 */
    private String idleReason(MachineData machine, MachineConfig machineConfig) {
        return switch (machineConfig.kind()) {
            case SPRINKLER -> machine.water() <= 0 ? "no-water" : "no-target";
            case FERTILIZER -> hasFertilizer(machine) ? "no-target" : "no-fertilizer";
            case HARVESTER -> machineConfig.options().pauseWhenFull() && machine.isFull()
                    ? "buffer-full" : "no-target";
        };
    }

    private boolean hasFertilizer(MachineData machine) {
        for (ItemStack stack : machine.buffer()) {
            if (stack == null || stack.getType().isAir() || stack.getAmount() <= 0) {
                continue;
            }
            try {
                String id = plugin.customCrops().getItemManager().id(stack);
                if (id != null && Registries.ITEM_TO_FERTILIZER.get(id) != null) {
                    return true;
                }
            } catch (Throwable ignored) {
                return false;
            }
        }
        return false;
    }

    private void applyStatus(MachineData machine, MachineConfig machineConfig, String reason) {
        String previous = machine.statusReason();
        machine.statusReason(reason);
        if (reason.equals(previous) || !isProblemStatus(reason)
                || !machineConfig.options().notifyOwner() || machine.owner() == null) {
            return;
        }
        long now = System.currentTimeMillis();
        if (!machine.canNotify(now, config.notifyCooldownMillis())) {
            return;
        }
        Player owner = Bukkit.getPlayer(machine.owner());
        if (owner == null || !owner.isOnline()) {
            return;
        }
        config.messages().send(owner, "machine-status-notify",
                "machine", machineConfig.kind().displayName(),
                "reason", config.messages().text("machine-status-" + reason));
        machine.markNotified(now);
    }

    private static boolean isProblemStatus(String reason) {
        return "no-charge".equals(reason) || "no-water".equals(reason)
                || "buffer-full".equals(reason) || "no-fertilizer".equals(reason);
    }

    /** 本周期还能做几次动作：动力 / 每次消耗，向下取整。 */
    public int budget(MachineData machine, MachineConfig machineConfig) {
        if (machineConfig.infiniteCharge()) {
            return machineConfig.maxPerCycle();
        }
        int perAction = Math.max(1, machineConfig.chargePerAction());
        return machine.charge() / perAction;
    }

    public int consume(MachineData machine, MachineConfig machineConfig, int actions) {
        if (machineConfig.infiniteCharge() || actions <= 0) {
            return 0;
        }
        int before = machine.charge();
        machine.charge(Math.max(0, before - actions * machineConfig.chargePerAction()));
        return Math.max(0, before - machine.charge());
    }

    /** 定期校验方块还在不在（爆炸、WorldEdit、别的插件拆掉的情况）。 */
    private void validate() {
        Iterator<Map.Entry<BlockKey, MachineData>> iterator = machines.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<BlockKey, MachineData> entry = iterator.next();
            MachineData machine = entry.getValue();
            World world = Bukkit.getWorld(machine.key().world());
            if (world == null) {
                continue;
            }
            BlockKey key = machine.key();
            if (!world.isChunkLoaded(key.x() >> 4, key.z() >> 4)) {
                continue;
            }
            MachineConfig machineConfig = config.machine(machine.typeKey());
            if (machineConfig == null) {
                continue;
            }
            if (!isStillThere(key, world, machineConfig)) {
                iterator.remove();
                gui.closeViewers(key);
                debug(() -> "机器已消失，清理记录 @ " + key);
            }
        }
    }

    private boolean isStillThere(BlockKey key, World world, MachineConfig machineConfig) {
        String itemId = blockId(key.toLocation(world));
        return machineConfig.item().equals(itemId);
    }

    private String blockId(Location location) {
        try {
            return plugin.customCrops().getItemManager().id(location, ExistenceForm.BLOCK);
        } catch (Throwable throwable) {
            return null;
        }
    }

    // ------------------------------------------------------------------
    // 仓储 / 掉落
    // ------------------------------------------------------------------

    /**
     * 把收获物写进机器。
     *
     * <p>界面开着时直接写进界面（玩家能立刻看到），否则写进机器自身；
     * 实在塞不下的部分掉在机器脚下，绝不静默丢弃。
     */
    public void store(MachineData machine, MachineConfig machineConfig, ItemStack stack) {
        if (stack == null || stack.getType().isAir()) {
            return;
        }
        machine.dirty(true);
        ItemStack leftover;
        if (gui.hasViewer(machine.key())) {
            leftover = gui.insertIntoView(machine, stack);
        } else {
            leftover = machine.add(stack);
        }
        if (leftover != null && leftover.getAmount() > 0) {
            World world = Bukkit.getWorld(machine.key().world());
            if (world != null) {
                dropAt(world, machine.key().toLocation(world).add(0.5D, 1.0D, 0.5D), leftover);
            }
        }
    }

    /**
     * 把仓储里的物品推到六个方向相邻的容器（箱子、桶、漏斗等）。
     *
     * <p>界面开着时直接跳过：界面是同一份数据的第二个视图，机器这边偷偷移走物品会被
     * 下一轮的 {@code syncFromView} 又写回来，造成复制。自动输出只处理真实仓储。
     */
    private void pushToAdjacent(MachineData machine, MachineConfig machineConfig) {
        if (!machineConfig.options().autoOutput() || !machineConfig.hasBuffer()
                || gui.hasViewer(machine.key())) {
            return;
        }
        ItemStack[] buffer = machine.buffer();
        if (!hasOutput(buffer)) {
            return;
        }
        World world = Bukkit.getWorld(machine.key().world());
        if (world == null) {
            return;
        }
        Location center = machine.key().toLocation(world);
        int[][] offsets = {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}};
        boolean movedAny = false;
        for (int[] offset : offsets) {
            Block block = world.getBlockAt(center.getBlockX() + offset[0],
                    center.getBlockY() + offset[1], center.getBlockZ() + offset[2]);
            if (!(block.getState() instanceof Container container)) {
                continue;
            }
            Inventory inventory = container.getInventory();
            for (int index = 0; index < buffer.length; index++) {
                ItemStack stack = buffer[index];
                if (stack == null || stack.getType().isAir() || stack.getAmount() <= 0) {
                    continue;
                }
                ItemStack offered = stack.clone();
                Map<Integer, ItemStack> leftover = inventory.addItem(offered);
                int left = 0;
                for (ItemStack rest : leftover.values()) {
                    left += rest.getAmount();
                }
                int moved = stack.getAmount() - left;
                if (moved <= 0) {
                    continue;
                }
                if (left <= 0) {
                    buffer[index] = null;
                } else {
                    stack.setAmount(left);
                }
                movedAny = true;
            }
        }
        if (movedAny) {
            machine.dirty(true);
        }
    }

    static boolean hasOutput(ItemStack[] buffer) {
        for (ItemStack stack : buffer) {
            if (stack != null && stack.getAmount() > 0 && !stack.getType().isAir()) return true;
        }
        return false;
    }

    /**
     * 收割成功后登记一次自动补种。CustomCrops 的掉落动作会晚一两个 tick 才把种子
     * 送进仓储，所以不在这里立刻找种子，而是几 tick 后带着重试地找。
     */
    public void scheduleReplant(Location location, MachineData machine, CropConfig cropConfig) {
        if (machine == null || cropConfig == null || cropConfig.seeds() == null
                || cropConfig.seeds().isEmpty()) {
            return;
        }
        BlockKey locationKey = BlockKey.of(location);
        pendingReplants.schedule(new PendingReplant(machine, locationKey, cropConfig.id(),
                List.copyOf(cropConfig.seeds()), tick + 5, 0));
    }

    /**
     * 登记一次“收割后延迟清理”。不直接排 Bukkit 任务，由每 tick 的机器主循环
     * 批量处理，避免几百台机器收割时一秒排上百个调度任务。
     *
     * <p>延迟 2 tick：CustomCrops 的随机 tick 是异步的，它把 point 写到下一阶段后
     * 才排主线程的 sync 任务去换模型/执行 grow-actions。收割机刚好抢在它前面时，
     * 这个 sync 任务要等下一 tick 才会执行，清理必须比它更晚。
     */
    public void scheduleCleanup(World world, Pos3 pos, Set<String> expected) {
        if (world == null || expected == null || expected.isEmpty()) {
            return;
        }
        pendingCleanups.add(new PendingCleanup(world.getName(), pos, Set.copyOf(expected), tick + 2));
    }

    private void tickCleanups() {
        if (pendingCleanups.isEmpty()) {
            return;
        }
        Iterator<PendingCleanup> iterator = pendingCleanups.iterator();
        while (iterator.hasNext()) {
            PendingCleanup pending = iterator.next();
            if (pending.due() > tick) {
                continue;
            }
            iterator.remove();
            World world = Bukkit.getWorld(pending.world());
            if (world == null) {
                continue;
            }
            try {
                Pos3 pos = pending.pos();
                if (!world.isChunkLoaded(pos.x() >> 4, pos.z() >> 4)) {
                    continue;
                }
                CustomCropsWorld<?> customWorld = plugin.customCrops().getWorldManager()
                        .getWorld(world).orElse(null);
                if (customWorld == null || customWorld.getLoadedBlockState(pos).isPresent()) {
                    continue;
                }
                Location location = pos.toLocation(world);
                String blockId = plugin.customCrops().getItemManager()
                        .id(location, ExistenceForm.BLOCK);
                if (blockId == null || !pending.expected().contains(blockId)) {
                    continue;
                }
                plugin.customCrops().getItemManager().remove(location, ExistenceForm.ANY);
                customWorld.removeBlockState(pos);
                debug(() -> "收割机清掉延迟回写的方块 " + blockId + " @" + location);
            } catch (Throwable throwable) {
                warn("清理收割后的延迟回写失败: " + throwable);
            }
        }
    }

    private void tickReplants() {
        for (PendingReplant pending : pendingReplants.due(tick)) {
            // 前一个补种回调可能重新登记了该位置，旧任务不能覆盖新任务。
            if (!pendingReplants.take(pending)) continue;
            try {
                if (!tryReplant(pending) && pending.attempts() + 1 < 6) {
                    pendingReplants.retry(pending.retry(tick + 2));
                }
            } catch (Throwable throwable) {
                warn("自动补种 " + pending.location() + " 失败: " + throwable);
            }
        }
    }

    static final class ReplantQueue {
        private final Map<BlockKey, PendingReplant> byLocation = new LinkedHashMap<>();

        void schedule(PendingReplant pending) {
            byLocation.remove(pending.location());
            byLocation.put(pending.location(), pending);
        }

        List<PendingReplant> due(long tick) {
            if (byLocation.isEmpty()) return List.of();
            List<PendingReplant> result = new ArrayList<>();
            for (PendingReplant pending : byLocation.values()) {
                if (pending.due() <= tick) result.add(pending);
            }
            return result;
        }

        boolean take(PendingReplant pending) {
            if (byLocation.get(pending.location()) != pending) return false;
            byLocation.remove(pending.location());
            return true;
        }

        void retry(PendingReplant pending) {
            byLocation.putIfAbsent(pending.location(), pending);
        }
    }

    /** @return true 表示这件事已经结束（成功/被占/机器没了），false 表示稍后再试。 */
    private boolean tryReplant(PendingReplant pending) {
        MachineData machine = pending.machine();
        // 同坐标拆机重放后，旧任务不能从新机主的仓储扣种子。
        if (!pending.isCurrent(machines)) {
            return true;
        }
        World world = Bukkit.getWorld(pending.location().world());
        if (world == null) {
            return true;
        }
        BlockKey locationKey = pending.location();
        if (!world.isChunkLoaded(locationKey.x() >> 4, locationKey.z() >> 4)) {
            return true;
        }
        Location location = locationKey.toLocation(world);
        CustomCropsWorld<?> customWorld = plugin.customCrops().getWorldManager()
                .getWorld(world).orElse(null);
        if (customWorld == null) {
            return false;
        }
        Pos3 pos = Pos3.from(location);
        if (customWorld.getLoadedBlockState(pos).isPresent()) {
            return true;
        }
        if (!location.getBlock().getType().isAir() || gui.hasViewer(machine.key())) {
            return false;
        }
        ItemStack seed = takeSeed(machine, pending.seedIds());
        if (seed == null) {
            return false;
        }
        boolean placed;
        try {
            placed = plugin.customCrops().getAPI().placeCrop(location, pending.cropId(), 0);
        } catch (Throwable throwable) {
            placed = false;
        }
        if (!placed) {
            ItemStack leftover = pending.isCurrent(machines) ? machine.add(seed) : seed;
            if (leftover != null && leftover.getAmount() > 0) {
                dropAt(world, location.clone().add(0.5D, 1.0D, 0.5D), leftover);
            }
            machine.dirty(true);
            return true;
        }
        machine.dirty(true);
        debug(() -> "自动补种 " + pending.cropId() + " @" + location);
        return true;
    }

    private ItemStack takeSeed(MachineData machine, List<String> seedIds) {
        for (int index = 0; index < machine.buffer().length; index++) {
            ItemStack stack = machine.buffer()[index];
            if (stack == null || stack.getType().isAir() || stack.getAmount() <= 0) {
                continue;
            }
            String id;
            try {
                id = plugin.customCrops().getItemManager().id(stack);
            } catch (Throwable throwable) {
                return null;
            }
            if (!matchesSeed(id, seedIds)) {
                continue;
            }
            ItemStack seed = stack.clone();
            seed.setAmount(1);
            if (stack.getAmount() <= 1) {
                machine.buffer()[index] = null;
            } else {
                stack.setAmount(stack.getAmount() - 1);
            }
            machine.dirty(true);
            return seed;
        }
        return null;
    }

    private static boolean matchesSeed(String itemId, List<String> seedIds) {
        if (itemId == null || seedIds == null) {
            return false;
        }
        String actual = itemId.toLowerCase(Locale.ROOT);
        for (String raw : seedIds) {
            if (raw == null) {
                continue;
            }
            String wanted = raw.trim().toLowerCase(Locale.ROOT);
            if (wanted.equals(actual) || (!wanted.contains(":") && actual.endsWith(":" + wanted))) {
                return true;
            }
        }
        return false;
    }

    public void dropAt(World world, Location location, ItemStack stack) {
        if (stack == null || stack.getType().isAir()) {
            return;
        }
        world.dropItemNaturally(location, stack);
    }

    /** 收割前登记“这个位置的掉落归这台机器”，由 {@link MachineDropListener} 消费。 */
    public void expectDrop(Location location, MachineData machine) {
        pendingDrops.put(BlockKey.of(location), new PendingDrop(machine, tick + PENDING_DROP_TICKS));
    }

    /** 认领某个位置的掉落；没有登记或已过期返回 null。 */
    public MachineData takeDrop(Location location) {
        PendingDrop pending = pendingDrops.get(BlockKey.of(location));
        if (pending == null || pending.expires() < tick) {
            return null;
        }
        return pending.machine();
    }

    private void sweepPendingDrops() {
        pendingDrops.entrySet().removeIf(entry -> entry.getValue().expires() < tick);
    }

    // ------------------------------------------------------------------
    // 充能 / 加水（界面调用）
    // ------------------------------------------------------------------

    public int chargeWithFuel(Player player, MachineData machine, MachineConfig machineConfig,
                              Material material, int available) {
        if (machineConfig.infiniteCharge()) {
            config.messages().send(player, "machine-charge-disabled");
            return 0;
        }
        int space = machineConfig.chargeCapacity() - machine.charge();
        if (space <= 0) {
            config.messages().send(player, "machine-charge-full",
                    "charge", String.valueOf(machine.charge()),
                    "capacity", String.valueOf(machineConfig.chargeCapacity()));
            return 0;
        }
        if (config.isBlockedFuel(material)) {
            config.messages().send(player, "machine-fuel-blocked", "item", itemName(material));
            return 0;
        }
        Integer fuel = config.fuelValue(material);
        if (fuel == null || fuel <= 0) {
            config.messages().send(player, "machine-fuel-invalid", "item", itemName(material));
            return 0;
        }
        if (available <= 0) {
            return 0;
        }
        int consume = Math.min(available, 1 + (space - 1) / fuel);
        int amount = (int) Math.min(space, (long) consume * fuel);
        machine.charge(machine.charge() + amount);
        config.messages().send(player, "machine-charged",
                "amount", String.valueOf(amount),
                "charge", String.valueOf(machine.charge()),
                "capacity", String.valueOf(machineConfig.chargeCapacity()));
        return consume;
    }

    /** 界面上投一个水桶：加满能加的部分，返回是否真的加到了水。 */
    public boolean addWater(Player player, MachineData machine, MachineConfig machineConfig) {
        MachineConfig.Water water = machineConfig.water();
        if (water.capacity() <= 0) {
            return false;
        }
        int space = water.capacity() - machine.water();
        if (space <= 0) {
            config.messages().send(player, "machine-water-full",
                    "water", String.valueOf(machine.water()),
                    "capacity", String.valueOf(water.capacity()));
            return false;
        }
        int amount = Math.min(space, water.bucketAmount());
        machine.water(machine.water() + amount);
        config.messages().send(player, "machine-water-added",
                "amount", String.valueOf(amount),
                "water", String.valueOf(machine.water()),
                "capacity", String.valueOf(water.capacity()));
        return true;
    }

    private String itemName(Material material) {
        return material == null ? "未知物品"
                : material.name().toLowerCase(Locale.ROOT).replace('_', ' ');
    }

    // ------------------------------------------------------------------
    // 查询 / 持久化
    // ------------------------------------------------------------------

    public Collection<MachineData> machines() {
        return machines.values();
    }

    public int machineCount() {
        return machines.size();
    }

    public void addLoaded(MachineData machine) {
        // 扩容立即生效。缩容等原区块加载后再做，不能在读档时丢弃仓储尾部。
        MachineConfig machineConfig = config.machine(machine.typeKey());
        if (machineConfig != null && machine.bufferSlots() < machineConfig.bufferSlots()) {
            machine.resize(machineConfig.bufferSlots());
        }
        // 旧数据没有给 nextTick 存值，加载后默认 0；不处理的话重启后的第一 tick
        // 八百多台机器会一起到期扫描。这里给每台一个随机首周期，之后维持各自的相位。
        if (machine.nextTick() <= 0 && machineConfig != null) {
            long interval = cycles(machineConfig.cycle());
            machine.nextTick(tick + (interval <= 1 ? 1
                    : ThreadLocalRandom.current().nextLong(1, interval + 1)));
        }
        machines.put(machine.key(), machine);
    }

    /** 配置重载后按新配置调整仓储区大小，多出来的物品掉在原地。 */
    public void applyConfig() {
        gui.closeAll();
        for (MachineData machine : new ArrayList<>(machines.values())) {
            MachineConfig machineConfig = config.machine(machine.typeKey());
            if (machineConfig == null || machineConfig.bufferSlots() == machine.bufferSlots()) continue;
            resizeBuffer(machine, machineConfig.bufferSlots(), Bukkit.getWorld(machine.key().world()));
        }
    }

    private void resizeBuffer(MachineData machine, int slots, World world) {
        BlockKey key = machine.key();
        if (slots < machine.bufferSlots()
                && (world == null || !world.isChunkLoaded(key.x() >> 4, key.z() >> 4))) return;
        List<ItemStack> overflow = machine.resize(slots);
        machine.dirty(true);
        if (overflow.isEmpty()) return;
        Location location = key.toLocation(world).add(0.5D, 1.0D, 0.5D);
        for (ItemStack stack : overflow) dropAt(world, location, stack);
    }

    public void closeAllViews() {
        gui.closeAll();
    }

    private record PendingDrop(MachineData machine, long expires) {
    }

    record PendingReplant(MachineData machine, BlockKey location, String cropId,
                                  List<String> seedIds, long due, int attempts) {
        boolean isCurrent(Map<BlockKey, MachineData> machines) {
            return machines.get(machine.key()) == machine;
        }

        PendingReplant retry(long nextDue) {
            return new PendingReplant(machine, location, cropId, seedIds, nextDue, attempts + 1);
        }
    }

    private record PendingCleanup(String world, Pos3 pos, Set<String> expected, long due) {
    }
}

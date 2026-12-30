package com.liu.ccpump.gui;

import com.liu.ccpump.CustomCropsPumpPlugin;
import com.liu.ccpump.config.MachineConfig;
import com.liu.ccpump.config.MachineKind;
import com.liu.ccpump.data.BlockKey;
import com.liu.ccpump.data.MachineData;
import com.liu.ccpump.util.GuiItems;
import com.liu.ccpump.util.Messages;
import net.momirealms.customcrops.api.core.Registries;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;

import java.util.EnumSet;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 机器界面：三种机器共用一个界面，控制区固定，下面是各自的仓储区。
 *
 * <pre>
 *  0 开关    2 运行状态    4 动力    6 水箱/仓储    8 关闭
 *  9.. 仓储区（收割机=收获物，施肥机=肥料，洒水机没有）
 * </pre>
 *
 * <p>界面与机器的关系是“同一份数据的两个视图”：界面开着时以界面为准
 * （{@link #syncFromView} 在每次工作前把界面内容写回机器），机器产出时
 * 直接写进界面（{@link #insertIntoView}）。这样不会出现“界面里看到的和机器里的不一样”。
 *
 * <p>同一台机器只允许一个人打开界面：多个人同时打开会让仓储出现复制漏洞。
 */
public final class MachineGui {

    public static final int SLOT_TOGGLE = 0;
    public static final int SLOT_STATUS = 2;
    public static final int SLOT_CHARGE = 4;
    public static final int SLOT_INFO = 6;
    public static final int SLOT_CLOSE = 8;
    public static final int BUFFER_START = 9;

    /** 只出不进的仓储区允许的动作。 */
    private static final Set<InventoryAction> TAKE_ACTIONS = EnumSet.of(
            InventoryAction.PICKUP_ALL,
            InventoryAction.PICKUP_ONE,
            InventoryAction.PICKUP_HALF,
            InventoryAction.PICKUP_SOME,
            InventoryAction.MOVE_TO_OTHER_INVENTORY
    );

    /** 可以往仓储里放东西的动作（只有能输入的机器会用到）。 */
    private static final Set<InventoryAction> PLACE_ACTIONS = EnumSet.of(
            InventoryAction.PLACE_ALL,
            InventoryAction.PLACE_ONE,
            InventoryAction.PLACE_SOME,
            InventoryAction.SWAP_WITH_CURSOR
    );

    private final CustomCropsPumpPlugin plugin;
    private final Map<UUID, MachineGuiHolder> viewers = new HashMap<>();

    public MachineGui(CustomCropsPumpPlugin plugin) {
        this.plugin = plugin;
    }

    public static int size(MachineData machine) {
        // 无仓储时仅保留控制行。最后一行不足九格的部分仍由填充物封住。
        return BUFFER_START + ((machine.bufferSlots() + 8) / 9) * 9;
    }

    // ------------------------------------------------------------------
    // 打开 / 关闭 / 刷新
    // ------------------------------------------------------------------

    public void open(Player player, MachineData machine) {
        MachineConfig machineConfig = plugin.configManager().machine(machine.typeKey());
        if (machineConfig == null) {
            return;
        }
        closeViewers(machine.key());
        MachineGuiHolder holder = new MachineGuiHolder(machine);
        Inventory inventory = Bukkit.createInventory(holder, size(machine),
                GuiItems.component(plugin.configManager().messages().text("gui-machine-title",
                        "machine", machineConfig.kind().displayName())));
        holder.inventory(inventory);
        renderAll(holder, machine, machineConfig);
        player.openInventory(inventory);
        if (player.getOpenInventory().getTopInventory().getHolder() == holder) {
            viewers.put(player.getUniqueId(), holder);
        }
    }

    /** 主循环刷新：只重画控制区，仓储区不动（玩家可能正拿着东西）。 */
    public void tick() {
        if (viewers.isEmpty()) {
            return;
        }
        Iterator<Map.Entry<UUID, MachineGuiHolder>> iterator = viewers.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<UUID, MachineGuiHolder> entry = iterator.next();
            Player player = Bukkit.getPlayer(entry.getKey());
            MachineGuiHolder holder = entry.getValue();
            if (player == null || !player.isOnline()) {
                writeBuffer(holder);
                iterator.remove();
                continue;
            }
            if (player.getOpenInventory().getTopInventory().getHolder() != holder) {
                writeBuffer(holder);
                iterator.remove();
                continue;
            }
            MachineData machine = plugin.machineManager().machineAt(holder.key());
            MachineConfig machineConfig = machine == null ? null
                    : plugin.configManager().machine(machine.typeKey());
            if (machine == null || machineConfig == null || machine != holder.machine()) {
                writeBuffer(holder);
                iterator.remove();
                player.closeInventory();
                continue;
            }
            renderControls(holder, machine, machineConfig);
        }
    }

    /** 玩家关闭界面时调用：忘掉这个视图，之后产出直接写进机器。 */
    public void forget(Player player) {
        UUID id = player.getUniqueId();
        MachineGuiHolder holder = viewers.get(id);
        if (holder != null) finishView(id, holder);
    }

    void finishView(UUID id, MachineGuiHolder holder) {
        if (viewers.remove(id, holder)) writeBuffer(holder);
    }

    /** 关服时取出最后一次点击的结果，不主动关闭玩家的界面。 */
    public void syncAllViews() {
        for (MachineGuiHolder holder : List.copyOf(viewers.values())) writeBuffer(holder);
    }

    public boolean hasViewer(BlockKey key) {
        return viewerOf(key) != null;
    }

    private Map.Entry<UUID, MachineGuiHolder> viewerOf(BlockKey key) {
        for (Map.Entry<UUID, MachineGuiHolder> entry : viewers.entrySet()) {
            if (entry.getValue().key().equals(key)) {
                return entry;
            }
        }
        return null;
    }

    public void closeViewers(BlockKey key) {
        Map.Entry<UUID, MachineGuiHolder> entry = viewerOf(key);
        if (entry == null) {
            return;
        }
        UUID id = entry.getKey();
        MachineGuiHolder holder = entry.getValue();
        finishView(id, holder);
        Player player = Bukkit.getPlayer(id);
        if (player == null || !player.isOnline()) {
            return;
        }
        try {
            if (player.getOpenInventory().getTopInventory().getHolder() == holder) {
                player.closeInventory();
            }
        } catch (Throwable throwable) {
            plugin.getLogger().warning("关闭机器界面失败: " + throwable);
        }
    }

    public void closeAll() {
        for (UUID uuid : List.copyOf(viewers.keySet())) {
            Player player = Bukkit.getPlayer(uuid);
            MachineGuiHolder holder = viewers.get(uuid);
            if (holder == null) continue;
            finishView(uuid, holder);
            if (player == null) {
                continue;
            }
            try {
                if (player.getOpenInventory().getTopInventory().getHolder() == holder) {
                    player.closeInventory();
                }
            } catch (Throwable throwable) {
                plugin.getLogger().warning("关闭机器界面失败: " + throwable);
            }
        }
    }

    // ------------------------------------------------------------------
    // 界面与机器的同步
    // ------------------------------------------------------------------

    /** 把界面仓储区的内容写回机器（工作前调用）。 */
    public void syncFromView(MachineData machine) {
        Map.Entry<UUID, MachineGuiHolder> entry = viewerOf(machine.key());
        if (entry == null) {
            return;
        }
        Player player = Bukkit.getPlayer(entry.getKey());
        MachineGuiHolder holder = entry.getValue();
        if (player == null || holder.getInventory() == null) {
            return;
        }
        if (player.getOpenInventory().getTopInventory().getHolder() != holder) {
            return;
        }
        if (holder.machine() == machine) writeBuffer(holder);
    }

    // 视图绑定原对象，拆机或同坐标重放后禁止旧回调写到新机器。
    static void writeBuffer(MachineGuiHolder holder) {
        MachineData machine = holder.machine();
        Inventory inventory = holder.getInventory();
        if (machine == null || inventory == null) return;
        int slots = Math.min(machine.bufferSlots(), inventory.getSize() - BUFFER_START);
        for (int index = 0; index < slots; index++) {
            ItemStack stack = inventory.getItem(BUFFER_START + index);
            machine.buffer()[index] = stack == null || stack.getType().isAir() ? null : stack.clone();
        }
    }

    /**
     * 把物品塞进界面仓储区（界面开着时机器产出走这条路）。
     *
     * @return 塞不下的剩余部分
     */
    public ItemStack insertIntoView(MachineData machine, ItemStack stack) {
        Map.Entry<UUID, MachineGuiHolder> entry = viewerOf(machine.key());
        if (entry == null || entry.getValue().machine() != machine || entry.getValue().getInventory() == null) {
            return machine.add(stack);
        }
        Player viewer = Bukkit.getPlayer(entry.getKey());
        if (viewer == null || viewer.getOpenInventory().getTopInventory().getHolder() != entry.getValue()) {
            // 玩家已经关掉界面了：直接写进机器，别写进那个被丢弃的界面对象里
            return machine.add(stack);
        }
        Inventory inventory = entry.getValue().getInventory();
        int slots = Math.min(machine.bufferSlots(), inventory.getSize() - BUFFER_START);
        ItemStack remaining = stack.clone();
        for (int index = 0; index < slots && remaining.getAmount() > 0; index++) {
            ItemStack stored = inventory.getItem(BUFFER_START + index);
            if (stored == null || stored.getType().isAir() || !stored.isSimilar(remaining)) {
                continue;
            }
            int space = stored.getMaxStackSize() - stored.getAmount();
            if (space <= 0) {
                continue;
            }
            int move = Math.min(space, remaining.getAmount());
            stored.setAmount(stored.getAmount() + move);
            remaining.setAmount(remaining.getAmount() - move);
        }
        for (int index = 0; index < slots && remaining.getAmount() > 0; index++) {
            ItemStack stored = inventory.getItem(BUFFER_START + index);
            if (stored != null && !stored.getType().isAir()) {
                continue;
            }
            int move = Math.min(remaining.getMaxStackSize(), remaining.getAmount());
            ItemStack copy = remaining.clone();
            copy.setAmount(move);
            inventory.setItem(BUFFER_START + index, copy);
            remaining.setAmount(remaining.getAmount() - move);
        }
        syncFromView(machine);
        return remaining.getAmount() <= 0 ? null : remaining;
    }

    // ------------------------------------------------------------------
    // 点击
    // ------------------------------------------------------------------

    public void handleClick(Player player, MachineGuiHolder holder, InventoryClickEvent event) {
        MachineData machine = plugin.machineManager().machineAt(holder.key());
        MachineConfig machineConfig = machine == null ? null
                : plugin.configManager().machine(machine.typeKey());
        if (machine == null || machineConfig == null || machine != holder.machine()
                || viewers.get(player.getUniqueId()) != holder) {
            event.setCancelled(true);
            player.closeInventory();
            return;
        }
        if (!plugin.machineManager().canUse(player, machine)) {
            event.setCancelled(true);
            plugin.configManager().messages().send(player, "machine-not-owner");
            player.closeInventory();
            return;
        }
        Messages messages = plugin.configManager().messages();
        int raw = event.getRawSlot();
        int topSize = event.getView().getTopInventory().getSize();

        // 双击背包会跨整个窗口收集同类物品，必须挡住，避免吸走红石或水桶图标。
        if (event.getAction() == InventoryAction.COLLECT_TO_CURSOR) {
            event.setCancelled(true);
            return;
        }
        if (raw >= topSize) {
            if (!PowerButton.shiftClick(event)) return;
            event.setCancelled(true);
            ItemStack current = event.getCurrentItem();
            if (current == null || current.getType().isAir()) return;
            // 自定义肥料可能也使用红石等基础材质，优先沿用施肥机的入仓行为。
            if (validInput(machineConfig, current)) {
                ItemStack leftover = insertIntoView(machine, current);
                player.getInventory().setItem(event.getSlot(), leftover);
                renderControls(holder, machine, machineConfig);
            } else if (machineConfig.kind() == MachineKind.FERTILIZER
                    && plugin.configManager().fuelValue(current.getType()) == null
                    && !plugin.configManager().isBlockedFuel(current.getType())) {
                messages.send(player, "machine-fertilizer-invalid");
            } else {
                charge(player, holder, machineConfig, event);
            }
            return;
        }

        int bufferEnd = BUFFER_START + machine.bufferSlots();
        if (raw >= BUFFER_START && raw < bufferEnd) {
            if (!machineConfig.acceptsInput()) {
                if (!TAKE_ACTIONS.contains(event.getAction())) {
                    event.setCancelled(true);
                }
                syncLater(machine, holder);
                return;
            }
            boolean taking = TAKE_ACTIONS.contains(event.getAction());
            boolean placing = PLACE_ACTIONS.contains(event.getAction());
            if (!taking && !placing) {
                event.setCancelled(true);
                return;
            }
            if (placing && !validInput(machineConfig, event.getCursor())) {
                event.setCancelled(true);
                messages.send(player, "machine-fertilizer-invalid");
                return;
            }
            syncLater(machine, holder);
            return;
        }

        event.setCancelled(true);
        if (!PowerButton.ordinaryClick(event)) return;
        if (raw == SLOT_CLOSE) {
            player.closeInventory();
            return;
        }
        if (raw == SLOT_CHARGE) {
            charge(player, holder, machineConfig, event);
            return;
        }
        if (!player.hasPermission("customcropspump.use")) {
            messages.send(player, "no-permission");
            return;
        }
        if (raw == SLOT_TOGGLE) {
            machine.enabled(!machine.enabled());
            renderControls(holder, machine, machineConfig);
            return;
        }
        if (raw == SLOT_INFO && machineConfig.kind() == MachineKind.SPRINKLER) {
            handleWater(player, machine, machineConfig, event);
        }
    }

    /** 点击放行后延后一个 tick 再同步：事件里拿到的还是改之前的内容。 */
    private void syncLater(MachineData machine, MachineGuiHolder holder) {
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (plugin.machineManager().machineAt(holder.key()) != machine || !viewers.containsValue(holder)) return;
            syncFromView(machine);
            MachineConfig machineConfig = plugin.configManager().machine(machine.typeKey());
            if (machineConfig != null) {
                renderControls(holder, machine, machineConfig);
            }
        });
    }

    public void handleDrag(Player player, MachineGuiHolder holder, InventoryDragEvent event) {
        MachineData machine = plugin.machineManager().machineAt(holder.key());
        MachineConfig machineConfig = machine == null ? null
                : plugin.configManager().machine(machine.typeKey());
        if (machine == null || machineConfig == null || machine != holder.machine()
                || viewers.get(player.getUniqueId()) != holder) {
            event.setCancelled(true);
            return;
        }
        if (!plugin.machineManager().canUse(player, machine)) {
            event.setCancelled(true);
            return;
        }
        int topSize = event.getView().getTopInventory().getSize();
        boolean touchesTop = event.getRawSlots().stream().anyMatch(slot -> slot < topSize);
        if (!touchesTop) {
            return;
        }
        if (!machineConfig.acceptsInput()) {
            event.setCancelled(true);
            return;
        }
        int bufferEnd = BUFFER_START + machine.bufferSlots();
        boolean allInBuffer = event.getRawSlots().stream()
                .allMatch(slot -> slot >= BUFFER_START && slot < bufferEnd);
        boolean allValid = event.getNewItems().values().stream()
                .allMatch(stack -> validInput(machineConfig, stack));
        if (!allInBuffer || !allValid) {
            event.setCancelled(true);
            return;
        }
        syncLater(machine, holder);
    }

    // ------------------------------------------------------------------
    // 充能 / 加水
    // ------------------------------------------------------------------

    private void charge(Player player, MachineGuiHolder holder, MachineConfig config, InventoryClickEvent event) {
        if (!player.hasPermission("customcropspump.use")) {
            plugin.configManager().messages().send(player, "no-permission");
            return;
        }
        MachineData machine = holder.machine();
        PowerButton.deposit(player, event, SLOT_CHARGE, stack -> plugin.machineManager()
                .chargeWithFuel(player, machine, config, stack.getType(), stack.getAmount()));
        renderControls(holder, machine, config);
    }

    private void handleWater(Player player, MachineData machine, MachineConfig machineConfig,
                             InventoryClickEvent event) {
        ItemStack offered = event.getCursor();
        if (offered == null || offered.getType() != Material.WATER_BUCKET) {
            return;
        }
        if (!plugin.machineManager().addWater(player, machine, machineConfig)) {
            renderControls(player, machine, machineConfig);
            return;
        }
        if (player.getGameMode() != GameMode.CREATIVE) {
            player.setItemOnCursor(new ItemStack(Material.BUCKET));
        }
        renderControls(player, machine, machineConfig);
    }

    // ------------------------------------------------------------------
    // 渲染
    // ------------------------------------------------------------------

    private void renderControls(Player player, MachineData machine, MachineConfig machineConfig) {
        for (Map.Entry<UUID, MachineGuiHolder> entry : viewers.entrySet()) {
            if (!entry.getKey().equals(player.getUniqueId())) {
                continue;
            }
            if (!entry.getValue().key().equals(machine.key())) {
                continue;
            }
            renderControls(entry.getValue(), machine, machineConfig);
            return;
        }
    }

    private void renderAll(MachineGuiHolder holder, MachineData machine, MachineConfig machineConfig) {
        Inventory inventory = holder.getInventory();
        if (inventory == null) {
            return;
        }
        ItemStack filler = GuiItems.item(Material.GRAY_STAINED_GLASS_PANE, " ", List.of());
        for (int slot = 0; slot < inventory.getSize(); slot++) {
            inventory.setItem(slot, filler);
        }
        ItemStack accent = GuiItems.item(Material.ORANGE_STAINED_GLASS_PANE, " ", List.of());
        inventory.setItem(SLOT_CHARGE - 1, accent);
        inventory.setItem(SLOT_CHARGE + 1, accent);
        int slots = Math.min(machine.bufferSlots(), inventory.getSize() - BUFFER_START);
        for (int index = 0; index < slots; index++) {
            ItemStack stack = index < machine.buffer().length ? machine.buffer()[index] : null;
            inventory.setItem(BUFFER_START + index,
                    stack == null || stack.getType().isAir() ? null : stack.clone());
        }
        renderControls(holder, machine, machineConfig);
    }

    private void renderControls(MachineGuiHolder holder, MachineData machine, MachineConfig machineConfig) {
        Inventory inventory = holder.getInventory();
        if (inventory == null) {
            return;
        }
        Messages messages = plugin.configManager().messages();

        boolean enabled = machine.enabled();
        inventory.setItem(SLOT_TOGGLE, GuiItems.item(enabled ? Material.LIME_DYE : Material.GRAY_DYE,
                messages.text(enabled ? "gui-machine-state-on-name" : "gui-machine-state-off-name"),
                messages.list("gui-machine-toggle-lore")));

        inventory.setItem(SLOT_CHARGE, PowerButton.icon(messages, machine.charge(), machineConfig.chargeCapacity()));

        if (machineConfig.kind() == MachineKind.SPRINKLER) {
            int waterPercent = (int) Math.round(machine.water() * 100.0D
                    / Math.max(1, machineConfig.water().capacity()));
            inventory.setItem(SLOT_INFO, GuiItems.item(Material.WATER_BUCKET,
                    messages.text("gui-machine-water-name"),
                    messages.list("gui-machine-water-lore",
                            "water", String.valueOf(machine.water()),
                            "capacity", String.valueOf(machineConfig.water().capacity()),
                            "percent", String.valueOf(waterPercent),
                            "bar", GuiItems.bar(waterPercent))));
        } else if (machineConfig.kind() == MachineKind.FERTILIZER) {
            inventory.setItem(SLOT_INFO, GuiItems.item(Material.BONE_MEAL,
                    messages.text("gui-machine-fertilizer-name"),
                    messages.list("gui-machine-fertilizer-lore",
                            "used", String.valueOf(machine.usedSlots()),
                            "slots", String.valueOf(machine.bufferSlots()),
                            "amount", String.valueOf(machine.storedAmount()))));
        } else {
            inventory.setItem(SLOT_INFO, GuiItems.item(Material.CHEST,
                    messages.text("gui-machine-storage-name"),
                    messages.list("gui-machine-storage-lore",
                            "used", String.valueOf(machine.usedSlots()),
                            "slots", String.valueOf(machine.bufferSlots()),
                            "amount", String.valueOf(machine.storedAmount()))));
        }

        inventory.setItem(SLOT_CLOSE, GuiItems.item(Material.BARRIER,
                messages.text("gui-machine-close-name"),
                messages.list("gui-machine-close-lore")));

        String status = machine.statusReason();
        String times = machineConfig.infiniteCharge() ? "∞"
                : String.valueOf(machine.charge() / Math.max(1, machineConfig.chargePerAction()));
        String owner = machine.ownerName() == null
                ? messages.text("machine-owner-none") : machine.ownerName();
        inventory.setItem(SLOT_STATUS, GuiItems.item(
                "working".equals(status) ? Material.CLOCK : Material.COMPASS,
                messages.text("gui-machine-status-name"),
                messages.list("gui-machine-status-lore",
                        "status", messages.text("machine-status-" + status),
                        "last", String.valueOf(machine.lastActions()),
                        "total", String.valueOf(machine.totalActions()),
                        "fuel", String.valueOf(machine.totalFuelUsed()),
                        "times", times,
                        "owner", owner)));
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------

    /** 这个物品能不能放进机器（目前只有施肥机可输入，且只认 CustomCrops 肥料）。 */
    public boolean validInput(MachineConfig machineConfig, ItemStack stack) {
        if (machineConfig == null || !machineConfig.acceptsInput()) {
            return false;
        }
        if (stack == null || stack.getType().isAir()) {
            return false;
        }
        if (machineConfig.kind() != MachineKind.FERTILIZER) {
            return false;
        }
        String id = itemId(stack);
        if (Registries.ITEM_TO_FERTILIZER.get(id) == null) {
            return false;
        }
        List<String> priority = machineConfig.options().fertilizerPriority();
        if (priority.isEmpty()) {
            return true;
        }
        String normalized = id == null ? "" : id.toLowerCase(java.util.Locale.ROOT);
        return priority.stream().anyMatch(allowed -> allowed.equalsIgnoreCase(normalized));
    }

    private String itemId(ItemStack stack) {
        try {
            return plugin.customCrops().getItemManager().id(stack);
        } catch (Throwable throwable) {
            return "";
        }
    }
}

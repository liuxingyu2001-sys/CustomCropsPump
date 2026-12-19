package com.liu.ccpump.machine.behavior;

import com.liu.ccpump.CustomCropsPumpPlugin;
import com.liu.ccpump.config.MachineConfig;
import com.liu.ccpump.data.BlockKey;
import com.liu.ccpump.machine.MachineArea;
import com.liu.ccpump.machine.MachineBehavior;
import com.liu.ccpump.machine.MachineContext;
import com.liu.ccpump.machine.MachineManager;
import net.momirealms.customcrops.api.action.Action;
import net.momirealms.customcrops.api.action.builtin.ActionChain;
import net.momirealms.customcrops.api.action.builtin.ActionConditional;
import net.momirealms.customcrops.api.action.builtin.ActionDelay;
import net.momirealms.customcrops.api.action.builtin.ActionVariation;
import net.momirealms.customcrops.api.core.BuiltInBlockMechanics;
import net.momirealms.customcrops.api.core.ExistenceForm;
import net.momirealms.customcrops.api.core.FurnitureRotation;
import net.momirealms.customcrops.api.core.Registries;
import net.momirealms.customcrops.api.core.block.BreakReason;
import net.momirealms.customcrops.api.core.block.CropBlock;
import net.momirealms.customcrops.api.core.mechanic.crop.CropConfig;
import net.momirealms.customcrops.api.core.mechanic.crop.CropStageConfig;
import net.momirealms.customcrops.api.core.mechanic.crop.VariationData;
import net.momirealms.customcrops.api.core.world.CustomCropsBlockState;
import net.momirealms.customcrops.api.core.world.CustomCropsWorld;
import net.momirealms.customcrops.api.core.world.Pos3;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.Ageable;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 收割机：把范围内已经成熟的 CustomCrops 作物与原版作物收进自己的仓储。
 *
 * <p>收获物**不落地**：CustomCrops 作物的掉落由 {@code DropItemActionEvent} 截获
 * （见 {@code MachineDropListener}），原版作物直接用 {@code getDrops()} 收走。
 * 仓储满了以后多出来的部分会掉在机器脚下，不会凭空消失。
 *
 * <p>按设计**不自动补种**：作物收走就是从田里消失，种子也在掉落里，玩家自己决定种不种。
 */
public final class HarvesterBehavior implements MachineBehavior {

    /** 原版作物：只认这些（仙人掌/甘蔗/海带也是 Ageable，不能只看 Ageable 就收）。 */
    private static final Set<Material> VANILLA_CROPS = EnumSet.of(
            Material.WHEAT,
            Material.CARROTS,
            Material.POTATOES,
            Material.BEETROOTS,
            Material.NETHER_WART,
            Material.COCOA,
            Material.SWEET_BERRY_BUSH
    );

    /** 原版果实方块：长出来就能收，没有 age 概念。 */
    private static final Set<Material> VANILLA_FRUITS = EnumSet.of(
            Material.MELON,
            Material.PUMPKIN
    );

    @Override
    public int run(MachineContext context) {
        MachineConfig config = context.config();
        BlockKey key = context.machine().key();

        List<Candidate> candidates = new ArrayList<>();
        int scannedCrops = 0;
        if (config.targets().customCrops() || config.targets().vanillaCrops()) {
            scannedCrops = collectCrops(context, candidates, variationSources());
        }
        int matureCrops = candidates.size();
        boolean pausedForFull = config.options().pauseWhenFull() && context.machine().isFull();
        if (candidates.isEmpty() || pausedForFull) {
            debug(context, scannedCrops, 0, 0, 0);
            return 0;
        }
        candidates.sort(Comparator.comparingLong(Candidate::distance));

        int harvested = 0;
        int failed = 0;
        for (Candidate candidate : candidates) {
            if (harvested >= context.maxActions()) {
                break;
            }
            if (config.options().pauseWhenFull() && context.machine().isFull()) {
                // 仓储满以后不继续收：多出来的掉落会掉在机器脚下，也没有空间给下一株。
                break;
            }
            // 只有真的收掉了才算一次动作：破坏被插件取消、阶段对不上时
            // CustomCrops 会静默返回，作物还在原地。把它当成功会白扣动力，
            // 而且近处收不掉的作物会一直占满每周期配额，远处永远轮不到。
            boolean success;
            try {
                success = candidate.state() != null
                        ? harvestCustomCrops(context, candidate)
                        : harvestVanilla(context, candidate);
            } catch (Throwable throwable) {
                context.manager().warn("收割 " + candidate.location() + " 失败: " + throwable);
                success = false;
            }
            if (success) {
                harvested++;
            } else {
                failed++;
            }
        }
        debug(context, scannedCrops, matureCrops, harvested, failed);
        return harvested;
    }

    /** {@code debug: true} 时才输出：扫到多少、多少个成熟、成功/失败各几个。 */
    private static void debug(MachineContext context, int scannedCrops, int matureCrops,
                              int harvested, int failed) {
        context.manager().debug(() -> "收割机 " + context.machine().key()
                + "：扫到 " + scannedCrops + " 株作物、" + matureCrops + " 个成熟 CustomCrops 目标，"
                + "本周期成功 " + harvested + "、失败 " + failed);
    }

    private int collectCrops(MachineContext context, List<Candidate> candidates,
                             Map<String, CropConfig> giantSources) {
        World world = context.world();
        BlockKey key = context.machine().key();
        MachineConfig config = context.config();
        CustomCropsWorld<?> customWorld = config.targets().customCrops() ? customWorld(context) : null;
        int[] scanned = {0};
        // 一个方块位置只遍历一次：先读 CustomCrops 状态，没有状态时顺带检查
        // 巨型变异回写和原版作物。以前这是三遍各 405 个位置的扫描。
        MachineArea.forEachBlock(world, key, config.radius(), config.verticalRadius(), block -> {
            int x = block.getX();
            int y = block.getY();
            int z = block.getZ();
            Pos3 pos = new Pos3(x, y, z);
            if (customWorld != null) {
                Optional<CustomCropsBlockState> optional = customWorld.getLoadedBlockState(pos);
                if (optional.isPresent()) {
                    CustomCropsBlockState state = optional.get();
                    if (state.type() instanceof CropBlock crop) {
                        CropConfig cropConfig = crop.config(state);
                        if (cropConfig != null) {
                            scanned[0]++;
                            if (!config.options().allowsCrop(cropConfig.id())
                                    || !isMature(cropConfig, crop.point(state))) {
                                return;
                            }
                            // CustomCrops 在到达 max-points 时会触发该点的 grow-actions；官方/本服菠萝包把
                            // 它写成了概率巨型变异。收割机每周期只收 max-per-cycle 株（还要耗电、按距离排队），
                            // 没排上队的成熟作物会继续随机 tick 并直接变异。这里把已经成熟的作物提前钉在
                            // max-points 上：CustomCrops 的 tickCrop 看到 previousPoint >= maxPoints 会直接跳过，
                            // 不再执行 max-points 的 grow-actions；显示模型和 break-actions 仍按最后一个模型阶段走。
                            if (crop.point(state) < cropConfig.maxPoints()) {
                                crop.point(state, cropConfig.maxPoints());
                            }
                            candidates.add(new Candidate(block.getLocation(),
                                    MachineArea.distanceSquared(key, x, y, z), state));
                        }
                    }
                    return;
                }
                restoreMistakenGiant(context, customWorld, world, pos, giantSources, candidates);
            }
            if (config.targets().vanillaCrops() && isMature(block)) {
                candidates.add(new Candidate(block.getLocation(),
                        MachineArea.distanceSquared(key, x, y, z), null));
            }
        });
        return scanned[0];
    }

    /**
     * 找出所有 grow-actions 里会“变异成非作物方块”的结果，并记下它属于哪种作物。
     *
     * <p>本服菠萝配置是 point 3 为最后模型阶段、point 4 的 grow action 有 0.5% 概率变成
     * {@code customcrops:gigantic_pineapple}。速度肥可以一次加好几点，直接越过可收割的模型阶段
     * 触发 point 4；收割机周期/电量/配额造成的等待也会给随机 tick 留下窗口。变异成功后
     * CustomCrops 已把作物状态删掉，只剩一个 CraftEngine 方块，所以要从已注册的 CropConfig
     * 反查来源并把它还原成成熟作物，不能只靠扫描 CropBlock 状态。
     */
    private static volatile Map<String, CropConfig> variationCache;
    private static volatile Map<String, Set<String>> leftoverCache;

    /** CustomCrops reload 后清空；其他时候这些表只读。 */
    public static void invalidateCaches() {
        variationCache = null;
        leftoverCache = null;
    }

    private static Map<String, CropConfig> variationSources() {
        Map<String, CropConfig> cached = variationCache;
        if (cached != null) {
            return cached;
        }
        Map<String, CropConfig> sources = new HashMap<>();
        for (CropConfig crop : Registries.CROP) {
            if (crop == null) {
                continue;
            }
            for (CropStageConfig stage : crop.stages()) {
                collectVariationIds(stage.growActions(), sources, crop);
            }
        }
        variationCache = Map.copyOf(sources);
        return sources;
    }

    private static void collectVariationIds(Action<?>[] actions, Map<String, CropConfig> out,
                                            CropConfig owner) {
        if (actions == null) {
            return;
        }
        for (Action<?> action : actions) {
            collectVariationIds(action, out, owner);
        }
    }

    private static void collectVariationIds(Action<?> action, Map<String, CropConfig> out,
                                            CropConfig owner) {
        if (action == null) {
            return;
        }
        if (action instanceof ActionVariation<?> variation) {
            for (VariationData data : variation.variations()) {
                out.putIfAbsent(data.id(), owner);
            }
        } else if (action instanceof ActionChain<?> chain) {
            for (Action<?> child : chain.actions()) {
                collectVariationIds(child, out, owner);
            }
        } else if (action instanceof ActionDelay<?> delay) {
            for (Action<?> child : delay.actions()) {
                collectVariationIds(child, out, owner);
            }
        } else if (action instanceof ActionConditional<?> conditional) {
            for (Action<?> child : conditional.actions()) {
                collectVariationIds(child, out, owner);
            }
        }
    }

    /**
     * 作用范围内出现了非作物状态的变异结果（例如 giant pineapple），把它还原成成熟作物。
     *
     * <p>还原后的点直接钉在 max-points，避免下一 tick 再跑一次变异；后面照常进入候选列表，
     * 由正常破坏流程结算原作物掉落，不会产出变异方块物品。只有真正开着的收割机（已经过
     * enabled/动力检查进入 run）才会走这里，所以不会影响关掉收割机后正常种巨型作物的玩法。
     */
    private void restoreMistakenGiant(MachineContext context, CustomCropsWorld<?> customWorld,
                                      World world, Pos3 pos, Map<String, CropConfig> giantSources,
                                      List<Candidate> candidates) {
        if (giantSources.isEmpty()) {
            return;
        }
        Location location = pos.toLocation(world);
        if (location.getBlock().getType().isAir()) {
            return;
        }
        CustomCropsPumpPlugin plugin = context.manager().plugin();
        String blockId;
        try {
            blockId = plugin.customCrops().getItemManager().id(location, ExistenceForm.BLOCK);
        } catch (Throwable throwable) {
            return;
        }
        CropConfig source = blockId == null ? null : giantSources.get(blockId);
        if (source == null) {
            return;
        }
        CropStageConfig full = source.stageWithModelByPoint(source.maxPoints());
        if (full == null || full.stageID() == null) {
            return;
        }
        try {
            // 变异方块没有掉落，还原时也不应扣它；正常作物的 break-actions 会在下面的收割里结算。
            plugin.customCrops().getItemManager().remove(location, ExistenceForm.ANY);
            if (!customWorld.getLoadedBlockState(pos).isEmpty()) {
                return;
            }
            FurnitureRotation rotation = source.rotation()
                    ? FurnitureRotation.random() : FurnitureRotation.NONE;
            plugin.customCrops().getItemManager()
                    .place(location, full.existenceForm(), full.stageID(), rotation);

            CustomCropsBlockState state = BuiltInBlockMechanics.CROP.createBlockState();
            if (!(state.type() instanceof CropBlock crop)) {
                return;
            }
            crop.id(state, source.id());
            crop.point(state, source.maxPoints());
            customWorld.addBlockState(pos, state);
            candidates.add(new Candidate(location,
                    MachineArea.distanceSquared(context.machine().key(), pos.x(), pos.y(), pos.z()),
                    state));
            context.manager().debug(() -> "收割机 " + context.machine().key()
                    + "：把变异成的 " + blockId + " 还原成成熟作物 @" + location);
        } catch (Throwable throwable) {
            context.manager().warn("还原变异作物 " + location + " 失败: " + throwable);
        }
    }

    /**
     * 作物是否到了“能收”的状态。
     *
     * <p>不能用 {@code point >= max-points}：{@code max-points} 只是**生长上限**，
     * 官方作物包把最后一段“有模型”的阶段放在它之前（番茄是 5/6，第 6 点没有模型，
     * 只当巨型变异的触发器）。玩家看到的是最后一个带模型的阶段，手收也是按这个
     * 阶段的动作结算，所以只有“当前显示阶段 == 满级显示阶段”才和玩家眼里的成熟一致。
     *
     * <p>生长条件断掉（缺水、季节不对）时作物会永远停在 {@code max-points} 之前，
     * 用旧判据就会一辈子不收——这正是“看着熟了、手能收、收割机却不动”的原因。
     */
    private static boolean isMature(CropConfig config, int point) {
        CropStageConfig current = config.stageWithModelByPoint(point);
        CropStageConfig full = config.stageWithModelByPoint(config.maxPoints());
        return current != null && full != null && current.stageID().equals(full.stageID());
    }

    private static boolean isMature(Block block) {
        Material material = block.getType();
        if (VANILLA_FRUITS.contains(material)) {
            return true;
        }
        if (!VANILLA_CROPS.contains(material)) {
            return false;
        }
        return block.getBlockData() instanceof Ageable ageable
                && ageable.getAge() >= ageable.getMaximumAge();
    }

    /**
     * 破坏一株 CustomCrops 作物，并**回读确认它真的没了**。
     *
     * <p>{@code simulatePlayerBreakCrop} 返回 void：破坏事件被别的插件取消
     * （{@code CropBreakEvent} 可取消）、或阶段/配置对不上时它会静默返回，
     * 作物还在原地。所以这里必须自己判断结果，否则会把“没收到”当成成功。
     *
     * @return true 表示作物确实被移除或已经回落成更小的阶段（补种型作物）
     */
    private boolean harvestCustomCrops(MachineContext context, Candidate candidate) {
        MachineManager manager = context.manager();
        Location location = candidate.location();
        CustomCropsBlockState before = candidate.state();
        CropBlock beforeCrop = (CropBlock) before.type();
        CropConfig beforeConfig = beforeCrop.config(before);
        int beforePoint = beforeCrop.point(before);

        // 先登记“这个位置的掉落归我”，CustomCrops 的掉落动作会晚一两个 tick 才触发。
        manager.expectDrop(location, context.machine());
        manager.plugin().customCrops().getAPI()
                .simulatePlayerBreakCrop(null, null, location, BreakReason.CUSTOM);

        CustomCropsWorld<?> customWorld = customWorld(context);
        boolean success = true;
        if (customWorld == null) {
            // customWorld 临时取不到时无法回读，沿用旧行为当作成功。
        } else {
            Optional<CustomCropsBlockState> after = customWorld.getLoadedBlockState(Pos3.from(location));
            if (after.isPresent() && after.get().type() instanceof CropBlock afterCrop) {
                // 还是同一株、点数也没回落：破坏被取消了，算失败
                CropConfig afterConfig = afterCrop.config(after.get());
                boolean sameCrop = beforeConfig != null && afterConfig != null
                        && beforeConfig.id().equals(afterConfig.id());
                success = !sameCrop || afterCrop.point(after.get()) < beforePoint;
            }
        }
        if (success) {
            schedulePostHarvestCleanup(context, location, beforeConfig);
            if (context.config().options().autoReplant()) {
                context.manager().scheduleReplant(location, context.machine(), beforeConfig);
            }
        }
        return success;
    }

    /**
     * 收割成功后延迟两 tick 批量清理 CustomCrops 已经排队、但还没执行的生长回写。
     *
     * <p>自定义作物随机 tick 是异步的：它先把 state.point 写成下一个点，再往主线程排一个
     * sync 任务去换模型/触发 grow-actions。收割机如果刚好在两者之间读到并收掉作物，
     * 排队的任务仍拿着旧的 state 对象，仍然会执行：
     * <ul>
     *   <li>上一阶段的“换模型”会把 stage 方块重新放回来，留下没有 block state 的幽灵作物；</li>
     *   <li>如果已经越过成熟阶段，max-points 的 variation 还会执行，已收走的菠萝原地变巨型。</li>
     * </ul>
     * 清理由 {@code MachineManager.tick()} 的批量列表处理（不再每收一株排一个 Bukkit 任务），
     * 且故意比 CustomCrops 的 sync 任务晚一个 tick。只清“没有 block state 且 id 是本作物
     * 的阶段/变异结果”的方块；玩家新种下的作物有 state，不会误删。
     */
    private static void schedulePostHarvestCleanup(MachineContext context, Location location,
                                                   CropConfig config) {
        if (config == null) {
            return;
        }
        Set<String> expected = leftoverIds(config);
        if (expected.isEmpty()) {
            return;
        }
        context.manager().scheduleCleanup(context.world(), Pos3.from(location), expected);
    }

    private static Set<String> leftoverIds(CropConfig config) {
        Map<String, Set<String>> cache = leftoverCache;
        if (cache == null) {
            cache = new HashMap<>();
            leftoverCache = cache;
        }
        Set<String> cached = cache.get(config.id());
        if (cached != null) {
            return cached;
        }
        Set<String> expected = new HashSet<>(config.stageIDs());
        Map<String, CropConfig> variations = new HashMap<>();
        for (CropStageConfig stage : config.stages()) {
            collectVariationIds(stage.growActions(), variations, config);
        }
        expected.addAll(variations.keySet());
        Set<String> immutable = Set.copyOf(expected);
        cache.put(config.id(), immutable);
        return immutable;
    }

    private boolean harvestVanilla(MachineContext context, Candidate candidate) {
        Block block = candidate.location().getBlock();
        List<ItemStack> drops = new ArrayList<>(block.getDrops());
        if (block.getType() == Material.SWEET_BERRY_BUSH
                && block.getBlockData() instanceof Ageable ageable) {
            // 甜浆果是“摘了还会再长”的灌木：只摘果子，把灌木退回 1 龄，别把灌木连根拔了
            ageable.setAge(1);
            block.setBlockData(ageable, false);
        } else {
            block.setType(Material.AIR, false);
        }
        for (ItemStack drop : drops) {
            context.manager().store(context.machine(), context.config(), drop);
        }
        return true;
    }

    private static CustomCropsWorld<?> customWorld(MachineContext context) {
        return context.manager().plugin().customCrops().getWorldManager()
                .getWorld(context.world()).orElse(null);
    }

    /** 一个候选目标：原版方块 {@code state == null}，CustomCrops 作物带状态。 */
    private record Candidate(Location location, long distance, CustomCropsBlockState state) {
    }
}

package com.liu.ccpump.machine.behavior;

import com.liu.ccpump.config.MachineConfig;
import com.liu.ccpump.data.BlockKey;
import com.liu.ccpump.machine.MachineArea;
import com.liu.ccpump.machine.MachineBehavior;
import com.liu.ccpump.machine.MachineContext;
import com.liu.ccpump.machine.MachineManager;
import net.momirealms.customcrops.api.core.block.BreakReason;
import net.momirealms.customcrops.api.core.block.CropBlock;
import net.momirealms.customcrops.api.core.mechanic.crop.CropConfig;
import net.momirealms.customcrops.api.core.mechanic.crop.CropStageConfig;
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
import java.util.List;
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
        if (config.targets().customCrops()) {
            scannedCrops = collectCustomCrops(context, candidates);
        }
        int matureCrops = candidates.size();
        if (config.targets().vanillaCrops()) {
            collectVanilla(context, candidates);
        }
        if (candidates.isEmpty()) {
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

    private int collectCustomCrops(MachineContext context, List<Candidate> candidates) {
        World world = context.world();
        BlockKey key = context.machine().key();
        CustomCropsWorld<?> customWorld = customWorld(context);
        if (customWorld == null) {
            return 0;
        }
        int[] scanned = {0};
        MachineArea.forEachPos(world, key, context.config().radius(), context.config().verticalRadius(), pos -> {
            Optional<CustomCropsBlockState> optional = customWorld.getLoadedBlockState(pos);
            if (optional.isEmpty()) {
                return;
            }
            CustomCropsBlockState state = optional.get();
            if (!(state.type() instanceof CropBlock crop)) {
                return;
            }
            CropConfig cropConfig = crop.config(state);
            if (cropConfig == null) {
                return;
            }
            scanned[0]++;
            if (!isMature(cropConfig, crop.point(state))) {
                return;
            }
            candidates.add(new Candidate(pos.toLocation(world),
                    MachineArea.distanceSquared(key, pos.x(), pos.y(), pos.z()), state));
        });
        return scanned[0];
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

    private void collectVanilla(MachineContext context, List<Candidate> candidates) {
        World world = context.world();
        BlockKey key = context.machine().key();
        MachineArea.forEachBlock(world, key, context.config().radius(), context.config().verticalRadius(), block -> {
            if (!isMature(block)) {
                return;
            }
            candidates.add(new Candidate(block.getLocation(),
                    MachineArea.distanceSquared(key,
                            block.getX(), block.getY(), block.getZ()), null));
        });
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
        if (customWorld == null) {
            return true;
        }
        Optional<CustomCropsBlockState> after = customWorld.getLoadedBlockState(Pos3.from(location));
        if (after.isEmpty()) {
            return true;
        }
        if (!(after.get().type() instanceof CropBlock afterCrop)) {
            return true;
        }
        // 还是同一株、点数也没回落：破坏被取消了，算失败
        CropConfig afterConfig = afterCrop.config(after.get());
        boolean sameCrop = beforeConfig != null && afterConfig != null
                && beforeConfig.id().equals(afterConfig.id());
        return !sameCrop || afterCrop.point(after.get()) < beforePoint;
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
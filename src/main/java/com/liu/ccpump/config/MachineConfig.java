package com.liu.ccpump.config;

import java.util.List;
import java.util.Locale;

/**
 * 一台机器的完整配置。
 *
 * <p>三种机器的差异全部收敛在这里的字段里，代码里不需要为每种机器写一套解析：
 * 用不上的字段留默认值即可（例如收割机的 {@link Water} 全是 0，洒水机的
 * {@link #bufferSlots()} 是 0）。
 */
public record MachineConfig(
        String key,
        MachineKind kind,
        String item,
        int radius,
        int verticalRadius,
        int cycle,
        int maxPerCycle,
        int chargeCapacity,
        int chargePerAction,
        int bufferSlots,
        boolean acceptsInput,
        Water water,
        Targets targets,
        Options options
) {

    /**
     * 洒水机的水箱参数。
     *
     * @param capacity     水箱容量，0 表示这台机器不需要水
     * @param perAction    每浇一盆花消耗的水量
     * @param refill       每个周期从附近水源自动抽取的水量
     * @param bucketAmount 界面上投一个水桶能加多少水
     * @param source       附近水源判定
     */
    public record Water(int capacity, int perAction, int refill, int bucketAmount, Source source) {

        public static final Water NONE = new Water(0, 0, 0, 0, Source.NONE);

        public record Source(boolean required, int radius, boolean consume) {
            public static final Source NONE = new Source(false, 0, false);
        }
    }

    /**
     * 作用目标开关。
     *
     * @param customCrops  CustomCrops 作物（收割机）/ 花盆（洒水机、施肥机）
     * @param vanillaCrops 原版作物（收割机）
     * @param farmland     原版耕地补水（洒水机）
     */
    public record Targets(boolean customCrops, boolean vanillaCrops, boolean farmland) {
    }

    /**
     * 玩家体验相关开关与过滤规则。用不到的字段保持默认值即可。
     *
     * @param pauseWhenFull    仓储放不下后停止收割，不再把多出来的物品掉在地上
     * @param autoOutput       每个周期结束后尝试把仓储输出到相邻容器
     * @param autoReplant      收割后消耗仓储存放的种子自动补种
     * @param notifyOwner      状态变化时提示在线的机器主人
     * @param cropWhitelist    CustomCrops 作物 ID 白名单；空 = 不过滤
     * @param cropBlacklist    CustomCrops 作物 ID 黑名单
     * @param fertilizerPriority 施肥机优先使用的肥料 ID 顺序；空 = 按仓储格顺序
     */
    public record Options(
            boolean pauseWhenFull,
            boolean autoOutput,
            boolean autoReplant,
            boolean notifyOwner,
            List<String> cropWhitelist,
            List<String> cropBlacklist,
            List<String> fertilizerPriority
    ) {
        public static final Options DEFAULT = new Options(
                true, false, false, true, List.of(), List.of(), List.of());

        public Options {
            cropWhitelist = cropWhitelist == null ? List.of() : List.copyOf(cropWhitelist);
            cropBlacklist = cropBlacklist == null ? List.of() : List.copyOf(cropBlacklist);
            fertilizerPriority = fertilizerPriority == null ? List.of() : List.copyOf(fertilizerPriority);
        }

        /** 只按完整 ID 比较，避免把另一命名空间的相似 ID 当成白名单。 */
        public boolean allowsCrop(String id) {
            if (id == null) {
                return false;
            }
            String normalized = id.toLowerCase(Locale.ROOT);
            if (!cropWhitelist.isEmpty() && cropWhitelist.stream()
                    .noneMatch(allowed -> allowed.toLowerCase(Locale.ROOT).equals(normalized))) {
                return false;
            }
            return cropBlacklist.stream()
                    .noneMatch(blocked -> blocked.toLowerCase(Locale.ROOT).equals(normalized));
        }
    }

    /** 动力无限：不消耗燃料，界面里也不显示投放槽。 */
    public boolean infiniteCharge() {
        return chargeCapacity <= 0;
    }

    /** 这台机器有没有自己的仓储区（收割机=收获物，施肥机=肥料）。 */
    public boolean hasBuffer() {
        return bufferSlots > 0;
    }

    public boolean needsWater() {
        return water.capacity() > 0;
    }
}

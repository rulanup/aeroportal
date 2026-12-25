package com.aeroportal.frame;

/**
 * 决定"这一 tick 要不要真的去问 Sable，以及问多大范围"的纯策略。
 *
 * <p><b>为什么把这件事单独拆出来：</b>{@code SableCompat#refresh} 里的判定逻辑（同 tick 去重、
 * 周期回扫、按需强制回扫、有声明范围时优先用范围）直接决定了每 tick 的枚举量，
 * 是这次优化的全部收益所在。把它留在 {@code SableCompat} 里就只能靠 GameTest 验证——
 * 而 GameTest 跑不出"1000 tick 里发生了多少次全量枚举"这种统计。
 * 拆成纯类之后，{@code SubLevelRefreshPolicyTest} 可以用一个假想的 50 艘船场景，
 * 直接断言"1000 tick 内全量枚举次数 = 100"，这就是可复现的性能证据。
 *
 * <p><b>决策顺序（顺序本身就是策略，不能随意调整）：</b>
 * <ol>
 *   <li><b>同 tick 幂等</b>：{@code tick == lastDecidedTick} 直接返回 {@link Mode#NONE}。
 *       渲染帧每帧都会调 {@code refresh}，而帧率远高于 tick 率；没有这一条就是每帧一次枚举。
 *       服务端与客户端各持一个实例，因为两边的计数器彼此独立（服务端用
 *       {@code getTickCount()}、客户端用 {@code level.getGameTime()}），共用一个实例会让去重失效。</li>
 *   <li><b>按需强制回扫</b>：有人在 {@code poseOfSubLevel} 里查了一个索引中没有的 UUID
 *       （miss）。这是"声明范围漏了这艘船"的唯一信号，所以必须能打断下面的范围优先策略，
 *       否则一旦调用方开始声明范围，漏掉的船就再也没机会被索引到——门会永远停在
 *       上一帧的位置。间隔 {@link #DEFAULT_FORCED_SCAN_INTERVAL_TICKS} 是防抖：
 *       一条指向已销毁子层级的陈旧门链会每帧都 miss，不能让它把回扫变成每帧一次。</li>
 *   <li><b>索引为空 → 按周期节流的全量</b>。首帧（从未做过全量）立即全量建立索引；
 *       若索引一直为空（例如世界本来就没有子层级），则每 {@code fullScanInterval} tick 最多补扫一次。</li>
 *   <li><b>有声明范围 → 只查范围</b>。这是主路径，也是收益来源。</li>
 *   <li><b>周期全量回扫</b>：没人声明范围时（现有两个调用点就是这种），
 *       保留每 {@link #DEFAULT_FULL_SCAN_INTERVAL_TICKS} tick 一次的保守路径。
 *       这是本次改动的下限保证：即使调用方一行都不改，枚举频率也从"每 tick"降到"每 N tick"。</li>
 * </ol>
 *
 * <p><b>为什么周期回扫不能省掉：</b>索引只回答"这个 UUID 存在吗"，姿态是每次现取的
 * （{@code logicalPose()}），所以索引过期不会让姿态变陈旧——但<b>新出现的子层级</b>
 * 会在一段时间内查不到。周期回扫就是给"新船"兜底的那条路径。
 *
 * <p><b>线程模型：</b>方法 {@code synchronized}。一个实例只属于一个侧（服务端或客户端），
 * 但同一侧的 {@code refresh} 也可能从多个线程进来（渲染线程与客户端 tick 线程），
 * 锁的代价（每 tick 一次）远小于重复枚举。
 */
public final class SubLevelRefreshPolicy {

    /** 一次刷新的结果。 */
    public enum Mode {
        /** 这一 tick 什么都不用做：索引仍然有效，姿态是现取的，不会因此变旧。 */
        NONE,
        /** 只枚举调用方声明的范围。 */
        RANGED,
        /** 全量枚举（整个世界包围盒）。 */
        FULL
    }

    /**
     * 无人声明范围时的全量回扫间隔（tick）。
     *
     * <p>10 tick = 0.5 秒。取值依据：新出现的子层级在这半秒里查不到姿态，上层按恒等姿态
     * 降级——而"船刚出现"和"有人站在那艘船的门口准备过门"之间在人类操作尺度上远大于 0.5 秒。
     * 再拉长（例如 40 tick）收益已经趋平（枚举成本是 O(N) 且 N 只有几十），但新船的可见延迟
     * 会开始被玩家察觉。
     */
    public static final int DEFAULT_FULL_SCAN_INTERVAL_TICKS = 10;

    /**
     * miss 触发的强制回扫最小间隔（tick）。
     *
     * <p>20 tick = 1 秒，是"陈旧门链"场景下的最坏成本上界：一条指向已销毁船的链接
     * 每帧都 miss，最多让回扫变成每秒一次。相比改动前的每秒 20 次（服务端）加每秒
     * 60 次（渲染帧），这仍然是两个数量级的下降。
     */
    public static final int DEFAULT_FORCED_SCAN_INTERVAL_TICKS = 20;

    private final int fullScanInterval;
    private final int forcedScanInterval;

    /** 上一次做出决策的 tick；{@link Long#MIN_VALUE} 表示还没决策过。 */
    private long lastDecidedTick = Long.MIN_VALUE;

    /** 上一次真正执行全量枚举的 tick；{@link Long#MIN_VALUE} 表示还没执行过。 */
    private long lastFullScanTick = Long.MIN_VALUE;

    private long fullScanCount;
    private long rangedScanCount;
    private long skippedCount;

    public SubLevelRefreshPolicy() {
        this(DEFAULT_FULL_SCAN_INTERVAL_TICKS, DEFAULT_FORCED_SCAN_INTERVAL_TICKS);
    }

    /**
     * @param fullScanInterval   周期全量回扫间隔（tick），小于 1 时按 1 处理
     * @param forcedScanInterval miss 强制回扫最小间隔（tick），小于 1 时按 1 处理
     */
    public SubLevelRefreshPolicy(int fullScanInterval, int forcedScanInterval) {
        this.fullScanInterval = Math.max(1, fullScanInterval);
        this.forcedScanInterval = Math.max(1, forcedScanInterval);
    }

    /**
     * 做出本 tick 的决策。
     *
     * @param tick              调用方自己的单调 tick 计数（服务端 {@code getTickCount()}，
     *                          客户端 {@code level.getGameTime()}）。不要求跨维度一致，
     *                          只要求同一侧单调——本类只用差值
     * @param hasDeclaredRanges 这一 tick 有没有人声明过关注范围
     * @param missPending       有没有"查了但索引里没有"的待处理信号
     * @param indexEmpty        索引当前是否为空
     * @return 本 tick 该做什么；同一 tick 重复调用一律返回 {@link Mode#NONE}
     */
    public synchronized Mode decide(long tick, boolean hasDeclaredRanges, boolean missPending, boolean indexEmpty) {
        if (tick == lastDecidedTick) {
            skippedCount++;
            return Mode.NONE;
        }
        lastDecidedTick = tick;

        // 1) miss 优先于"有范围"：否则声明了范围就再也没有全量回扫，漏掉的船永远补不上
        if (missPending && elapsedSinceFullScan(tick) >= forcedScanInterval) {
            return record(Mode.FULL, tick);
        }
        // 2) 索引为空：首帧立即全量建立索引；若世界本就没有子层级（索引保持为空），
        //    后续补扫受 fullScanInterval 节流，避免每个 tick 都对全世界做一次空扫。
        if (indexEmpty && (lastFullScanTick == Long.MIN_VALUE || elapsedSinceFullScan(tick) >= fullScanInterval)) {
            return record(Mode.FULL, tick);
        }
        // 3) 主路径：调用方声明了范围，就只查范围
        if (hasDeclaredRanges) {
            return record(Mode.RANGED, tick);
        }
        // 4) 无人声明范围时的周期回扫（现有调用点的兜底下限）
        if (elapsedSinceFullScan(tick) >= fullScanInterval) {
            return record(Mode.FULL, tick);
        }
        return record(Mode.NONE, tick);
    }

    /** 已执行的全量枚举次数（性能证据与调试叠加层用）。 */
    public synchronized long fullScanCount() {
        return fullScanCount;
    }

    /** 已执行的按范围枚举次数。 */
    public synchronized long rangedScanCount() {
        return rangedScanCount;
    }

    /** 被跳过的刷新次数（同 tick 重复调用 + 无事的 tick）。 */
    public synchronized long skippedCount() {
        return skippedCount;
    }

    /** 重置统计与时间戳。切换维度、Sable 消失、测试用例之间使用。 */
    public synchronized void reset() {
        lastDecidedTick = Long.MIN_VALUE;
        lastFullScanTick = Long.MIN_VALUE;
        fullScanCount = 0L;
        rangedScanCount = 0L;
        skippedCount = 0L;
    }

    private Mode record(Mode mode, long tick) {
        switch (mode) {
            case FULL -> {
                fullScanCount++;
                // 强制回扫也是一次全量枚举，必须重置周期时钟，否则同一 tick 会被算两次
                lastFullScanTick = tick;
            }
            case RANGED -> rangedScanCount++;
            case NONE -> skippedCount++;
        }
        return mode;
    }

    /** 距离上次全量枚举的 tick 数；从未执行过时返回 {@link Long#MAX_VALUE}（任何间隔都满足）。 */
    private long elapsedSinceFullScan(long tick) {
        if (lastFullScanTick == Long.MIN_VALUE) {
            return Long.MAX_VALUE;
        }
        long elapsed = tick - lastFullScanTick;
        // tick 回退（换维度、世界重载）时按"很久没扫过"处理：宁可多扫一次，不要永久不扫
        return elapsed < 0L ? Long.MAX_VALUE : elapsed;
    }
}

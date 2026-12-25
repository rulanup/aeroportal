package com.aeroportal.frame;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 一次刷新周期内「我需要知道哪些子层级」的范围请求集合。
 *
 * <p><b>为什么需要这一层：</b>{@code SableCompat#refresh} 过去每次都用整个世界包围盒
 * （±3e7）调 {@code getAllIntersecting}，把所有子层级都拉一遍、逐个建索引、逐个做姿态差分。
 * 大整合包里有几十艘船时，这份工作按 tick × 2（服务端 + 渲染线程）重复，且与"这一 tick
 * 究竟有没有人关心那艘船"完全无关。改成"调用方声明关注范围"之后，枚举量从
 * 「世界里的船」降到「范围内的船」。
 *
 * <p><b>这个类刻意不引用任何 Minecraft 类型。</b>合并、去重、裁剪、上限裁剪这四件事
 * 每一条都有明确的边界条件（重叠、相邻、NaN、超界、数量爆炸），是最容易写错也最值得
 * 钉死的部分。做成纯类之后 {@code InterestRangesTest} 可以只靠数字断言每一条策略，
 * 不需要构造 {@code Level}、{@code ServerLevel} 或 Sable 的 {@code BoundingBox3d}。
 *
 * <p><b>为什么范围集合不能无限增长</b>（这是本类的核心约束，不是可选项）：
 * <ol>
 *   <li><b>每个范围都是一次全量谓词遍历。</b>实测 Sable 2.0.6 的
 *       {@code SubLevelContainer#queryIntersecting} 是
 *       {@code new ListBackedFilterIterator(box::intersects, allSubLevels)}——一个对
 *       <b>全部子层级</b>的惰性过滤，包围盒只影响过滤结果、不影响遍历次数。所以
 *       "声明 8 个范围"的真实代价是 8 次 O(N) 谓词遍历，而不是 1 次。范围数量必须被
 *       硬性封顶，否则优化会变成负优化。</li>
 *   <li><b>范围会在 tick 之间累积。</b>调用方（渲染帧、服务端 tick）每帧都会声明一次，
 *       如果没人清空，一天的会话就能攒出百万级的列表。所以本类的契约是
 *       "声明 → 由 refresh 一次性取走（{@link #drain}）"，取走即清空；
 *       在取走之前也有一道 {@link #MAX_PENDING} 的兜底合并，防止"只声明不刷新"的调用方
 *       把内存撑爆。</li>
 *   <li><b>未合并的范围会放大查询次数。</b>十扇门各声明一个 16 格的小盒子，如果不合并就是
 *       十次遍历；而这些门多半挤在同一条船的十几格里，合并后只剩一个盒子。</li>
 * </ol>
 *
 * <p><b>合并策略（为什么不是简单地取并集）：</b>两个相距 10000 格的范围，并集是一个
 * 10000 格长的盒子——它会和中间所有的船相交，等于把"按范围查"退化回"全世界查"。
 * 因此只有当合并的代价足够低时才合并：两盒相交，或者并集体积不超过两者体积之和的
 * {@link #MERGE_GROWTH_FACTOR} 倍。前者是"本来就有重叠"，后者是"挨得很近，合并几乎不损失精度"。
 *
 * <p><b>裁剪策略（为什么必须裁剪，而不是照单全收）：</b>
 * <ul>
 *   <li>先按中心裁到每轴 {@link #MAX_EXTENT}：一艘船的包围盒是十几到几十格的量级，
 *       超过 256 格的"关注范围"说明调用方算错了（例如把 plot 坐标当成世界坐标传进来，
 *       那会是几百万）。一个坏范围如果不裁，就等于悄悄退化成全量扫描，而这是最难在
 *       线上发现的那类性能问题。</li>
 *   <li>再裁到世界边界：{@link #WORLD_BOUNDS}。Minecraft 的坐标上限是 ±3e7，
 *       超出部分不可能有方块；裁掉可以避免 {@code BoundingBox3d} 的校验分支和浮点溢出。</li>
 *   <li>裁剪后为空（例如整盒都在世界之外、或含 NaN/Inf）的范围直接丢弃，
 *       不进入查询列表——坏输入不允许变成一次全量查询。</li>
 * </ul>
 *
 * <p><b>数量上限裁剪策略：</b>合并后如果仍超过 {@link #MAX_BOXES}，按<b>体积从大到小</b>
 * 保留。理由是"覆盖面积"：丢掉一个体积大的范围损失的世界覆盖远大于丢掉一个小的，
 * 而保留小范围对减少枚举量没有额外好处（每个范围都是一次 O(N) 遍历）。平局时按坐标排序，
 * 保证同一组输入永远得到同一个结果（否则缓存失效判断与测试都会变成不确定的）。
 *
 * <p><b>线程模型：</b>所有公开方法都是 {@code synchronized}。声明的来源是渲染线程与服务端
 * 主线程（两者各自持有独立实例，见 {@code SableCompat}），刷新在各自的线程上取走；
 * 每 tick 只有个位数次调用，锁的代价可以忽略，而"少一次并发 bug"的价值远大于它。
 */
public final class InterestRanges {

    /**
     * 合并后允许保留的范围数量上限。
     *
     * <p>为什么是 8 而不是 64：每个范围对应一次 Sable 的 O(N) 谓词遍历（见类注释），
     * 8 个范围 = 8N 次 AABB 相交判断；对 50 艘船来说是 400 次浮点比较，仍然便宜，
     * 但已经足够覆盖"主城附近的几艘船 + 玩家所在的船 + 视野里的几扇门"。
     * 再大就没有意义了：真正的解法是让调用方声明更少的、更准的范围。
     */
    public static final int MAX_BOXES = 8;

    /**
     * 取走之前允许堆积的原始请求数量上限。
     *
     * <p>正常情况下每个 tick 都会被 {@link #drain()} 清空；这个上限只防一种真实存在的误用：
     * 调用方每帧都声明、但刷新路径被提前 return（例如渲染层判定"视野里没有门"就跳过刷新）。
     * 超限时立即合并一次，把列表压回 {@link #MAX_BOXES} 以内。
     */
    public static final int MAX_PENDING = 64;

    /**
     * 单个范围每轴允许的最大跨度。
     *
     * <p>256 格 ≈ 4 个区块：一艘船、一扇门、一个玩家的视野关注区都在这个量级以内。
     * 超过就按<b>中心</b>裁剪而不是按最小角裁剪——中心裁剪保留调用方真正指向的位置，
     * 按最小角裁则会把范围整体挪走，看起来"裁剪了"实际上关注错了地方。
     */
    public static final double MAX_EXTENT = 256.0;

    /**
     * 合并允许的体积膨胀倍数。
     *
     * <p>1.25 的含义：合并后体积最多比两盒之和多 25%。相交的两盒合并后体积必然 ≤ 之和，
     * 所以这条规则实际约束的是"挨得比较近但不重叠"的情形——并集多出来的那圈空白
     * 最多值 25% 的额外枚举量，超过就宁可多查一次。
     */
    public static final double MERGE_GROWTH_FACTOR = 1.25;

    /** 世界坐标的可行范围。超出这里不可能有方块，裁掉纯赚。 */
    public static final Box WORLD_BOUNDS = new Box(-3.0e7, -2048.0, -3.0e7, 3.0e7, 2048.0, 3.0e7);

    /** 排序用比较器：坐标全序，保证结果可复现。 */
    private static final Comparator<Box> BOX_ORDER = Comparator
            .comparingDouble(Box::minX)
            .thenComparingDouble(Box::minY)
            .thenComparingDouble(Box::minZ)
            .thenComparingDouble(Box::maxX)
            .thenComparingDouble(Box::maxY)
            .thenComparingDouble(Box::maxZ);

    /** 待取走的原始请求。由 {@link #add} 写入、{@link #drain} 清空。 */
    private final List<Box> pending = new ArrayList<>();

    /**
     * 一个轴对齐的世界空间包围盒。
     *
     * <p>为什么不用 {@code BoundingBox3d}：那是 Sable 的类型，纯逻辑类不该依赖它
     * （单测的 classpath 里没有 Sable，见 {@code SableCompatTest} 的注释）。
     * 而且这里需要"空盒"这个状态（裁剪后什么都不剩），{@code BoundingBox3d} 表达不了。
     *
     * <p><b>空盒的表示</b>：{@code max < min} 任一轴成立即为空。用这个约定而不是
     * {@code null}，是因为空盒可以在集合里安全流转、可以被 {@code volume()} 自然算成 0、
     * 也不需要每个调用点都写空判断。
     *
     * <p><b>含 NaN/Inf 的输入一律归成空盒</b>：一个 NaN 坐标如果流进 {@code BoundingBox3d}，
     * 会让相交判断静默返回 false 或 true，两种情况都会把"这扇门不动"变成难以复现的玄学问题。
     *
     * <p><b>为什么不自动把传反的 min/max 换过来：</b>"传反了"与"这是一个空盒"在数学上
     * 无法区分（两者都是 {@code max < min}）。自动交换会把 {@link #EMPTY} 自己变成一个
     * 合法的 1×1×1 盒子——这个 bug 真的发生过（第一版实现就踩了，单测当场变红）。
     * 因此"空盒"的判定优先于一切，需要归一化的调用方用显式的 {@link #of}。
     */
    public record Box(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {

        /** 空盒：任何 {@code max < min} 都成立。 */
        public static final Box EMPTY = new Box(0.0, 0.0, 0.0, -1.0, -1.0, -1.0);

        public Box {
            if (!isFinite(minX) || !isFinite(minY) || !isFinite(minZ)
                    || !isFinite(maxX) || !isFinite(maxY) || !isFinite(maxZ)) {
                // 归一成空盒：compact 构造器允许改写参数，因此不需要额外的工厂方法。
                // 这里刻意不做 min/max 交换——那会把 EMPTY 自己变成合法盒子（见类注释）。
                minX = 0.0;
                minY = 0.0;
                minZ = 0.0;
                maxX = -1.0;
                maxY = -1.0;
                maxZ = -1.0;
            }
        }

        /**
         * 由两个任意角构造，自动把每轴摆正。
         *
         * <p>需要"从两个角算出包围盒"的调用方用这个而不是直接 {@code new}：
         * 直接把传反的角交给构造器会被当成空盒（两者无法区分，见类注释）。
         */
        public static Box of(double x1, double y1, double z1, double x2, double y2, double z2) {
            return new Box(Math.min(x1, x2), Math.min(y1, y2), Math.min(z1, z2),
                    Math.max(x1, x2), Math.max(y1, y2), Math.max(z1, z2));
        }

        /** 以中心与半径构造（半径按轴相同）。负半径归成空盒。 */
        public static Box around(double centerX, double centerY, double centerZ, double radius) {
            if (!isFinite(radius) || radius < 0.0) {
                return EMPTY;
            }
            return new Box(centerX - radius, centerY - radius, centerZ - radius,
                    centerX + radius, centerY + radius, centerZ + radius);
        }

        public boolean isEmpty() {
            return maxX < minX || maxY < minY || maxZ < minZ;
        }

        /** 体积；空盒为 0。 */
        public double volume() {
            if (isEmpty()) {
                return 0.0;
            }
            return (maxX - minX) * (maxY - minY) * (maxZ - minZ);
        }

        /** 两盒是否相交（含相切）。空盒与任何盒子都不相交。 */
        public boolean intersects(Box other) {
            if (other == null || isEmpty() || other.isEmpty()) {
                return false;
            }
            return minX <= other.maxX && other.minX <= maxX
                    && minY <= other.maxY && other.minY <= maxY
                    && minZ <= other.maxZ && other.minZ <= maxZ;
        }

        /** 本盒是否完整包含 {@code other}。空盒不包含任何东西。 */
        public boolean contains(Box other) {
            if (other == null || isEmpty() || other.isEmpty()) {
                return false;
            }
            return minX <= other.minX && minY <= other.minY && minZ <= other.minZ
                    && maxX >= other.maxX && maxY >= other.maxY && maxZ >= other.maxZ;
        }

        /** 并集。任一为空时返回另一个。 */
        public Box union(Box other) {
            if (other == null || other.isEmpty()) {
                return this;
            }
            if (isEmpty()) {
                return other;
            }
            return new Box(Math.min(minX, other.minX), Math.min(minY, other.minY), Math.min(minZ, other.minZ),
                    Math.max(maxX, other.maxX), Math.max(maxY, other.maxY), Math.max(maxZ, other.maxZ));
        }

        /** 交集；不相交时返回 {@link #EMPTY}。 */
        public Box clipTo(Box bounds) {
            if (bounds == null || isEmpty() || bounds.isEmpty()) {
                return EMPTY;
            }
            Box clipped = new Box(Math.max(minX, bounds.minX), Math.max(minY, bounds.minY),
                    Math.max(minZ, bounds.minZ), Math.min(maxX, bounds.maxX),
                    Math.min(maxY, bounds.maxY), Math.min(maxZ, bounds.maxZ));
            return clipped.isEmpty() ? EMPTY : clipped;
        }

        /** 按中心把每轴跨度压到 {@code extent} 以内；已经更小的轴不动。 */
        public Box centeredMaxExtent(double extent) {
            if (isEmpty() || !isFinite(extent) || extent <= 0.0) {
                return isEmpty() ? EMPTY : this;
            }
            return new Box(
                    clampAxis(minX, maxX, extent, true), clampAxis(minY, maxY, extent, true),
                    clampAxis(minZ, maxZ, extent, true), clampAxis(minX, maxX, extent, false),
                    clampAxis(minY, maxY, extent, false), clampAxis(minZ, maxZ, extent, false));
        }

        /** 取某轴的下界（{@code lower=true}）或上界，按中心裁剪到 {@code extent}。 */
        private static double clampAxis(double min, double max, double extent, boolean lower) {
            double span = max - min;
            if (span <= extent) {
                return lower ? min : max;
            }
            double center = min + span * 0.5;
            double half = extent * 0.5;
            return lower ? center - half : center + half;
        }

        private static boolean isFinite(double v) {
            return !Double.isNaN(v) && !Double.isInfinite(v);
        }
    }

    /**
     * 声明一个关注范围。
     *
     * <p>输入先按 {@link #MAX_EXTENT} 中心裁剪、再裁到 {@link #WORLD_BOUNDS}，
     * 裁剪后为空（含 NaN/Inf、整盒在世界外、半径非法）则<b>静默丢弃</b>并返回 {@code false}。
     * 静默是刻意的：渲染路径与 tick 路径都不该因为一次坏坐标就抛异常或刷日志，
     * 而"丢一个范围"最坏只是那一帧少索引一艘船。
     *
     * <p>幂等：同一个盒子重复声明多少次，{@link #drain()} 给出的结果都一样（去重 + 合并）。
     * 调用方因此可以放心地在每帧、每 tick 无脑声明，不需要自己记"这一 tick 说过了没有"。
     *
     * @return 是否被接受（{@code false} 表示被裁剪成空或被丢弃）
     */
    public synchronized boolean add(Box box) {
        if (box == null || box.isEmpty()) {
            // 空盒判定优先于一切：EMPTY、以及 NaN/Inf 归成的空盒都在这里被挡住
            return false;
        }
        Box clipped = box.centeredMaxExtent(MAX_EXTENT).clipTo(WORLD_BOUNDS);
        if (clipped.isEmpty()) {
            return false;
        }
        pending.add(clipped);
        if (pending.size() > MAX_PENDING) {
            // 兜底：把堆积压回上限，避免"只声明不刷新"的调用方把列表撑到无限
            List<Box> merged = merge(pending);
            pending.clear();
            pending.addAll(merged);
        }
        return true;
    }

    /**
     * 取走本次的查询范围：合并、去重、排序、数量上限裁剪，然后清空。
     *
     * <p>返回的列表不可变、已排序、互不相交（或虽相邻但合并不划算，见
     * {@link #MERGE_GROWTH_FACTOR}），调用方可以逐个丢给 Sable 查询。
     * 第二次调用返回空列表——"取走即清空"是幂等性的一半：
     * 同一 tick 内重复刷新不会重复枚举同一批范围。
     */
    public synchronized List<Box> drain() {
        if (pending.isEmpty()) {
            return List.of();
        }
        List<Box> merged = merge(pending);
        pending.clear();
        return merged;
    }

    /** 待取走的原始请求数（未合并）。仅用于调试与测试。 */
    public synchronized int pendingCount() {
        return pending.size();
    }

    /** 不取走，只观察"现在如果 drain 会得到什么"。仅供调试叠加层与测试使用。 */
    public synchronized List<Box> peek() {
        return pending.isEmpty() ? List.of() : merge(pending);
    }

    /** 清空待取走的请求。关服、切换维度、Sable 消失时调用。 */
    public synchronized void clear() {
        pending.clear();
    }

    /**
     * 合并 + 去重 + 上限裁剪。纯函数（不改入参），因此可以独立验证。
     *
     * <p>算法是 O(n²·k)：反复扫描找第一对"值得合并"的盒子，合并后重来。范围数量被
     * {@link #MAX_PENDING} 与 {@link #MAX_BOXES} 压得很小（个位数），平方复杂度在这里
     * 比任何空间索引都划算——更重要的是它没有哈希/浮点精度带来的非确定性。
     */
    static List<Box> merge(List<Box> input) {
        List<Box> work = new ArrayList<>(input.size());
        for (Box box : input) {
            if (box != null && !box.isEmpty()) {
                work.add(box);
            }
        }
        work.sort(BOX_ORDER);

        boolean changed = true;
        while (changed && work.size() > 1) {
            changed = false;
            for (int i = 0; i < work.size() && !changed; i++) {
                for (int j = i + 1; j < work.size(); j++) {
                    Box a = work.get(i);
                    Box b = work.get(j);
                    // 先用纯数值判断值不值得合并：绝大多数远距离范围对并不合并，
                    // 不构造临时 union Box（原实现对每一对试探都 new 一个 Box）。
                    if (worthMerging(a, b)) {
                        work.set(i, a.union(b));
                        work.remove(j);
                        changed = true;
                        break;
                    }
                }
            }
        }
        work.sort(BOX_ORDER);
        compactCappedUnion(work);
        return capCount(work);
    }

    /** 合并是否划算：相交（并集必然不亏），或体积膨胀不超过阈值。纯数值判断，零分配。 */
    private static boolean worthMerging(Box a, Box b) {
        if (a.intersects(b)) {
            return true;
        }
        double sum = a.volume() + b.volume();
        if (!(sum > 0.0)) {
            return false;
        }
        double unionVolume = (Math.max(a.maxX, b.maxX) - Math.min(a.minX, b.minX))
                * (Math.max(a.maxY, b.maxY) - Math.min(a.minY, b.minY))
                * (Math.max(a.maxZ, b.maxZ) - Math.min(a.minZ, b.minZ));
        return unionVolume <= sum * MERGE_GROWTH_FACTOR;
    }

    /**
     * 当合并后盒数仍超过 {@link #MAX_BOXES} 时，优先把还能装进 {@link #MAX_EXTENT} 跨度内的盒子对合并成并集盒。
     *
     * <p>并集盒完整覆盖原来两个盒子的范围，所以这种压缩<b>不丢任何关注范围</b>，
     * 只是把多次查询合并成一次，避免 {@link #capCount} 直接丢弃第 9 个之后的门范围。
     * 距离太远、无法在不超 {@code MAX_EXTENT} 的前提下合并的盒子对保持不动，最后仍由
     * {@link #capCount} 按原有“体积最大的 8 个”规则兜底（原有单测行为不变）。
     */
    private static void compactCappedUnion(List<Box> work) {
        while (work.size() > MAX_BOXES) {
            int bestI = -1, bestJ = -1;
            double bestVolume = Double.POSITIVE_INFINITY;
            for (int i = 0; i < work.size(); i++) {
                Box a = work.get(i);
                for (int j = i + 1; j < work.size(); j++) {
                    Box b = work.get(j);
                    double spanX = Math.max(a.maxX, b.maxX) - Math.min(a.minX, b.minX);
                    if (spanX > MAX_EXTENT) continue;
                    double spanY = Math.max(a.maxY, b.maxY) - Math.min(a.minY, b.minY);
                    if (spanY > MAX_EXTENT) continue;
                    double spanZ = Math.max(a.maxZ, b.maxZ) - Math.min(a.minZ, b.minZ);
                    if (spanZ > MAX_EXTENT) continue;
                    double volume = spanX * spanY * spanZ;
                    if (volume < bestVolume) {
                        bestVolume = volume;
                        bestI = i;
                        bestJ = j;
                    }
                }
            }
            if (bestI < 0) break;
            work.set(bestI, work.get(bestI).union(work.get(bestJ)));
            work.remove(bestJ);
        }
    }

    /**
     * 数量上限裁剪：体积大的优先保留。
     *
     * <p>平局用 {@link #BOX_ORDER} 定序，保证同一组输入永远得到同一个结果——
     * 否则"这一 tick 保留哪几个范围"会随哈希顺序漂移，表现为门偶尔抖动。
     */
    private static List<Box> capCount(List<Box> boxes) {
        if (boxes.size() <= MAX_BOXES) {
            return List.copyOf(boxes);
        }
        List<Box> ranked = new ArrayList<>(boxes);
        ranked.sort((a, b) -> {
            int byVolume = Double.compare(b.volume(), a.volume());
            return byVolume != 0 ? byVolume : BOX_ORDER.compare(a, b);
        });
        List<Box> kept = new ArrayList<>(ranked.subList(0, MAX_BOXES));
        kept.sort(BOX_ORDER);
        return List.copyOf(kept);
    }
}

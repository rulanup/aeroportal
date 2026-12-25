package com.aeroportal.compat;

import com.aeroportal.frame.InterestRanges;
import com.aeroportal.frame.PoseDiffVelocityTracker;
import com.aeroportal.frame.SableVelocityUnits;
import com.aeroportal.frame.SubLevelRefreshPolicy;
import com.aeroportal.portal.CrossPortalCollisionSources;
import com.aeroportal.portal.FrameSpace;
import com.aeroportal.portal.FrameVelocity;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.Pose;
import dev.ryanhcode.sable.companion.ClientSubLevelAccess;
import dev.ryanhcode.sable.companion.SableCompanion;
import dev.ryanhcode.sable.companion.SubLevelAccess;
import dev.ryanhcode.sable.companion.math.BoundingBox3d;
import dev.ryanhcode.sable.companion.math.BoundingBox3dc;
import dev.ryanhcode.sable.companion.math.Pose3dc;
import java.lang.ref.WeakReference;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import org.joml.Quaterniond;
import org.joml.Vector3d;

/**
 * Sable（Create Aeronautics 的物理库）子层级姿态接入层。
 *
 * <p><b>为什么从反射改成编译期依赖：</b>早期没有官方文档，只能靠 {@code Class.forName}
 * 猜类名，猜不到就永久降级。后来确认 Sable 官方提供了 <b>sable-companion</b>——
 * 一个可以 JiJ 的兼容库，自带全部方法的"安全默认实现"，装了 Sable 时由 Sable 覆盖。
 * 于是这里可以直接对着真实签名编译，不用再猜。
 *
 * <p><b>失败行为：</b>仍然一律降级为"不在场"（返回 empty）。兼容层不许因为另一个 mod
 * 的类加载问题把主 mod 带崩，这条约束没变。
 *
 * <h2>索引是按需建立的，不是每 tick 全量重建</h2>
 *
 * <p><b>改动前的实现</b>（2026-12 之前）：每 tick 用 ±3e7 的世界包围盒调一次
 * {@code getAllIntersecting}，把所有子层级拉一遍、按 UUID 建索引、逐个采样姿态做速度差分。
 * 服务端 tick 一次、渲染帧一次（单机集成服务器上两者同时存在）。在只有一艘船的开发世界里
 * 这没有成本；在大整合包里几十艘船时，每 tick 要做几十次姿态换算 + 四元数分配 + 哈希表写入，
 * 而且<b>与"这一 tick 有没有人关心那艘船"完全无关</b>。
 *
 * <p><b>改动后的模型</b>分三层：
 * <ol>
 *   <li><b>声明</b>：调用方用 {@link #declareInterest} / {@link #declareInterestAround}
 *       按门/相机/传送点的位置声明"我关心的世界范围"。声明是<b>幂等</b>的，每帧每 tick
 *       无脑调用即可，合并与去重由 {@link InterestRanges} 负责。</li>
 *   <li><b>决策</b>：{@link SubLevelRefreshPolicy} 决定这一 tick 是"只查声明的范围"、
 *       "全量回扫一次"、还是"什么都不做"（同 tick 去重、周期回扫、miss 触发的强制回扫）。</li>
 *   <li><b>索引</b>：服务端/客户端各自的索引表只保留"UUID → access"的<b>成员关系</b>。
 *       姿态是每次现取的（{@code logicalPose()}），<b>不是缓存值</b>——这一点很关键：
 *       它意味着索引过期不会让门的位置变旧，只会让<b>新出现</b>的子层级在一小段时间内查不到。</li>
 * </ol>
 *
 * <h2>为什么范围要封顶、要合并、要裁剪</h2>
 *
 * <p>用 {@code javap} 对 Sable 2.0.6 的 {@code ActiveSableCompanion#getAllIntersecting}
 * 做过确认：它转发到 {@code SubLevelContainer#queryIntersecting}，而后者是
 * <pre>new ListBackedFilterIterator(box::intersects, allSubLevels)</pre>
 * ——一个对<b>全部子层级</b>的惰性过滤。也就是说包围盒只影响<b>过滤结果</b>，
 * <b>不影响遍历次数</b>。由此得出三条必须写进代码的结论（都在 {@link InterestRanges} 里实现）：
 * <ul>
 *   <li>每个声明范围 = 一次 O(N) 谓词遍历 ⇒ 范围数量必须硬上限（{@code MAX_BOXES}）；</li>
 *   <li>合并相邻范围能直接减少遍历次数 ⇒ 合并，但<b>不能</b>把相距很远的范围并成一个大盒子，
 *       那会让并集与中间所有船相交，等于退化回全量查询；</li>
 *   <li>裁剪掉荒谬范围（NaN、plot 坐标当成世界坐标、整盒在世界外）⇒ 坏输入不允许
 *       悄悄变成一次全量扫描。</li>
 * </ul>
 *
 * <p>所以本次优化的收益不是"让 Sable 的扫描变快"（那不可能，它是线性过滤），而是：
 * <b>①</b> 把"每 tick 每侧一次全量"降到"每 N tick 一次全量，或者只查声明范围"；
 * <b>②</b> 把每 tick 的<b>姿态换算 / 四元数分配 / 速度差分 / 哈希写入</b>从"全部船"降到
 * "范围内的船"。第二项与船数成正比，在几十艘船的场景里是主要收益。
 *
 * <h2>为什么还留着全量回扫</h2>
 *
 * <p>两个现有调用点（{@code AeroPortals#onServerTick}、{@code PortalRenderHook#onRenderLevel}）
 * 目前不声明任何范围。为了保证"一行都不改也不回退"，无人声明范围时仍走全量枚举，
 * 但频率从<b>每 tick</b>降到<b>每 {@link SubLevelRefreshPolicy#DEFAULT_FULL_SCAN_INTERVAL_TICKS}
 * tick</b>。全量路径同时也是"声明漏了"的兜底：任何一次索引 miss 都会在
 * {@link SubLevelRefreshPolicy#DEFAULT_FORCED_SCAN_INTERVAL_TICKS} tick 内触发一次全量回扫。
 *
 * <h2>两侧的计数器不能混用（这是本次顺手修掉的既有缺陷）</h2>
 *
 * <p>服务端用 {@code getServer().getTickCount()}，客户端用 {@code level.getGameTime()}，
 * 两个计数器<b>起点与速率都不同</b>（单机里 gameTime 是世界年龄，通常远大于 tick 计数）。
 * 改动前的实现让两侧共用一个 {@link PoseDiffVelocityTracker}：差分用 {@code tick - 上次 tick}，
 * 于是客户端的一次采样会让服务端的下一次采样算出巨大的 dt（速度被稀释成接近零），
 * 反之算出负 dt（速度直接变成零）。因此本类<b>每侧各持一份</b>速度跟踪器与刷新策略；
 * 索引条目的"最近见到"时间也改用<b>全局单调代次</b>而不是调用方的 tick，
 * 否则一侧的 tick 会让另一侧的条目被误判为过期而提前淘汰。
 *
 * <h2>速度：直供为主，差分为降级</h2>
 *
 * <p>参考系速度现在优先向 Sable 直取（{@link #velocityAt} / {@link #velocityOfSubLevel}），
 * {@link PoseDiffVelocityTracker} 退居降级路径（Sable 不在场、索引里没有该船、直供抛异常）。
 * 直供优于差分的三条理由、以及直供自带的两个坑（单位是"每秒"要除 20、
 * {@code getVelocity} 的位置参数是子层级局部坐标要先用 {@code transformPositionInverse} 换算），
 * 都写在 {@link #velocityAt} 的注释里，改这条路径前请先读那一段。
 */
public final class SableCompat {

    /**
     * 全量回扫用的包围盒。
     *
     * <p>只在<b>回退路径</b>（无人声明范围、索引为空、或发生 miss）使用，不再是每 tick 的常态。
     * 保留 ±3e7 是为了不改变语义：这条路径必须能找到"这个世界里的任何子层级"，
     * 否则会出现"某扇门只在特定位置才跟得上船"这种极难排查的问题。
     */
    static final BoundingBox3d FULL_SCAN_BOX =
            new BoundingBox3d(-3.0e7, -1.0e5, -3.0e7, 3.0e7, 1.0e5, 3.0e7);

    /**
     * 索引条目：子层级 access + 最近一次被枚举到的<b>扫描代次</b>。
     *
     * <p>为什么必须记时间戳：索引要能被回收。一艘船被拆掉之后，它的 UUID 如果不淘汰，
     * 就会永久占着一条"看起来存在、其实已经不存在"的索引——{@code poseOfSubLevel} 会返回
     * 一个陈旧的 access（或抛异常被吞掉），表现为门停在原地。<b>没有淘汰机制 = 索引无界增长</b>，
     * 这在长时间运行的服务器上是内存泄漏，不只是性能问题。
     *
     * <p>为什么记"代次"而不是调用方的 tick：两侧的 tick 计数器不同源（见类注释），
     * 混用会让一侧的条目被另一侧误判过期。
     */
    private record Indexed(SubLevelAccess access, long generation) {
    }

    /**
     * 索引与速度缓存必须线程安全。
     *
     * <p>服务端与客户端的索引条目<b>分表存放</b>，不再共用一张按 UUID 互相覆盖的 map：
     * 原实现在单机集成服务器上客户端扫描会把服务端条目改写为自己的 access，随后
     * {@code releaseWorlds(true)} 按最后的 owner 删除共享条目，把服务端仍在使用的船一并删掉。
     * 分表后每一侧只写、只清自己的表，跨侧查询只读对方表，绝不删除对方条目。
     */
    private static final ConcurrentMap<UUID, Indexed> SERVER_INDEX = new ConcurrentHashMap<>();
    private static final ConcurrentMap<UUID, Indexed> CLIENT_INDEX = new ConcurrentHashMap<>();

    /** 客户端渲染姿态查询用的 UUID → ClientSubLevelAccess 表，仅客户端扫描/查询写入。 */
    private static final ConcurrentMap<UUID, ClientSubLevelAccess> CLIENT_RENDER_ACCESS =
            new ConcurrentHashMap<>();

    /** 上一次客户端渲染姿态按 UUID 全表发现扫描的 gameTime（渲染线程独占写，每 game tick 至多一次）。 */
    private static volatile long lastClientRenderLookupTick = Long.MIN_VALUE;

    private static volatile long lastClientEvictGeneration;
    private static volatile long lastServerEvictGeneration;

    /**
     * 服务端侧的「UUID → (access, level)」，专供直供速度查询使用。
     *
     * <p><b>为什么不只存一份：</b>原索引表在单机集成服务器上被两侧共用覆盖，
     * 客户端扫描与服务端扫描会互相覆盖同一条 UUID——谁最后扫描谁留下。而
     * {@code SableCompanion#getVelocity} 的分支取决于 access 的真实类型
     * （{@code ServerSubLevel} 走物理句柄，否则走姿态差分），也取决于传入的 {@code Level}
     * 能不能 {@code cast} 成 {@code ServerLevel}。服务端线程拿着客户端的 access 与
     * {@code ClientLevel} 去查，轻则走错分支，重则跨线程碰客户端状态。
     *
     * <p>所以服务端单独记一份。代价是每条船多一个 map 条目，与船数成正比，
     * 且跟着 {@link #evictStale()} 一起回收。
     *
     * <p>Level 用 {@link WeakReference} 持有：静态字段强引用 {@code ServerLevel} 会让
     * 退出的世界永远无法回收（多人服务器反复开关世界时是真实的内存泄漏）。
     */
    private static final ConcurrentMap<UUID, ServerAccess> SERVER_ACCESS = new ConcurrentHashMap<>();

    /** 一条服务端索引：access 本身由服务端索引表强引用，这里不重复持有 Level 的强引用。 */
    private record ServerAccess(SubLevelAccess access, WeakReference<Level> level) {
    }

    /**
     * 重绑后必须<b>持续</b>可解析的 access。
     *
     * <p><b>为什么需要单独一份：</b>{@link #refresh} 只枚举调用方传进来的那个 {@link Level}
     * （服务端目前恒为主世界）。一扇重绑到<b>下界/末地</b>子层级的门，其 access 只会在重绑那一刻
     * 被 {@link #remember} 塞进索引表；之后没有任何扫描会再"看见"它，
     * 于是 {@link #evictStale} 会在 {@link #INDEX_TTL_GENERATIONS} 代之后把它回收。
     * 一旦回收，{@code poseOfSubLevel} 返回 empty，{@code resolve()} 退回恒等姿态——
     * 门会从旧世界坐标<b>瞬移到 plot 网格的局部坐标</b>（几百万格之外），比不重绑还糟。
     *
     * <p>所以重绑用到的 access 在这里额外记一份，并由 {@link #refreshPinned(Side)} 每次刷新时
     * 重新盖一个当前代次（不递增 {@link #GENERATION}，避免加速其他条目的淘汰）。
     * 子层级真的被销毁时 {@code logicalPose()} 会抛异常，那时才移除——不会永久泄漏。
     */
    private static final ConcurrentMap<UUID, Pinned> PINNED = new ConcurrentHashMap<>();

    private record Pinned(SubLevelAccess access, WeakReference<Level> level) {
    }

    /** 每次真正执行的刷新扫描轮次只递增一次（不是每个 box 递增一次）；索引条目的 TTL 以轮次计。 */
    private static final AtomicLong GENERATION = new AtomicLong();

    /**
     * 一侧的完整状态：范围集合 + 刷新策略 + 速度跟踪器。
     *
     * <p>打包在一起是为了让"两侧必须各持一份"这件事在类型上就成立——
     * 改动前它们是三个散落的静态字段，很容易被后来人合并成一个（那正是上面说的缺陷）。
     */
    private record Side(String name, InterestRanges ranges, SubLevelRefreshPolicy policy,
                        PoseDiffVelocityTracker velocity) {
    }

    private static final Side CLIENT = new Side(
            "client", new InterestRanges(), new SubLevelRefreshPolicy(), new PoseDiffVelocityTracker());
    private static final Side SERVER = new Side(
            "server", new InterestRanges(), new SubLevelRefreshPolicy(), new PoseDiffVelocityTracker());

    /**
     * "有人查了一个索引里没有的 UUID" —— 服务端与客户端各自持有独立标志位。
     * 任一侧执行全量回扫只清自己的标志，不会把另一侧刚置位的 miss 一并抹掉。
     */
    private static final java.util.concurrent.atomic.AtomicBoolean SERVER_MISS_PENDING =
            new java.util.concurrent.atomic.AtomicBoolean();
    private static final java.util.concurrent.atomic.AtomicBoolean CLIENT_MISS_PENDING =
            new java.util.concurrent.atomic.AtomicBoolean();

    /** companion 失效的 WARN 只打一次：这条路径每 tick 都会失败，不限流会刷爆日志。 */
    private static volatile boolean companionFailureLogged;

    /** Sable mod 是否在加载列表中（启动完成后不变）；ModList 尚未就绪时不缓存结果。 */
    private static volatile Boolean availabilityCache;

    /** Sable 主 jar 的 EntityStickExtension.setPlotPosition 反射句柄缓存（只解析一次，含负缓存）。 */
    private static volatile boolean plotPosSetterResolved;
    private static volatile java.lang.reflect.Method plotPosSetter;

    /** MISS_HINTS 是否非空的快速标志，稳态无 miss 时索引命中路径不必进入任何 synchronized。 */
    private static volatile boolean hasMissHints;

    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("aeroportal-sable");

    /**
     * 已知查不到的 UUID（有界负缓存）。
     *
     * <p>为什么需要它：一条指向<b>已销毁</b>子层级的陈旧门链会每帧都 miss。
     * 如果每次 miss 都触发回扫，就等于把回扫变成每 {@code forcedScanInterval} tick 一次、
     * 永不停止。把 miss 过的 id 记下来之后，同一个 id 只在<b>第一次</b> miss 时触发回扫；
     * 之后要么它被索引到（从集合里移除），要么它就是真的不存在（不再浪费扫描）。
     */
    private static final java.util.Set<UUID> MISS_HINTS =
            java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<>());

    private static final int MAX_MISS_HINTS = 32;

    /**
     * 索引条目在多少次扫描没有被看到之后被回收。
     *
     * <p>400 代。单机下每 tick 两次扫描（服务端 tick + 客户端 tick），约 200 tick = 10 秒；
     * 专用服务器约 400 tick = 20 秒。取值依据：回退路径每 10 tick 全量一次，所以"活着且有人关心"
     * 的船每 10 tick 就会被刷新一次；而"只在声明范围内"被索引的船，只要调用方持续声明就会持续刷新。
     * 这么长时间没被任何一次枚举看见，意味着它要么被销毁了，要么已经离开了所有关注范围——
     * 两种情况下继续留着都是纯浪费（还会让 {@code velocityOfSubLevel} 返回一个陈旧速度）。
     */
    public static final int INDEX_TTL_GENERATIONS = 400;

    /** 上一次扫描的结果规模，供 {@link #describe()} 与调试叠加层显示。 */
    private static volatile int lastScanHits;

    /**
     * 直供成功 / 回退差分的累计次数。
     *
     * <p>为什么要计数：直供是否真的生效，从行为上几乎看不出来——差分的缺陷（相位滞后、
     * dt 平均化、首帧为零）在慢速直航时和直供的结果几乎一样。没有这两个计数器，
     * "Sable 装了但一直走降级"这种状态只能靠猜。调试叠加层与日志读 {@link #describe()} 即可。
     */
    private static final AtomicLong DIRECT_HITS = new AtomicLong();
    private static final AtomicLong FALLBACK_HITS = new AtomicLong();

    private SableCompat() {
    }

    /**
     * Sable 是否在场。
     *
     * <p>不能只看 companion 类是否存在——companion 会作为 JiJ 依赖永远在场。
     * 真正要看的是 Sable 本体有没有装。
     */
    public static boolean isAvailable() {
        // 只缓存确定的 true（ModList 一旦包含 Sable 本进程内不会移除）；
        // false 不缓存，避免在 ModList 尚未完全就绪的启动极早期调用把 false 永久锁死。
        if (Boolean.TRUE.equals(availabilityCache)) {
            return true;
        }
        try {
            net.neoforged.fml.ModList modList = net.neoforged.fml.ModList.get();
            if (modList == null) {
                return false;
            }
            boolean loaded = modList.isLoaded("sable");
            if (loaded) availabilityCache = Boolean.TRUE;
            return loaded;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 兼容层自检：Sable 在场时，companion 入口是否真的可调用。
     *
     * <h2>为什么需要这一位（"静默降级"的唯一可观测信号）</h2>
     * <p>{@link #isAvailable()} 只回答"整合包里有没有装 Sable"。它<b>不能</b>回答
     * "装的那一版 Sable 能不能被我们这套调用命中"。后者取决于两件事：
     * <ul>
     *   <li>classpath 上的 {@code sable-companion} 版本，与 Sable 本体声明的版本范围是否相容；</li>
     *   <li>Sable 本体是否真的实现了那个 companion 版本的方法（{@code SableCompanion.INSTANCE} 是否非空）。</li>
     * </ul>
     * <p>两者任一不满足时，本类的每一次调用都会抛异常并被 {@code catch} 掉——按设计降级为
     * "不在场"。代价是<b>船载门会静默失效</b>：门停在原地、姿态恒等，日志里一个字都没有。
     * 这条探针把那个状态变成一个可读的字符串（{@link #describe()} 的 {@code companion=} 字段），
     * 并在首次发现时打一条 WARN，让"装了 Sable 但没接上"不再需要靠猜。
     *
     * <h2>版本事实（2026-12 核对，不要凭印象改 build.gradle）</h2>
     * <p>对 {@code sable-neoforge-1.21.1-1.2.2.jar} 的 {@code META-INF/jarjar/metadata.json} 实读：
     * 它内置并声明 {@code dev.ryanhcode.sable-companion:sable-companion-common-1.21.1}
     * 版本范围 {@code [1.6.0,)}、artifactVersion <b>1.6.0</b>。也就是说本模组 JiJ 的 1.6.0
     * <b>正是</b> Sable 1.2.2 要求的版本——把它降到 1.4.x/1.5.x 反而会让 Sable 1.2.2 的
     * {@code [1.6.0,)} 约束不满足。所以这里不改版本，只把"是否真的接上"变成可观测量。
     *
     * @return {@code ok} / {@code sable-absent} / {@code companion-null} / {@code failed:<异常类型>}
     */
    public static String companionProbe() {
        if (!isAvailable()) {
            return "sable-absent";
        }
        try {
            Object instance = SableCompanion.INSTANCE;
            return instance == null ? "companion-null" : "ok";
        } catch (Throwable t) {
            // NoClassDefFoundError / IncompatibleClassChangeError / AbstractMethodError 都走这里：
            // 它们全是"版本对不上"的表现，必须在日志里留下类型名
            return "failed:" + t.getClass().getSimpleName();
        }
    }

    // ------------------------------------------------------------------
    // 新增：声明关注范围
    // ------------------------------------------------------------------

    /**
     * 声明"我关心这个世界范围里的子层级"。
     *
     * <p><b>这是本次改动新增的唯一入口。</b>调用方应当在自己的刷新点之前调用它，
     * 传入"这一帧/这一 tick 真正需要的世界范围"：渲染侧给相机附近的盒子，
     * 传送侧给门框附近的盒子。声明是幂等的——同一个盒子重复声明多少次，
     * 最终都只产生一次查询，因此调用方不需要自己记"这一 tick 说过了没有"。
     *
     * <p>越界、NaN、超大范围会被裁剪或丢弃（见 {@link InterestRanges}），
     * 静默处理：渲染与 tick 路径不该因为一次坏坐标就抛异常或刷日志。
     *
     * @param level 用于区分服务端/客户端两侧的范围集合；为 {@code null} 时直接忽略
     * @return 是否被接受
     */
    public static boolean declareInterest(Level level, InterestRanges.Box box) {
        if (level == null || box == null || retiredClient.get() == level) {
            return false;
        }
        if (!isAvailable()) {
            return false;
        }
        return sideOf(level).ranges().add(box);
    }

    /**
     * 声明一个以 {@code center} 为中心、{@code radius} 为半径的关注范围。
     *
     * <p>给"我知道门/相机在哪，但不想自己拼包围盒"的调用方用。半径会被
     * {@link InterestRanges#MAX_EXTENT} 裁剪，所以传一个荒谬的大半径不会变成全量查询。
     *
     * @param level  用于区分两侧；为 {@code null} 时直接忽略
     * @param center 世界坐标中心；为 {@code null} 时直接忽略
     * @param radius 半径（格）；负数/NaN 会被丢弃
     */
    public static boolean declareInterestAround(Level level, Vector3d center, double radius) {
        if (level == null || center == null) {
            return false;
        }
        return declareInterest(level,
                InterestRanges.Box.around(center.x, center.y, center.z, radius));
    }

    /**
     * 丢弃某一侧尚未被消费的声明。
     *
     * <p>切换维度、卸载世界、以及测试里需要"从干净状态开始"时用。正常路径不需要调用它：
     * {@link #refresh} 每次都会把声明取走（取走即清空），这是"范围集合不会无界增长"的保证。
     */
    public static void clearInterest(Level level) {
        if (level == null) {
            CLIENT.ranges().clear();
            SERVER.ranges().clear();
            return;
        }
        sideOf(level).ranges().clear();
    }

    /**
     * 显式请求下一次刷新做一次全量回扫。
     *
     * <p>给"我知道自己漏了"的场景用（例如命令重新绑定了门、或者客户端刚切换维度）。
     * 与 miss 触发的回扫共用同一个防抖窗口，所以不会因为被每帧调用而变成每帧回扫。
     */
    public static void requestFullRescan() {
        SERVER_MISS_PENDING.set(true);
        CLIENT_MISS_PENDING.set(true);
    }

    // ------------------------------------------------------------------
    // 刷新
    // ------------------------------------------------------------------

    /**
     * 按需刷新 UUID -&gt; 子层级 的索引。
     *
     * <p>每个游戏 tick 最多做一次实际工作，<b>而且不一定做</b>：
     * <ul>
     *   <li>有人声明了关注范围 → 只枚举这些范围（主路径）；</li>
     *   <li>没人声明 → 每 {@link SubLevelRefreshPolicy#DEFAULT_FULL_SCAN_INTERVAL_TICKS} tick
     *       做一次全量回扫（回退路径，保证现有调用点不回退）；</li>
     *   <li>发生 miss → 在防抖窗口内补一次全量回扫（安全网）；</li>
     *   <li>其余情况 → 直接返回，一次 Sable 调用都不做。</li>
     * </ul>
     *
     * <p>调用点不需要改：仍然放在已经拿得到 {@link Level} 的地方（客户端渲染帧、服务端 tick）。
     */
    public static void refresh(Level level, long gameTime) {
        if (level == null || retiredClient.get() == level || !isAvailable()) {
            // Sable 不在场或世界已退休：在任何 ranges 锁、map 清理与扫描之前直接零锁早退。
            return;
        }
        Side side = sideOf(level);
        boolean client = level.isClientSide();
        java.util.concurrent.ConcurrentMap<UUID, Indexed> index = client ? CLIENT_INDEX : SERVER_INDEX;
        java.util.concurrent.atomic.AtomicBoolean missFlag =
                client ? CLIENT_MISS_PENDING : SERVER_MISS_PENDING;

        // 注意顺序：先问"有没有声明"再决策，但只在真的要按范围查时才 drain。
        // 反过来（先 drain 再决策）会在"这一 tick 已经刷新过"时把调用方的声明丢掉，
        // 下一 tick 就变成"没人声明"→ 退化回全量回扫。这个 bug 很隐蔽：只在
        // "渲染帧比 tick 快"或"服务端两个 handler 顺序颠倒"时才出现。
        boolean hasRanges = side.ranges().pendingCount() > 0;
        SubLevelRefreshPolicy.Mode mode = side.policy().decide(
                gameTime, hasRanges, missFlag.get(), index.isEmpty());
        if (mode == SubLevelRefreshPolicy.Mode.NONE) {
            return;
        }
        // 每一轮刷新只递增一次扫描代次：同一次刷新的多个兴趣盒共享同一个代次，
        // 不再按盒子数加速其它条目的 TTL 倒计时。
        long generation = GENERATION.incrementAndGet();
        boolean scannedOk = false;
        try {
            if (mode == SubLevelRefreshPolicy.Mode.RANGED) {
                List<InterestRanges.Box> boxes = side.ranges().drain();
                int hits = 0;
                for (InterestRanges.Box box : boxes) {
                    hits += scan(level, box, generation, side);
                }
                lastScanHits = hits;
                scannedOk = true;
            } else {
                lastScanHits = scan(level, null, generation, side);
                // 全量回扫时顺手把"玩家所在的船"直接索引一遍。
                // 这是 O(玩家数) 的精确发现，不需要包围盒，也不依赖任何声明——
                // 它覆盖了最常见的一类：玩家站在船上，那艘船上有一扇门。
                indexTrackedShips(level, gameTime, side, generation);
                scannedOk = true;
            }
        } catch (Throwable t) {
            // 枚举失败<b>不再清空索引</b>。改动前是 clear()，那会让一次偶发异常把所有门
            // 打回恒等姿态（船载门整体偏移），比"这一 tick 少更新几艘船"糟糕得多。
            // 保持旧索引 + 下一 tick 重试，是更安全的降级。
            warnCompanionOnce(t);
        }
        if (mode == SubLevelRefreshPolicy.Mode.FULL && scannedOk) {
            // 只消费本侧的 miss 标志；RANGED 或失败时不抹掉等待中的 miss。
            missFlag.set(false);
        }
        refreshPinned(side);
        long lastEvict = client ? lastClientEvictGeneration : lastServerEvictGeneration;
        if (mode == SubLevelRefreshPolicy.Mode.FULL || generation - lastEvict >= 40) {
            if (client) lastClientEvictGeneration = generation;
            else lastServerEvictGeneration = generation;
            evictStale();
        }
    }

    /**
     * 给重绑得到的 access 续命（见 {@link #PINNED}）。
     *
     * <p>用当前代次覆盖，不递增 {@link #GENERATION}：否则每多一条 pinned 条目，
     * 其他条目的"400 代 TTL"在墙钟时间上就被缩短一次。
     */
    private static void refreshPinned(Side side) {
        if (PINNED.isEmpty()) {
            return;
        }
        boolean client = side == CLIENT;
        ConcurrentMap<UUID, Indexed> index = client ? CLIENT_INDEX : SERVER_INDEX;
        long generation = GENERATION.get();
        for (Map.Entry<UUID, Pinned> entry : PINNED.entrySet()) {
            Pinned pinned = entry.getValue();
            if (pinned == null || pinned.access() == null) {
                PINNED.remove(entry.getKey(), pinned);
                continue;
            }
            // 先取 Level 做侧别过滤：服务端刷新绝不触碰客户端条目的 logicalPose，反之亦然。
            Level level = pinned.level().get();
            if (level == null) {
                PINNED.remove(entry.getKey(), pinned);
                continue;
            }
            if (level.isClientSide() != client || retiredClient.get() == level) continue;
            try {
                if (pinned.access().logicalPose() == null) {
                    PINNED.remove(entry.getKey(), pinned);
                    continue;
                }
            } catch (Throwable t) {
                // 子层级已销毁：撤销 pin，让正常淘汰把它收走
                PINNED.remove(entry.getKey(), pinned);
                continue;
            }
            index.put(entry.getKey(), new Indexed(pinned.access(), generation));
            if (!client) {
                SERVER_ACCESS.put(entry.getKey(), new ServerAccess(pinned.access(), pinned.level()));
            }
        }
    }

    /**
     * 枚举一个范围（{@code box == null} 表示全量回扫），把结果并入对应侧索引。
     *
     * @return 本次枚举到的子层级数量（性能证据）
     */
    private static int scan(Level level, InterestRanges.Box box, long generation, Side side) {
        BoundingBox3d query = box == null
                ? FULL_SCAN_BOX
                : new BoundingBox3d(box.minX(), box.minY(), box.minZ(), box.maxX(), box.maxY(), box.maxZ());
        int hits = 0;
        for (SubLevelAccess access : SableCompanion.INSTANCE.getAllIntersecting(level, query)) {
            if (index(level, access, generation, side)) {
                hits++;
            }
        }
        return hits;
    }

    /**
     * 把一条枚举结果并入对应侧索引。
     *
     * <p>不再为速度差分采样 {@code logicalPose()}：{@code velocityAt}/{@code velocityOfSubLevel}
     * 当前在生产代码中没有调用方（传送速度使用相对映射），原实现对每艘扫描到的船都做一次
     * 约 10 个对象的姿态换算和四元数差分，是纯死计算。索引只负责 UUID → access 成员关系，
     * 姿态在查询时现取，因此本来也不依赖这里的差分采样。
     */
    private static boolean index(Level level, SubLevelAccess access, long generation, Side side) {
        if (access == null) {
            return false;
        }
        UUID id = access.getUniqueId();
        if (id == null) {
            return false;
        }
        boolean client = level != null && level.isClientSide();
        if (client) {
            CLIENT_INDEX.put(id, new Indexed(access, generation));
            if (access instanceof ClientSubLevelAccess clientAccess) {
                CLIENT_RENDER_ACCESS.put(id, clientAccess);
            }
        } else {
            SERVER_INDEX.put(id, new Indexed(access, generation));
            if (level != null) {
                SERVER_ACCESS.put(id, new ServerAccess(access, new WeakReference<>(level)));
            }
        }
        // 找到了就从负缓存里移除：下次它再 miss 时应当重新触发回扫（稳态无 miss 时零锁跳过）
        if (hasMissHints) {
            synchronized (MISS_HINTS) {
                MISS_HINTS.remove(id);
                hasMissHints = !MISS_HINTS.isEmpty();
            }
        }
        return true;
    }

    /**
     * 把"玩家所在的子层级"直接并入索引。
     *
     * <p>为什么不走包围盒：Sable 的 {@code getTrackingOrVehicleSubLevel(entity)} 是 O(1) 的
     * 精确查询（先看实体跟踪的子层级，再看它的载具所在的子层级），比"用盒子去筛"既准又便宜。
     * 这一条覆盖了船载门最常见的场景，而且完全不依赖调用方声明范围。
     *
     * <p>只做<b>增量</b>：查不到就跳过，绝不移除已有索引——它是发现路径，不是权威列表。
     */
    private static void indexTrackedShips(Level level, long tick, Side side, long generation) {
        for (Player player : level.players()) {
            try {
                index(level, SableCompanion.INSTANCE.getTrackingOrVehicleSubLevel(player),
                        generation, side);
            } catch (Throwable ignored) {
                // 单个实体查询失败不该影响整次刷新（实体刚跨维度、Sable 内部状态未就绪都会走到这里）
            }
        }
    }

    /**
     * 计算当前仍被任一门（服务端存档或客户端同步缓存）引用的 SubLevel UUID 集合。
     * 每轮淘汰计算一次局部集合，绝不在逐条索引循环里重复计算。
     */
    private static java.util.Set<UUID> referencedSubLevelIds() {
        java.util.Set<UUID> ids = new java.util.HashSet<>(PINNED.keySet());
        collectSubLevelIds(CrossPortalCollisionSources.linkView(false), ids);
        collectSubLevelIds(CrossPortalCollisionSources.linkView(true), ids);
        return ids;
    }

    static void collectSubLevelIds(Iterable<PortalLink> links, java.util.Set<UUID> out) {
        if (links == null) return;
        try {
            for (PortalLink link : links) {
                if (link == null) continue;
                if (link.a() != null && link.a().space() instanceof FrameSpace.SubLevel a) {
                    if (a.id() != null) out.add(a.id());
                }
                if (link.b() != null && link.b().space() instanceof FrameSpace.SubLevel b) {
                    if (b.id() != null) out.add(b.id());
                }
            }
        } catch (Throwable ignored) {
            // 列表并发变更时保留已收集的保护集，其余由下一轮淘汰兜底。
        }
    }

    /**
     * 回收长时间没被枚举到的非引用索引条目。仍被门端点引用的 UUID（以及 PINNED 中的 UUID）
     * 永不按 TTL 驱逐：它们的姿态每次查询现取 {@code logicalPose()}，不依赖扫描刷新，
     * 驱逐只会制造"每 25 tick 跳回恒等/原点再回扫"的闪跳。
     *
     * <p>用 {@code remove(key, value)} 而不是 {@code remove(key)}：并发下如果另一个线程
     * 刚好刷新了同一条（value 变了），无条件删除会把新条目一起删掉，表现为"船突然不动了"。
     * 每一侧只清理自己的表，绝不触碰另一侧条目。
     */
    private static void evictStale() {
        java.util.Set<UUID> protectedIds = referencedSubLevelIds();
        long now = GENERATION.get();
        evictMap(SERVER_INDEX, now, protectedIds, true);
        evictMap(CLIENT_INDEX, now, protectedIds, false);
        for (UUID key : CLIENT_RENDER_ACCESS.keySet()) {
            if (!CLIENT_INDEX.containsKey(key) && !protectedIds.contains(key)) {
                CLIENT_RENDER_ACCESS.remove(key);
            }
        }
    }

    private static void evictMap(ConcurrentMap<UUID, Indexed> map, long now,
                                 java.util.Set<UUID> protectedIds, boolean server) {
        if (map.isEmpty()) return;
        for (Map.Entry<UUID, Indexed> entry : map.entrySet()) {
            UUID id = entry.getKey();
            Indexed indexed = entry.getValue();
            if (indexed == null || protectedIds.contains(id)) continue;
            if (now - indexed.generation() > INDEX_TTL_GENERATIONS && map.remove(id, indexed)) {
                if (server) {
                    SERVER.velocity().forget(id);
                    SERVER_ACCESS.remove(id);
                } else {
                    CLIENT.velocity().forget(id);
                    CLIENT_RENDER_ACCESS.remove(id);
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // 查询（签名保持不变）
    // ------------------------------------------------------------------

    /**
     * 取某个子层级当前（logical）姿态。
     *
     * <p><b>姿态是现取的，不是缓存值。</b>索引只回答"这个 UUID 存在吗"，
     * 真正的姿态每次调用 {@code logicalPose()} 现拿。因此"索引每 N tick 才刷新一次"
     * 不会让门的位置变旧，只会让新出现的船在最多 N tick 内查不到。
     *
     * <p>查不到时置一次 miss 信号：这是"声明范围漏了这艘船"的唯一线索，
     * 由下一次 {@link #refresh} 消费成一次全量回扫。重复 miss 同一个 id 不会反复触发
     * （见 {@link #MISS_HINTS}）。
     *
     * @return 索引里没有该 UUID、或 Sable 不在场时返回 empty（上层按恒等姿态处理）
     */
    public static Optional<Pose> poseOfSubLevel(UUID subLevelId) {
        // ConcurrentHashMap 不接受 null 键，且未装 Sable 时必须在任何 map 查询与 synchronized 锁之前早退。
        if (subLevelId == null || !isAvailable()) {
            return Optional.empty();
        }
        // 服务端优先 SERVER_ACCESS：保证服务端逻辑线程拿到服务端 access，而不是客户端渲染侧条目。
        ServerAccess server = SERVER_ACCESS.get(subLevelId);
        if (server != null && server.access() != null) {
            try {
                return Optional.of(toPose(server.access().logicalPose()));
            } catch (Throwable ignored) {
                // 服务端条目失效时继续尝试索引表，而不是直接放弃。
            }
        }
        Indexed indexed = SERVER_INDEX.get(subLevelId);
        if (indexed == null) {
            indexed = CLIENT_INDEX.get(subLevelId);
        }
        if (indexed == null) {
            noteMiss(subLevelId);
            return Optional.empty();
        }
        try {
            return Optional.of(toPose(indexed.access().logicalPose()));
        } catch (Throwable t) {
            return Optional.empty();
        }
    }

    /**
     * 记录一次 miss（两侧 miss 标志独立，全量回扫只消费本侧标志）。
     *
     * <p>节流：只要已有一个 miss 标志在等待回扫，后续重复 miss 走无锁 fast-path 直接返回，
     * 不再反复进入 {@code MISS_HINTS} 的 synchronized 块或分配节点。
     */
    private static void noteMiss(UUID subLevelId) {
        if (subLevelId == null || !isAvailable()) {
            return;
        }
        if (SERVER_MISS_PENDING.get() && CLIENT_MISS_PENDING.get()) {
            return;
        }
        boolean knownMiss;
        synchronized (MISS_HINTS) {
            knownMiss = MISS_HINTS.contains(subLevelId);
            if (!knownMiss && MISS_HINTS.size() < MAX_MISS_HINTS) {
                MISS_HINTS.add(subLevelId);
                hasMissHints = true;
            }
        }
        if (knownMiss && SERVER_MISS_PENDING.get() == false && CLIENT_MISS_PENDING.get() == false) {
            // 已知的陈旧 miss id 且两侧当前都不在等回扫：不打断当前工作，由周期回扫兜底。
            return;
        }
        SERVER_MISS_PENDING.set(true);
        CLIENT_MISS_PENDING.set(true);
    }

    /**
     * 客户端渲染线程专用的插值渲染姿态查询（冻结接口，供 {@code PortalRenderHook} 调用）。
     *
     * <p>按 UUID 在客户端子层级索引中查找实现 {@link ClientSubLevelAccess} 的子层级，
     * 取 {@code ClientSubLevelAccess.renderPose()}（Sable 内部已按 partialTick 缓存），
     * 不再拿船体局部坐标去 {@code getContainingClient} 错查 plot chunk。缓存未收录时
     * 每个 game tick 最多遍历一次 companion 客户端子层级列表做精确 UUID 匹配。
     * 纯只读查询：不写逻辑姿态历史、不做速度差分、不置 miss/全量回扫标志。
     */
    public static Optional<Pose> renderPoseOfSubLevel(UUID subLevelId) {
        if (subLevelId == null || !isAvailable()) {
            return Optional.empty();
        }
        try {
            if (net.neoforged.fml.loading.FMLLoader.getDist() != net.neoforged.api.distmarker.Dist.CLIENT) {
                return Optional.empty();
            }
            ClientSubLevelAccess access = CLIENT_RENDER_ACCESS.get(subLevelId);
            if (access == null) {
                net.minecraft.world.level.Level clientLevel = SableCompanion.INSTANCE.getClientLevel();
                if (clientLevel == null || !clientLevel.isClientSide()) {
                    return Optional.empty();
                }
                long gameTime = clientLevel.getGameTime();
                if (gameTime != lastClientRenderLookupTick) {
                    lastClientRenderLookupTick = gameTime;
                    long generation = GENERATION.get();
                    for (SubLevelAccess candidate :
                            SableCompanion.INSTANCE.getAllIntersecting(clientLevel, FULL_SCAN_BOX)) {
                        if (candidate instanceof ClientSubLevelAccess clientCandidate
                                && clientCandidate.getUniqueId() != null) {
                            UUID id = clientCandidate.getUniqueId();
                            CLIENT_RENDER_ACCESS.put(id, clientCandidate);
                            CLIENT_INDEX.putIfAbsent(id, new Indexed(candidate, generation));
                        }
                    }
                    access = CLIENT_RENDER_ACCESS.get(subLevelId);
                }
            }
            if (access == null || !subLevelId.equals(access.getUniqueId())) {
                return Optional.empty();
            }
            dev.ryanhcode.sable.companion.math.Pose3dc render = access.renderPose();
            if (render == null) {
                return Optional.empty();
            }
            return Optional.of(toPose(render));
        } catch (Throwable t) {
            // 兼容层降级：Sable 版本/客户端上下文不可用时安静返回 empty，由调用方走既有回退。
            return Optional.empty();
        }
    }

    /**
     * 把 Sable 的姿态换算成我们的 {@link Pose}。
     *
     * <p>两者的变换公式不同，这一步不能省：
     * <ul>
     *   <li>我们的：{@code p' = R*p + position}</li>
     *   <li>Sable 的：{@code p' = pos + R*(p - rp) + rp}</li>
     * </ul>
     * 后者绕 {@code rotationPoint} 旋转。两者等价的充要条件是
     * {@code position = pos + rp - R*rp}。多数载具的 rotationPoint 是零，
     * 但把它显式折进去，才能保证"绕非原点旋转"的载具也不会错位。
     */
    private static Pose toPose(Pose3dc pose) {
        // 换算逻辑放在 Pose.fromRotatedAbout 里，那样才能纯数学单测（这里拿不到 Pose3dc 的实现）
        return Pose.fromRotatedAbout(
                new Vector3d(pose.position()),
                new Quaterniond(pose.orientation()),
                new Vector3d(pose.rotationPoint()));
    }

    /**
     * 查某个世界坐标属于哪个子层级（不在任何子层级里则返回 empty）。
     *
     * <p>建门时用它决定这扇门是"世界门"还是"船载门"。Sable 的子层级方块位于 plot 网格里
     * 的极远坐标，所以玩家在船上点出来的 {@code BlockPos} 其实是 plot 坐标——
     * 这正是为什么不能一律按世界坐标记录。
     *
     * <p>这条路径<b>不走索引</b>：{@code getContaining} 是 plot 网格的 O(1) 查表
     * （{@code SubLevelContainer#getPlot(chunkX, chunkZ)}），比任何枚举都便宜，
     * 所以它不需要关心索引是否新鲜。
     */
    public static java.util.Optional<UUID> subLevelAt(Level level, Vector3d worldPos) {
        if (level == null || worldPos == null || !isAvailable()) {
            return java.util.Optional.empty();
        }
        try {
            SubLevelAccess access = SableCompanion.INSTANCE.getContaining(level, worldPos);
            if (access == null || access.getUniqueId() == null) {
                return java.util.Optional.empty();
            }
            // 建门路径拿到 access 后立即并入索引：否则下一次 resolve 若 CACHE 尚未刷新，
            // 会把刚写入的 plot 局部坐标当世界坐标。这里与重绑路径共用同一份 remember。
            remember(level, access);
            return java.util.Optional.of(access.getUniqueId());
        } catch (Throwable t) {
            return java.util.Optional.empty();
        }
    }

    /**
     * 把世界坐标换算成子层级局部坐标。
     *
     * <p>为什么必须换算：{@code PortalEndpoint} 对 SubLevel 存的是**局部**原点，
     * 由 {@code resolve()} 用姿态变换回世界。直接把 plot 坐标存进 localOrigin，
     * 就会变成"局部坐标是几百万"的荒谬值，传送和渲染都会当场崩。
     */
    public static java.util.Optional<Vector3d> toSubLevelLocal(UUID subLevelId, Vector3d worldPos) {
        if (!isAvailable()) {
            return java.util.Optional.empty();
        }
        Indexed indexed = subLevelId == null ? null : SERVER_INDEX.get(subLevelId);
        if (indexed == null && subLevelId != null) {
            indexed = CLIENT_INDEX.get(subLevelId);
        }
        if (indexed == null || worldPos == null) {
            if (subLevelId != null && worldPos != null) {
                // 这也是"漏了一艘船"的信号：建门时算不出局部坐标会让门落到世界原点附近
                noteMiss(subLevelId);
            }
            return java.util.Optional.empty();
        }
        try {
            net.minecraft.world.phys.Vec3 local = indexed.access().logicalPose().transformPositionInverse(
                    new net.minecraft.world.phys.Vec3(worldPos.x, worldPos.y, worldPos.z));
            return java.util.Optional.of(new Vector3d(local.x, local.y, local.z));
        } catch (Throwable t) {
            return java.util.Optional.empty();
        }
    }

    // ------------------------------------------------------------------
    // 物理化重绑：World 端点 -> 子层级端点
    // ------------------------------------------------------------------

    /** 世界包围盒兜底查询用的探针半边长（格）。只要包住一个点即可，不参与精度计算。 */
    private static final double CONTAIN_PROBE = 1.0e-3;

    /**
     * 查一个<b>世界坐标</b>当前落在哪个子层级里；不在任何子层级里返回 {@code null}。
     *
     * <h2>为什么不能只调一次 {@code getContaining}</h2>
     * <p>{@code getContaining(level, pos)} 是对 <b>plot 网格</b>的 O(1) 查表
     * （{@code SubLevelContainer#getPlot(chunkX, chunkZ)}，见 {@code ActiveSableCompanion} 的字节码），
     * 它回答的是"这个坐标所在的 chunk 是不是某个子层级的 plot"——也就是给<b>方块自身坐标</b>用的。
     * 建门时玩家在船上点出来的 {@code BlockPos} 恰好就是 plot 坐标，所以那条路径一直是对的。
     *
     * <p>但"门先在世界里建好、之后才被 Sable 物理化"时，端点里冻结的是<b>旧世界坐标</b>，
     * 方块已经搬到 plot 网格去了，这个坐标不再是任何 plot chunk。此时只能反过来问：
     * 哪个子层级的<b>世界包围盒</b>（{@code SubLevel#boundingBox()} 返回的是
     * {@code globalBounds}，即已按姿态变换到世界的 AABB）还盖着这个点。
     * 所以这里先走廉价的 plot 查表，查不到再用一个极小的探针盒子过一遍
     * {@code getAllIntersecting}（它本身就是 O(N) 过滤，见类注释）。
     *
     * <p>多个子层级的 AABB 重叠时取<b>体积最小</b>的那个：门贴在船上，通常属于包住它的
     * 最紧凑的那一层，而不是外面套着的另一艘更大的船。
     *
     * <p>成本：plot 查表是 O(1)；兜底是 O(N) 子层级过滤。调用方必须自己限频/限次
     * （{@code PortalRebindService} 每 N tick 只处理少量端点），不要每 tick 对每扇门调用。
     */
    public static SubLevelAccess subLevelContaining(Level level, Vector3d worldPos) {
        if (level == null || worldPos == null || !isAvailable()) {
            return null;
        }
        try {
            SubLevelAccess direct = SableCompanion.INSTANCE.getContaining(level, worldPos);
            if (direct != null) {
                return direct;
            }
            return smallestContainingBox(level, worldPos);
        } catch (Throwable t) {
            // 兼容层的老规矩：另一个 mod 的问题不许把主 mod 带崩，降级成"查不到"。
            warnCompanionOnce(t);
            return null;
        }
    }

    /** 用极小探针盒子筛出世界 AABB 真正包含该点的子层级，取体积最小者。 */
    private static SubLevelAccess smallestContainingBox(Level level, Vector3d worldPos) {
        BoundingBox3d probe = new BoundingBox3d(
                worldPos.x - CONTAIN_PROBE, worldPos.y - CONTAIN_PROBE, worldPos.z - CONTAIN_PROBE,
                worldPos.x + CONTAIN_PROBE, worldPos.y + CONTAIN_PROBE, worldPos.z + CONTAIN_PROBE);
        SubLevelAccess best = null;
        double bestVolume = Double.POSITIVE_INFINITY;
        for (SubLevelAccess candidate : SableCompanion.INSTANCE.getAllIntersecting(level, probe)) {
            if (candidate == null) {
                continue;
            }
            BoundingBox3dc box;
            try {
                box = candidate.boundingBox();
            } catch (Throwable ignored) {
                // 刚被销毁/还没算好包围盒的条目：跳过这一条，不影响其他候选
                continue;
            }
            if (box == null || !box.contains(worldPos)) {
                continue;
            }
            double volume = box.volume();
            if (volume < bestVolume) {
                bestVolume = volume;
                best = candidate;
            }
        }
        return best;
    }

    /**
     * 把一条 {@link FrameSpace.World} 端点重绑成它当前所在子层级的局部端点。
     *
     * <p>找不到子层级、Sable 不在场、端点本来就不是 World、或换算抛异常时一律返回 empty，
     * 调用方保持原样——<b>重绑是修复手段，不是必须成功的步骤</b>，失败绝不能让门消失或报错。
     *
     * <p>成功后顺手把 access 并入索引（{@link #remember}），这样同一 tick 里随后的
     * {@code resolve()} / {@code poseOfSubLevel()} 立刻能查到姿态，不用等下一轮扫描。
     */
    public static Optional<PortalEndpoint> rebindToSubLevel(Level level, PortalEndpoint endpoint) {
        if (level == null || endpoint == null || !isAvailable()
                || !(endpoint.space() instanceof FrameSpace.World)) {
            return Optional.empty();
        }
        SubLevelAccess access = subLevelContaining(level, endpoint.localOrigin());
        if (access == null) {
            return Optional.empty();
        }
        UUID id = access.getUniqueId();
        if (id == null) {
            return Optional.empty();
        }
        try {
            PortalEndpoint rebound = toSubLevelEndpoint(id, toPose(access.logicalPose()), endpoint);
            remember(level, access);
            return Optional.of(rebound);
        } catch (Throwable t) {
            warnCompanionOnce(t);
            return Optional.empty();
        }
    }

    /**
     * 纯数学核心：把 World 端点换算成"同一世界几何"在给定姿态下的局部端点。
     *
     * <h2>为什么逆的是 {@link Pose} 而不是直接逆 {@code Pose3dc}</h2>
     * <p>契约是 {@code rebound.resolve(provider) == 原世界几何}，而 {@code resolve()} 用的是
     * {@link #toPose} 产出的 {@link Pose}（{@code p' = R*p + position}）。因此这里必须逆<b>同一份</b>
     * Pose：{@code local = R⁻¹·(world - position)}、{@code axis = normalize(R⁻¹·axis)}。
     *
     * <p>对 {@code Pose3dc.transformPositionInverse} 不能直接照抄：它按
     * {@code R⁻¹·(p - pos) + rotationPoint} 求逆（2026-12 对 companion 1.6.0 字节码实读），
     * 而 {@link Pose#fromRotatedAbout} 把 pivot 折成 {@code position = pos + rp - R·rp}。
     * 两者在 {@code rotationPoint != 0} 时会差一个 {@code R⁻¹·rp}，直接混用会让重绑后的门
     * 整体跳一个 pivot 位移。逆 Pose 则无论 pivot 是否为 0 都能精确回环。
     *
     * <p>法向/轴：Sable 的 {@code transformNormalInverse} 是 {@code R⁻¹·n / scale}，归一化后
     * 与这里的 {@code R⁻¹·n} 完全一致，所以轴方向不受影响；<b>scale 被有意忽略</b>
     * （{@link Pose} 本身不表达缩放，{@code resolve()} 也不会施加缩放）。
     */
    public static PortalEndpoint toSubLevelEndpoint(UUID subLevelId, Pose pose, PortalEndpoint worldEndpoint) {
        if (subLevelId == null || pose == null || worldEndpoint == null) {
            throw new IllegalArgumentException("subLevelId, pose and endpoint must not be null");
        }
        Quaterniond inverse = new Quaterniond(pose.rotation()).invert();
        Vector3d localOrigin = inverse.transform(
                new Vector3d(worldEndpoint.localOrigin()).sub(pose.position()));
        Vector3d localW = normalizeOrKeep(inverse.transform(new Vector3d(worldEndpoint.axisW())));
        Vector3d localH = normalizeOrKeep(inverse.transform(new Vector3d(worldEndpoint.axisH())));
        return PortalEndpoint.onSubLevel(subLevelId, localOrigin, localW, localH,
                worldEndpoint.width(), worldEndpoint.height());
    }

    /** 单位化；零向量原样返回（退化端点的错误留给几何层去拒绝，不在这里造 NaN）。 */
    private static Vector3d normalizeOrKeep(Vector3d v) {
        return v.lengthSquared() > 1.0e-24 ? v.normalize() : v;
    }

    /**
     * 把刚发现/重绑用到的 access 并入索引，让 {@code poseOfSubLevel} 立刻可解析。
     *
     * <p>只写成员关系、不采样速度：这条路径跑在服务端 tick 里，速度由常规刷新负责。
     */
    private static void remember(Level level, SubLevelAccess access) {
        if (level != null && retiredClient.get() == level) return;
        UUID id = access == null ? null : access.getUniqueId();
        if (id == null) {
            return;
        }
        boolean client = level != null && level.isClientSide();
        long generation = GENERATION.get();
        if (client) {
            CLIENT_INDEX.put(id, new Indexed(access, generation));
            if (access instanceof ClientSubLevelAccess clientAccess) {
                CLIENT_RENDER_ACCESS.put(id, clientAccess);
            }
        } else {
            SERVER_INDEX.put(id, new Indexed(access, generation));
            if (level != null) {
                SERVER_ACCESS.put(id, new ServerAccess(access, new WeakReference<>(level)));
            }
        }
        // 记进 PINNED：常规 refresh 只枚举主世界，非主世界/未被声明范围的子层级不会被
        // 再次枚举到；pin 住并纳入不驱逐保护集，门不会因 TTL 瞬移到 plot 坐标。
        PINNED.put(id, new Pinned(access, new WeakReference<>(level)));
        if (hasMissHints) {
            synchronized (MISS_HINTS) {
                MISS_HINTS.remove(id);
                hasMissHints = !MISS_HINTS.isEmpty();
            }
        }
    }

    /**
     * 取某个子层级在<b>指定世界坐标点</b>上的速度（Sable 直供，主路径）。
     *
     * <h2>为什么直供优于姿态差分</h2>
     *
     * <p>差分（{@link PoseDiffVelocityTracker}）是我们拿两次姿态自己减出来的，它有三个绕不开的缺陷：
     * <ol>
     *   <li><b>≤1 tick 的相位滞后</b>：速度描述的是"上一次采样到这一次采样之间"的平均，
     *       而调用方是在"现在"这个时刻用它。船在加速时，门用的永远是上一 tick 的速度。</li>
     *   <li><b>dt 平均化</b>：{@link #refresh} 改成按需刷新之后，两次采样之间可能隔了好几个 tick，
     *       差分给出的是这整段时间的平均速度，短促的加减速被抹平。
     *       更糟的是两侧 tick 计数器不同源，混用会让 dt 变成两个计数器之差（速度被稀释成 0）。</li>
     *   <li><b>首帧为零</b>：第一次采样没有参照，只能返回零速度。船刚被索引到的那一刻，
     *       站在门里的玩家会得到"参考系没动"的结论。</li>
     * </ol>
     *
     * <p>直供没有这三条：Sable 给的是<b>当前这一 tick</b>的物理状态，不需要"上一次"，
     * 也不依赖我们的采样节奏。
     *
     * <h2>两个必须同时讲清的坑（它们是同一个坑的两个面）</h2>
     *
     * <p><b>① 单位：Sable 给「每秒」，我们的契约是「每 tick」。</b>
     * 换算在 {@link SableVelocityUnits#perSecondToPerTick} 里，证据也写在那儿
     * （Sable 自己拿到返回值后立刻 ×0.05 当实体速度用；物理步长就是 0.05 秒）。
     * 漏了这一步，船速会大 20 倍，而静止的船看起来完全正常——极难发现。
     *
     * <p><b>② 坐标系：{@code getVelocity} 的 {@code pos} 参数活在「子层级自身坐标系」里，不是世界坐标。</b>
     * Sable 内部算的是 {@code r = pose.transformPosition(pos) - pose.position()}，而
     * {@code transformPosition} 是「局部 → 世界」。传世界坐标进去，{@code r} 会变成
     * {@code R*(worldPos - rotationPoint)}，离船中心越远错得越离谱（而且不会报错，只会让门
     * 在远离船中心时出现越来越大的偏移）。所以这里必须先
     * {@code pose.transformPositionInverse(worldPos)} 转成局部坐标再传。
     * 这与建门时"船上点出来的 BlockPos 其实是 plot 坐标，必须换算成本地原点"是<b>同一类错误</b>，
     * 只不过那次错在写入、这次错在读取。
     *
     * <h2>点速度语义与它的代价</h2>
     *
     * <p>{@code getVelocity} 返回的是<b>查询点</b>的速度（{@code v_质心 + ω × (p - 质心)}），
     * 不是质心速度。所以这里把点速度直接当 {@code linear}、{@code angular} 置零、
     * {@code center} 取该点：点速度已经含了角速度贡献，再补一项就是重复计算。
     *
     * <p><b>代价（务必读）：</b>这样构造出的速度场只在<b>采样点</b>精确。对另一个点 {@code p'}，
     * {@code FrameVelocity#at(p')} 会退化成纯平移，丢掉 {@code ω × (p' - p)}。
     * <b>现状（2026-12-01 更新）：</b>传送侧已改为<b>相对语义</b>
     * （{@code PortalTransform#mapRelativeVelocity}，{@code d' = R·d}），
     * **不再消费参考系速度**——因为 {@code Entity#getDeltaMovement()} 在 Sable 载具上不含船速
     * （Sable 靠每 tick 改写位置携带实体），拿它当世界速度再扣源侧速度会扣掉一个不存在的量。
     * 所以本节的"点速度采样点"限制目前只影响将来若重新引入参考系速度的场景，
     * 传送路径上已经不存在。原先提到的 {@code frameVelocity(FrameSpace)} 已删除。
     * 将来若能把实体位置传下来，改成 {@code velocityAt(level, id, entityPos)} 即可精确。
     *
     * <p><b>成本：</b>一次 {@code getVelocity} = 一次物理句柄查表 + 一次四元数变换 +
     * 两三个 {@code Vector3d} 分配。调用频度是"每 tick 每端点一次"（服务端传送路径），
     * 不是渲染帧，所以<b>不做缓存</b>——加一层按 tick 的缓存只会引入"缓存键算错就返回上一 tick 速度"
     * 的新故障面，换不来可测量的收益。
     *
     * @param level      必须是该子层级所在那一侧的 {@link Level}；服务端分支会把它 cast 成
     *                   {@code ServerLevel}，客户端 {@code Level} 会走姿态差分分支
     * @param subLevelId 端点持久化的子层级 UUID；为 {@code null} 时返回 empty
     * @param worldPos   要查询的<b>世界</b>坐标点；为 {@code null} 时返回 empty
     * @return 该点的速度场；Sable 不在场、索引里没有该 UUID、或 Sable 抛异常时返回 empty
     *         （调用方按零速度处理）
     */
    public static java.util.Optional<FrameVelocity> velocityAt(Level level, UUID subLevelId, Vector3d worldPos) {
        if (level == null || subLevelId == null || worldPos == null || !isAvailable()) {
            return java.util.Optional.empty();
        }
        SubLevelAccess access = accessFor(level, subLevelId);
        if (access == null) {
            noteMiss(subLevelId);
            return java.util.Optional.empty();
        }
        try {
            FrameVelocity direct = sampleVelocityAt(level, access, worldPos);
            DIRECT_HITS.incrementAndGet();
            return java.util.Optional.of(direct);
        } catch (Throwable t) {
            // 兼容层不许因为另一个 mod 的类加载/状态问题把主 mod 带崩：这条约束贯穿整个类。
            return java.util.Optional.empty();
        }
    }

    /**
     * 按调用方所在的一侧挑一份 access。
     *
     * <p>服务端优先用 {@link #SERVER_ACCESS}：避免单机集成服务器上服务端线程碰到客户端 access，
     * 拿着 {@code ClientSubLevel} 去跑服务端查询会走错 {@code getVelocity} 分支。
     * 客户端则用客户端索引表（客户端扫描不会写 {@code SERVER_ACCESS}）。
     */
    private static SubLevelAccess accessFor(Level level, UUID subLevelId) {
        if (!level.isClientSide()) {
            ServerAccess server = SERVER_ACCESS.get(subLevelId);
            if (server != null && server.access() != null) {
                return server.access();
            }
        }
        Indexed indexed = level.isClientSide()
                ? CLIENT_INDEX.get(subLevelId) : SERVER_INDEX.get(subLevelId);
        return indexed == null ? null : indexed.access();
    }

    /**
     * 真正调 Sable 的那一步：世界坐标 → 子层级局部坐标 → 直供速度 → 单位换算。
     *
     * <p>抽成独立方法是为了让 {@link #velocityAt} 与 {@link #velocityOfSubLevel} 共用同一段换算，
     * 避免两处各写一遍、其中一处忘了 {@code transformPositionInverse} 或忘了除 20。
     */
    private static FrameVelocity sampleVelocityAt(Level level, SubLevelAccess access, Vector3d worldPos) {
        Pose3dc pose = access.logicalPose();
        // 注意：Sable 的 pos 参数是"子层级自身坐标系"，不是世界坐标（见 velocityAt 的注释②）。
        Vector3d local = pose.transformPositionInverse(worldPos, new Vector3d());
        Vector3d perSecond = SableCompanion.INSTANCE.getVelocity(level, access, local, new Vector3d());
        return SableVelocityUnits.pointVelocityToFrame(perSecond, worldPos);
    }

    /**
     * 取某个子层级当前的速度场（无位置参数的兼容入口）。
     *
     * <p><b>取不到的语义是"零速度"，不是失败</b>：调用方不需要分支，直接
     * {@code orElse(FrameVelocity.ZERO)}。Sable 不在场、索引里没有该 UUID、物理句柄还没建好
     * 都属于这种情况。
     *
     * <p><b>优先走直供</b>（见 {@link #velocityAt} 的"为什么直供优于姿态差分"），
     * 锚点取子层级的 {@code pose.position()}——那是刚体参考点在世界里的位置，
     * 也正是 Sable 自己算 {@code r} 时减掉的那个点，所以这里的点速度最接近"线速度"。
     *
     * <p><b>失败一律回退姿态差分</b>（{@link PoseDiffVelocityTracker}）。差分不是历史包袱：
     * 没有 Sable、Sable 版本行为变了、{@code getVelocity} 抛异常、{@code SERVER_ACCESS} 里
     * 没有服务端条目（例如这条船只在客户端被索引到），这些情况都只有差分能给出速度。
     * 差分的三个缺陷（相位滞后、dt 平均化、首帧为零）在这种降级场景下是可以接受的代价。
     *
     * <p>差分的另一处语义差异：差分给出的是<b>完整速度场</b>（含 angular），
     * 而直供给出的是<b>单点速度</b>（angular 为零）。也就是说"直供失败时"与"直供成功时"
     * {@code at(p)} 在远离锚点处的行为不完全一致——这是两条路径的本质差异，不是可修的 bug。
     */
    public static java.util.Optional<FrameVelocity> velocityOfSubLevel(UUID subLevelId) {
        if (subLevelId == null || !isAvailable()) {
            return java.util.Optional.empty();
        }
        ServerAccess server = SERVER_ACCESS.get(subLevelId);
        if (server == null && !SERVER_INDEX.containsKey(subLevelId) && !CLIENT_INDEX.containsKey(subLevelId)) {
            return java.util.Optional.empty();
        }
        if (server != null) {
            Level level = server.level().get();
            if (level != null) {
                try {
                    Pose3dc pose = server.access().logicalPose();
                    FrameVelocity direct =
                            sampleVelocityAt(level, server.access(), new Vector3d(pose.position()));
                    DIRECT_HITS.incrementAndGet();
                    return java.util.Optional.of(direct);
                } catch (Throwable ignored) {
                    // 落到下面的差分。可能是子层级刚被销毁、物理句柄未就绪，
                    // 或者 Sable 换了 getVelocity 的行为。降级远好过抛异常打断整个服务端 tick。
                }
            }
        }
        FALLBACK_HITS.incrementAndGet();
        return java.util.Optional.of(SERVER.velocity().lastKnown(subLevelId));
    }

    /** 当前索引里的子层级数量（调试与性能证据用）。 */
    public static int indexedCount() {
        return SERVER_INDEX.size() + CLIENT_INDEX.size();
    }

    /** 某一侧尚未被消费的声明数量（调试与测试用）。 */
    public static int pendingInterestCount(Level level) {
        return level == null ? 0 : sideOf(level).ranges().pendingCount();
    }

    /**
     * 传送后清掉 Sable 记在实体上的"我在哪艘船的 plot 坐标"。
     *
     * <p><b>为什么需要：</b>Sable 的 {@code entities_stick_sublevels/EntityMixin#sable$updateSubLevelPosition}
     * 每个 tick 都做：
     * <pre>
     *   if (plotPosition != null) {
     *       sub = getContaining(level, plotPosition);
     *       if (sub == null) setTrackingSubLevel(null);
     *       else setPos(sub.logicalPose().transformPosition(plotPosition));   // ← 拉回船
     *   }
     * </pre>
     * 跨维度传送天然安全（{@code level} 变了，新维度里查不到旧船的 plot，会自动清空）；
     * 但<b>同维度</b>传送后 {@code plotPosition} 仍指向旧船，下一 tick 会被重投影回去，
     * 表现为"过门后闪回原地"。
     *
     * <p>普通实体（物品、僵尸）的 {@code plotPosition} 一般是 null（只有
     * {@code sable$plotLerpTo} 会设置它），所以现有同维度用例一直是绿的；
     * 真正会撞上的是**玩家**——移动包会给他设 plotPosition。
     *
     * <p>用反射而不是直接调用：{@code EntityStickExtension} 在 Sable 主 jar 里，
     * 而我们的编译期依赖只有 companion。取不到就当没这回事，绝不抛。
     */
    public static void clearPlotPosition(net.minecraft.world.entity.Entity entity) {
        if (entity == null || !isAvailable()) {
            return;
        }
        java.lang.reflect.Method setter = plotPosSetterResolved ? plotPosSetter : resolvePlotPosSetter();
        if (setter == null) {
            return;
        }
        try {
            if (!setter.getDeclaringClass().isInstance(entity)) {
                return;
            }
            setter.invoke(entity, (Object) null);
        } catch (Throwable ignored) {
            // 调用失败时退化成"不清"，不阻断传送本身。
        }
    }

    /** 一次性解析并缓存 Sable 主 jar 的 plot 清理方法（含失败负缓存），避免每次传送重复 Class.forName/getMethod。 */
    private static synchronized java.lang.reflect.Method resolvePlotPosSetter() {
        if (plotPosSetterResolved) {
            return plotPosSetter;
        }
        plotPosSetterResolved = true;
        try {
            Class<?> extension = Class.forName(
                    "dev.ryanhcode.sable.mixinterface.entity.entities_stick_sublevels.EntityStickExtension",
                    false, SableCompat.class.getClassLoader());
            plotPosSetter = extension.getMethod("sable$setPlotPosition", net.minecraft.world.phys.Vec3.class);
        } catch (Throwable t) {
            plotPosSetter = null;
            LOGGER.debug("Sable EntityStickExtension.sable$setPlotPosition unavailable", t);
        }
        return plotPosSetter;
    }

    /** 只报一次：Sable 装了但 companion 调不通，是最难自查的一类失效。 */
    private static void warnCompanionOnce(Throwable cause) {
        if (companionFailureLogged) {
            return;
        }
        companionFailureLogged = true;
        LOGGER.warn("Sable is loaded but the companion call failed ({}); ship-mounted portals "
                + "will silently fall back to identity pose", cause == null ? "unknown" : cause.toString());
    }

    /** 探测结果的人类可读描述，供日志与调试叠加层显示。保证非空。 */
    public static String describe() {
        if (!isAvailable()) {
            return "absent";
        }
        try {
            return "sable=present companion=" + companionProbe() + " indexed=" + indexedCount()
                    + " lastHits=" + lastScanHits
                    + " full=" + (SERVER.policy().fullScanCount() + CLIENT.policy().fullScanCount())
                    + " ranged=" + (SERVER.policy().rangedScanCount() + CLIENT.policy().rangedScanCount())
                    + " skipped=" + (SERVER.policy().skippedCount() + CLIENT.policy().skippedCount())
                    + " pending=" + (CLIENT.ranges().pendingCount() + SERVER.ranges().pendingCount())
                    + " direct=" + DIRECT_HITS.get()
                    + " fallback=" + FALLBACK_HITS.get();
        } catch (Throwable t) {
            return "sable=present (describe failed: " + t.getClass().getSimpleName() + ")";
        }
    }

    /** The integrated server and client share this class, but release their indexes independently. */
    // Minecraft.disconnect can still pump rendering/prediction while waiting for the
    // integrated server to finish saving. Do not let those frames resurrect a retired level.
    private static volatile WeakReference<Level> retiredClient = new WeakReference<>(null);

    public static void retireClient(Level level) {
        if (level != null && level.isClientSide()) retiredClient = new WeakReference<>(level);
        releaseWorlds(true);
    }

    public static void releaseWorlds(boolean clientSide) {
        Side side = clientSide ? CLIENT : SERVER;
        // 两侧索引分表：释放客户端世界只清客户端表，绝不误删服务端仍在使用的索引与 SERVER_ACCESS。
        if (clientSide) {
            CLIENT_INDEX.clear();
            CLIENT_RENDER_ACCESS.clear();
            lastClientRenderLookupTick = Long.MIN_VALUE;
            CLIENT_MISS_PENDING.set(false);
        } else {
            SERVER_INDEX.clear();
            SERVER_ACCESS.clear();
            SERVER_MISS_PENDING.set(false);
            synchronized (MISS_HINTS) {
                MISS_HINTS.clear();
                hasMissHints = false;
            }
        }
        PINNED.values().removeIf(pin -> {
            Level level = pin.level().get();
            return level == null || level.isClientSide() == clientSide;
        });
        side.policy().reset();
        side.ranges().clear();
        side.velocity().clear();
    }

    private static Side sideOf(Level level) {
        return level.isClientSide() ? CLIENT : SERVER;
    }
}

package com.aeroportal.compat.create;

import com.aeroportal.AeroPortals;
import com.aeroportal.portal.FrameSpace;
import com.aeroportal.portal.PortalApertureCells;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.PortalLinkManager;
import com.aeroportal.portal.PortalTransform;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix3d;
import org.joml.Vector3d;

/**
 * 传送门平面两侧「动能格」的配对索引：{@code BlockPos → (对端 BlockPos, 刚体旋转 R)}。
 *
 * <h2>为什么配对门洞格而不是门前格</h2>
 *
 * <p>门洞方块格按门的建造路径解析：{@code PortalFrameBlock#geometryFor} 的整数边界面取
 * {@code d = -0.5}，黑曜石扫描器的半整数中心面取 {@code d = 0}。同一物理门洞不会因门法向
 * 翻转而换到墙外的相邻格。
 *
 * <p>两个门洞单元按局部 {@code u} 镜像、{@code v} 对齐，并分别使用各自门面的采样深度。
 * 位置上的共面反射线性部分行列式为 -1，角速度作为赝矢量还要再取一次负号。
 *
 * <h2>轴向与符号</h2>
 *
 * <p>角速度 {@code ω = speed · ê_axis}，过门后 {@code ω' = R·ω}（R 是 proper rotation，det = +1，
 * 由 {@code PortalTransform#rotationBetween} 保证）。于是
 * <pre>speed' = ω' · ê'_axis = speed · (R·ê_axis) · ê'_axis</pre>
 * 点积只可能是 {@code ±1}（轴对齐）或 {@code 0}（轴向不匹配）。返回 0 即「不连接」，
 * 正好落到 Create 的 {@code getRotationSpeedModifier == 0} 语义上，不会强行传播。
 *
 * <p><b>语义：跨门等价于刚性联轴器（±1），不是齿轮啮合。</b>两个小齿轮隔着门对贴会按同向旋转，
 * 而不是 Create 原生小齿轮的 -1。想齿轮啮合请在门的一侧自己搭。
 *
 * <h2>索引是按需建立的</h2>
 *
 * <p>建索引时遍历全部 link，每个 link 摊平 {@code 宽 × 高 × 2} 个格子（上限 21×21×2 = 882），
 * 门变化时整体作废重建。查询是纯哈希，传播路径上每次只多一次 {@code get}。
 */
public final class PortalKineticIndex {

    /**
     * 一条配对：对端格子 + 从本侧到对侧的旋转。
     *
     * <p>{@code rotation} 由构造方持有且<b>永不被修改</b>（同一个 link 的所有格子共享一份），
     * 因此这里不做防御性拷贝——拷贝会让每个 link 多出 882 个 {@link Matrix3d} 分配。
     */
    public record Coupling(BlockPos partner, Matrix3d rotation) {

        /**
         * 本侧轴 → 对侧轴的转速倍率：±1 表示可传（符号即正负），0 表示轴向不匹配。
         *
         * <p>这里存的是<b>反射</b>（det = -1）的线性部分，所以角速度按赝矢量变换：
         * {@code ω' = det(M) · M · ω = -M · ω}。少了这个负号，平面内的轴（X/Y）会得到相反的符号。
         */
        public float modifier(Direction.Axis fromAxis, Direction.Axis toAxis) {
            if (fromAxis == null || toAxis == null) {
                return 0.0F;
            }
            Vector3d mapped = rotation.transform(axisVector(fromAxis, new Vector3d())).negate();
            double dot = mapped.dot(axisVector(toAxis, new Vector3d()));
            // 轴对齐时 |dot| 严格为 1；非轴对齐门（未来若支持）会落在中间值，一律拒绝
            if (Math.abs(Math.abs(dot) - 1.0) > 1.0e-6) {
                return 0.0F;
            }
            return (float) Math.signum(dot);
        }
    }

    private static final Map<ResourceKey<Level>, Map<BlockPos, Coupling>> CACHE = new ConcurrentHashMap<>();

    private PortalKineticIndex() {
    }

    /** 作废全部缓存；门列表任何增删之后必须调用。 */
    public static void invalidate() {
        CACHE.clear();
    }

    /**
     * v1 只支持<b>同维度世界门</b>。
     *
     * <p>跨维度做不到不是实现偷懒：{@code TorquePropagator.networks} 是
     * {@code Map<LevelAccessor, Map<Long, KineticNetwork>>}，{@code KineticNetwork} 的
     * {@code calculateStress} 还会用 {@code be.getLevel().getBlockEntity(...)} 剔除失效成员——
     * 两个 Level 的 BE 永远进不了同一个网络。Sable 子层级同理：那边的方块没有世界 BlockPos。
     */
    static boolean supported(PortalLink link) {
        return link.dimA().equals(link.dimB())
                && link.a().space() instanceof FrameSpace.World
                && link.b().space() instanceof FrameSpace.World;
    }

    /** 查询某格子的配对；没有配对返回 {@code null}（热路径，不分配 Optional）。 */
    @Nullable
    public static Coupling lookup(Level level, BlockPos pos) {
        if (level == null || pos == null) {
            return null;
        }
        return mapFor(level.dimension()).get(pos);
    }

    /** 当前所有可配对格子的维度集合（按 link 现算，不依赖缓存）。 */
    public static Set<ResourceKey<Level>> dimensionsInUse() {
        PortalLinkManager manager = AeroPortals.links();
        if (manager == null) {
            return Set.of();
        }
        Set<ResourceKey<Level>> out = new HashSet<>();
        for (PortalLink link : manager.all()) {
            if (supported(link)) {
                out.add(link.dimA());
            }
        }
        return out;
    }

    /** 已经建过索引的维度 → 当时的格子集合（用于「拆门后还要把旧格子刷一遍」）。 */
    public static Map<ResourceKey<Level>, Set<BlockPos>> snapshotCached() {
        Map<ResourceKey<Level>, Set<BlockPos>> out = new HashMap<>();
        CACHE.forEach((dimension, map) -> out.put(dimension, Set.copyOf(map.keySet())));
        return out;
    }

    /** 某维度的全部可配对格子（会触发建索引）。 */
    public static Set<BlockPos> positions(ResourceKey<Level> dimension) {
        return mapFor(dimension).keySet();
    }

    private static Map<BlockPos, Coupling> mapFor(ResourceKey<Level> dimension) {
        // 热路径优先普通 get（ConcurrentHashMap.get 无锁），只有该维度尚未建表时才走 computeIfAbsent。
        Map<BlockPos, Coupling> existing = CACHE.get(dimension);
        if (existing != null) {
            return existing;
        }
        return CACHE.computeIfAbsent(dimension, PortalKineticIndex::build);
    }

    private static Map<BlockPos, Coupling> build(ResourceKey<Level> dimension) {
        PortalLinkManager manager = AeroPortals.links();
        if (manager == null) {
            return Map.of();
        }
        Map<BlockPos, Coupling> out = new HashMap<>();
        for (PortalLink link : manager.all()) {
            if (!supported(link) || !link.dimA().equals(dimension)) {
                continue;
            }
            PortalGeometry a = link.a().resolveOrEmpty(manager.frameProvider()).orElse(null);
            PortalGeometry b = link.b().resolveOrEmpty(manager.frameProvider()).orElse(null);
            if (a == null || b == null) {
                // SubLevel 姿态暂缺时不要用 plot 坐标建索引，等下一次刷新重建。
                continue;
            }
            // 两个方向都要：单条 link（非成对创建）只有正向记录，反向必须自己补
            indexOne(out, a, b);
            indexOne(out, b, a);
        }
        return out.isEmpty() ? Map.of() : out;
    }

    /**
     * 把 {@code src} 的门洞格映射到 {@code dst} 的对应门洞格。
     *
     * <p>局部单元按 {@code (u, v) → (width - 1 - u, v)} 配对。源侧与目标侧的块格采样深度
     * 分别由 {@link PortalApertureCells} 决定，因此整数边界面与半整数中心面可以互配。
     * 包级可见是为了让 {@code PortalKineticIndexTest} 能脱离存档直接验几何。
     */
    static void indexOne(Map<BlockPos, Coupling> out, PortalGeometry src, PortalGeometry dst) {
        // M = D · diag(-1, 1, 1) · Sᵀ：把 src 的局部基换到 dst 的局部基，中间夹一个 u 轴镜像
        Matrix3d s = basis(src);
        Matrix3d d = basis(dst);
        Matrix3d reflection = d.mul(new Matrix3d().scaling(-1.0, 1.0, 1.0)).mul(s.transpose());

        int width = (int) Math.round(src.width());
        int height = (int) Math.round(src.height());
        for (int u = 0; u < width; u++) {
            for (int v = 0; v < height; v++) {
                BlockPos from = PortalApertureCells.blockAt(src, u, v);
                BlockPos to = PortalApertureCells.blockAt(dst, width - 1 - u, v);
                if (from.equals(to)) {
                    continue;
                }
                out.putIfAbsent(from, new Coupling(to, reflection));
            }
        }
    }

    /** 列向量基 {@code [W H N]}。 */
    private static Matrix3d basis(PortalGeometry geometry) {
        return new Matrix3d()
                .setColumn(0, new Vector3d(geometry.axisW()))
                .setColumn(1, new Vector3d(geometry.axisH()))
                .setColumn(2, geometry.normal());
    }

    static Vector3d axisVector(Direction.Axis axis, Vector3d dest) {
        return switch (axis) {
            case X -> dest.set(1.0, 0.0, 0.0);
            case Y -> dest.set(0.0, 1.0, 0.0);
            case Z -> dest.set(0.0, 0.0, 1.0);
        };
    }
}

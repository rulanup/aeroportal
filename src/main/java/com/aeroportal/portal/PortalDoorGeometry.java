package com.aeroportal.portal;

import com.aeroportal.compat.SableCompat;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import org.joml.Vector3d;

import java.util.Optional;
import java.util.UUID;

/**
 * 一扇<b>已经完成</b>的门框：两个角点、所在维度，以及由它们推导出来的门面几何。
 *
 * <p>为什么从 {@code PortalFrameBlock} 的私有嵌套结构提成独立类型：连接器的选点状态现在存在
 * <b>物品自己的数据组件</b>里，而组件要能被序列化、要跨存档存活，承载它的类型就不能是方块类的私有结构；
 * 而且方块类反过来需要依赖物品类（要读写 stack），私有嵌套会让两边绑成环。
 *
 * <p>几何在「第二个角点被点下的那一刻」就算好并冻结，不是等建门时才算。原因有两条：
 * 法向符号取决于玩家当时站在哪一侧（不是纯坐标函数），那一刻才拿得到准确朝向；
 * 而且配对时玩家已经跑到另一个维度，那个维度里的玩家坐标不可得了。
 *
 * <p>{@code width}/{@code height} 是<b>内腔</b>尺寸（门框方块之间的空腔），不是门框外沿尺寸，
 * 推导过程见 {@code PortalFrameBlock#deriveDoor}。
 *
 * <p>法向不单独存：按本仓库约定它就是 {@code axisW × axisH}（见 {@link PortalGeometry}）。
 * 再存一份副本只会给「轴与法向互相矛盾」留下一种数据状态，而它没有任何读者。
 */
public record PortalDoorGeometry(ResourceKey<Level> dimension, BlockPos a, BlockPos b,
                                 Vector3d origin, Vector3d axisW, Vector3d axisH,
                                 double width, double height) {

    // NBT 键名保持短：这段数据会跟着物品进存档，也进网络包，每个连接器都各存一份
    private static final String DIMENSION = "dim";
    private static final String POS_A = "pa";
    private static final String POS_B = "pb";
    private static final String ORIGIN = "o";
    private static final String AXIS_W = "w";
    private static final String AXIS_H = "h";
    private static final String WIDTH = "width";
    private static final String HEIGHT = "height";

    public PortalDoorGeometry {
        // 防御性拷贝：Vector3d 是可变对象，记录组件被外部改掉会让几何与角点悄悄脱钩
        origin = new Vector3d(origin);
        axisW = new Vector3d(axisW);
        axisH = new Vector3d(axisH);
    }

    /**
     * 由自由点路径（{@link DoorPlane}，不依赖门框方块）算出的门面构造一扇门。
     *
     * <p>为什么把换算放在这里而不是调用方：{@code a}/{@code b} 的唯一用途是"日志里说清楚是哪两个角"，
     * 让这个与几何无关的填值处跟记录定义待在一起，调用方就只负责几何。
     * 门面本身完全由 {@code plane} 决定，和这两个 BlockPos 没有任何关系。
     */
    public static PortalDoorGeometry fromPlane(ResourceKey<Level> dimension, DoorPlane plane) {
        Vector3d cornerMax = plane.cornerMax();
        return new PortalDoorGeometry(dimension,
                BlockPos.containing(plane.origin().x, plane.origin().y, plane.origin().z),
                BlockPos.containing(cornerMax.x, cornerMax.y, cornerMax.z),
                plane.origin(), plane.axisW(), plane.axisH(), plane.width(), plane.height());
    }

    /**
     * 把这扇门框翻译成端点。
     *
     * <p>关键分支：门框可能建在<b>船（Sable 子层级）</b>上。Sable 把子层级的方块放在 plot 网格的
     * 极远坐标里，玩家点出来的 {@code origin} 其实是 plot 坐标。若照世界门记录，
     * 存下来的就是一个「几百万格之外的世界门」——传送和渲染都会当场崩。
     * 所以先问 Sable 这个位置属于哪个子层级；属于的话要换算成<b>局部坐标</b>再存。
     */
    public PortalEndpoint endpoint(ServerLevel level) {
        Optional<UUID> subLevel = SableCompat.subLevelAt(level, origin);
        if (subLevel.isPresent()) {
            Optional<Vector3d> local = SableCompat.toSubLevelLocal(subLevel.get(), origin);
            if (local.isPresent()) {
                return PortalEndpoint.onSubLevel(subLevel.get(), local.get(), axisW, axisH, width, height);
            }
        }
        // 拿不到姿态就退回世界坐标：宁可按世界门建（位置是 plot 坐标，至少不会崩），
        // 也不要在建门这一步失败——玩家的两个角点已经选完了。
        return PortalEndpoint.world(origin, axisW, axisH, width, height);
    }

    public CompoundTag toTag() {
        CompoundTag tag = new CompoundTag();
        tag.putString(DIMENSION, dimension.location().toString());
        putPos(tag, POS_A, a);
        putPos(tag, POS_B, b);
        putVector(tag, ORIGIN, origin);
        putVector(tag, AXIS_W, axisW);
        putVector(tag, AXIS_H, axisH);
        tag.putDouble(WIDTH, width);
        tag.putDouble(HEIGHT, height);
        return tag;
    }

    /**
     * 从 NBT 还原。
     *
     * <p>维度 id 解析失败时抛 {@link IllegalArgumentException} 而不是猜一个默认维度：
     * 一扇门记到错误的维度上会变成「看得见但永远进不去」的垃圾数据，比直接丢掉更糟。
     * 调用方（{@code PortalConnectorState#fromTag}）负责把这条异常降级成「这扇门不存在」。
     */
    public static PortalDoorGeometry fromTag(CompoundTag tag) {
        ResourceLocation dimensionId = ResourceLocation.tryParse(tag.getString(DIMENSION));
        if (dimensionId == null) {
            throw new IllegalArgumentException("portal frame has an unparsable dimension: "
                    + tag.getString(DIMENSION));
        }
        return new PortalDoorGeometry(
                ResourceKey.create(Registries.DIMENSION, dimensionId),
                pos(tag, POS_A),
                pos(tag, POS_B),
                vector(tag, ORIGIN),
                vector(tag, AXIS_W),
                vector(tag, AXIS_H),
                tag.getDouble(WIDTH),
                tag.getDouble(HEIGHT));
    }

    private static void putPos(CompoundTag tag, String key, BlockPos pos) {
        tag.putIntArray(key, new int[]{pos.getX(), pos.getY(), pos.getZ()});
    }

    private static BlockPos pos(CompoundTag tag, String key) {
        int[] xyz = tag.getIntArray(key);
        // 长度不对就当作原点：调用方只拿它打日志（"哪两个角点"），不参与几何计算
        return xyz.length == 3 ? new BlockPos(xyz[0], xyz[1], xyz[2]) : BlockPos.ZERO;
    }

    private static void putVector(CompoundTag tag, String key, Vector3d value) {
        // 一个大写前缀 + x/y/z 三个 double：比自造数组少一层解析，也便于肉眼读存档
        tag.putDouble(key + "x", value.x);
        tag.putDouble(key + "y", value.y);
        tag.putDouble(key + "z", value.z);
    }

    private static Vector3d vector(CompoundTag tag, String key) {
        return new Vector3d(tag.getDouble(key + "x"), tag.getDouble(key + "y"), tag.getDouble(key + "z"));
    }
}

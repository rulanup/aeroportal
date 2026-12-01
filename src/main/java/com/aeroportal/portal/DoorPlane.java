package com.aeroportal.portal;

import net.minecraft.nbt.CompoundTag;
import org.joml.Vector3d;

/**
 * 一扇「自由点」门（不依赖门框方块）的门面：一个角、两条正交单位轴、宽高。
 *
 * <p>与 {@link PortalDoorGeometry} 的区别只在<b>来源</b>：那个记录两个对角 {@code BlockPos}
 * （门框方块路径，几何是「内腔」），这个只记录连续坐标（自由点路径，几何就是玩家点出来的矩形）。
 * 两者的下游完全一样——都翻译成 {@link PortalEndpoint}，所以这里必须满足与
 * {@link PortalGeometry} 相同的正交归一不变量。
 *
 * <p>法向不单独存，按本仓库约定它就是 {@code axisW × axisH}（见 {@link PortalGeometry#normal()}）。
 * 再存一份副本只会多出「轴与法向互相矛盾」这种没有读者的数据状态。
 *
 * <p>为什么把 NBT 读写也放在这里：这个类型会跟着物品数据组件进存档与网络包（见
 * {@code PortalConnectorState.PendingSide}），它是唯一真正落盘的格式，让读写和字段待在同一处，
 * 就只有一个地方会写错。
 */
public record DoorPlane(Vector3d origin, Vector3d axisW, Vector3d axisH, double width, double height) {

    private static final double EPS = 1e-6;

    // 键名保持短：这段数据会跟着物品进存档、也进网络包
    private static final String ORIGIN = "o";
    private static final String AXIS_W = "w";
    private static final String AXIS_H = "h";
    private static final String WIDTH = "width";
    private static final String HEIGHT = "height";

    public DoorPlane {
        // 校验放在构造器里而不是只放在工厂里：无论哪条路径造出来的门面，
        // 都必须满足 PortalGeometry 的同一组不变量。只把校验写在工厂里，一旦将来加了一条
        // 新的构造路径，NaN / 非单位轴会一路漂到渲染端的斜裁剪面，错误现场离原因几十层调用。
        //
        // 全部写成「肯定式」（!(x <= EPS)）而不是 x > EPS：NaN 参与任何比较都是 false，
        // 用 ">" 时 NaN 会让校验整体放行 —— 本仓库实测过 NaN 尺寸能一路通过校验。
        if (!(Math.abs(axisW.length() - 1.0) <= EPS)) {
            throw new IllegalArgumentException("axisW must be normalized, got length " + axisW.length());
        }
        if (!(Math.abs(axisH.length() - 1.0) <= EPS)) {
            throw new IllegalArgumentException("axisH must be normalized, got length " + axisH.length());
        }
        if (!(Math.abs(axisW.dot(axisH)) <= EPS)) {
            throw new IllegalArgumentException("axisW and axisH must be orthogonal, got dot " + axisW.dot(axisH));
        }
        if (!(width > 0) || !(height > 0)) {
            throw new IllegalArgumentException("width/height must be positive, got " + width + "x" + height);
        }
        // 防御性拷贝：Vector3d 是可变对象，调用方改掉传入的向量不该改变这扇门
        origin = new Vector3d(origin);
        axisW = new Vector3d(axisW);
        axisH = new Vector3d(axisH);
    }

    /** 单位法向（{@code axisW × axisH}），指向"进入侧"。每次返回新对象。 */
    public Vector3d normal() {
        return new Vector3d(axisW).cross(axisH).normalize();
    }

    /** 矩形对角（{@code origin + width*axisW + height*axisH}），只用于日志/换算方块坐标。 */
    public Vector3d cornerMax() {
        return new Vector3d(origin).fma(width, axisW).fma(height, axisH);
    }

    public CompoundTag toTag() {
        CompoundTag tag = new CompoundTag();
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
     * <p>坏数据（缺字段、非单位轴）会由构造器抛 {@link IllegalArgumentException}，
     * 由调用方降级成"这个半成品选点不存在"——这比留一个坏几何更安全，
     * 因为坏几何最后会变成一扇进不去的门。
     */
    public static DoorPlane fromTag(CompoundTag tag) {
        return new DoorPlane(
                vector(tag, ORIGIN),
                vector(tag, AXIS_W),
                vector(tag, AXIS_H),
                tag.getDouble(WIDTH),
                tag.getDouble(HEIGHT));
    }

    private static void putVector(CompoundTag tag, String key, Vector3d value) {
        // 一个大写字母前缀 + x/y/z 三个 double：比自造数组少一层解析，也便于肉眼读存档
        tag.putDouble(key + "x", value.x);
        tag.putDouble(key + "y", value.y);
        tag.putDouble(key + "z", value.z);
    }

    private static Vector3d vector(CompoundTag tag, String key) {
        return new Vector3d(tag.getDouble(key + "x"), tag.getDouble(key + "y"), tag.getDouble(key + "z"));
    }
}

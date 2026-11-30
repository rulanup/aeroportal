package com.aeroportal.client;

import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalTransform;
import org.joml.Vector3d;

/**
 * 跨维度地形的坐标映射（纯数学，可单测）。
 *
 * <p>语义：玩家在 A 侧透过门看 B 侧。把 B 侧的一点 P 画到 A 侧的什么位置，
 * 才能让玩家从相机 C 看去与「虚拟相机 V 在 B 侧看 P」等价？
 *
 * <p>答案是 <b>A→B 变换的逆</b>：{@code mapPosition(portalB, portalA, P)}。
 * 具体推导：虚拟相机 V = T_B ∘ R ∘ T_A⁻¹ (C)，所以 B 侧一点在 A 侧的等价位置
 * 就是 T_A ∘ R⁻¹ ∘ T_B⁻¹ (P)，正是 {@code PortalTransform} 的反向调用。
 */
public final class RemoteTerrainMath {

    private RemoteTerrainMath() {
    }

    /** B 侧坐标 → A 侧坐标；任一侧几何缺失或退化时返回 null。 */
    public static Vector3d toSourceFrame(PortalGeometry portalA, PortalGeometry portalB,
                                         double x, double y, double z) {
        if (portalA == null || portalB == null) {
            return null;
        }
        try {
            return PortalTransform.mapPosition(portalB, portalA, new Vector3d(x, y, z));
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * 一列地形在 A 侧对应的几何：4 个顶面角点 + 1 个裙边底点。
     *
     * <p>之所以要裙边：高度场是水平面，玩家眼高与它几乎同高时，投影出来只有一条线，
     * 看上去"什么都没有"。裙边给出竖直方向的延伸，让高度差在门框里真正可见。
     *
     * @return 长度为 5 的数组（顺序：<0> 左上、<1> 右上、<2> 右下、<3> 左下、<4> 裙边底点），
     *         任一点映射失败则返回 null
     */
    public static Vector3d[] columnGeometry(PortalGeometry portalA, PortalGeometry portalB,
                                            int baseX, int baseY, int baseZ, int i, int j,
                                            int height, double skirtDepth, double cellSize) {
        double bx = baseX + i * cellSize;
        double by = baseY + height + 1.0;
        double bz = baseZ + j * cellSize;
        Vector3d[] out = new Vector3d[5];
        out[0] = toSourceFrame(portalA, portalB, bx, by, bz);
        out[1] = toSourceFrame(portalA, portalB, bx + cellSize, by, bz);
        out[2] = toSourceFrame(portalA, portalB, bx + cellSize, by, bz + cellSize);
        out[3] = toSourceFrame(portalA, portalB, bx, by, bz + cellSize);
        out[4] = toSourceFrame(portalA, portalB, bx, by - skirtDepth, bz);
        for (Vector3d v : out) {
            if (v == null) {
                return null;
            }
        }
        return out;
    }

    /** 往返一致性：B→A→B 应回到原点。 */
    public static boolean isReversible(PortalGeometry portalA, PortalGeometry portalB,
                                       double x, double y, double z) {
        Vector3d a = toSourceFrame(portalA, portalB, x, y, z);
        if (a == null) {
            return false;
        }
        Vector3d back = PortalTransform.mapPosition(portalA, portalB, a);
        return back.distance(new Vector3d(x, y, z)) < 1e-6;
    }
}
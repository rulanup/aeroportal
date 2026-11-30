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

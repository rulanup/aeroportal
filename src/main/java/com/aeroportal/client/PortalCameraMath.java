package com.aeroportal.client;

import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalTransform;
import com.aeroportal.portal.Pose;
import org.joml.Quaterniond;
import org.joml.Vector3d;

/** 由真实相机推导"透过门看到"的虚拟相机。纯数学，可在无显示环境下单测。 */
public final class PortalCameraMath {

    private PortalCameraMath() {
    }

    /**
     * 相机在门的进入侧时返回虚拟相机；在背面（或正落在门平面上）时返回 {@code null}。
     *
     * <p>返回 {@code null} 的语义是"这一帧不渲染这扇门的透视"，而不是"透视失败"。
     */
    public static Pose virtualCamera(PortalGeometry src, PortalGeometry dst, Pose camera) {
        if (src.signedDistance(camera.position()) <= 0.0) {
            return null;
        }
        Vector3d position = PortalTransform.mapPosition(src, dst, camera.position());
        Quaterniond rotation = PortalTransform.rotationBetween(src, dst)
                .mul(new Quaterniond(camera.rotation()), new Quaterniond());
        return new Pose(position, rotation);
    }
}

package com.aeroportal.portal;

import org.joml.Vector3d;

/**
 * 刚体在某点的速度场：{@code linear + angular × (point - center)}。
 *
 * <p>放在 {@code portal} 包而不是 {@code teleport} 包，是为了让
 * {@link PortalTransform#mapVelocity} 不必反向依赖 {@code teleport}。
 */
public record FrameVelocity(Vector3d linear, Vector3d angular, Vector3d center) {

    public static final FrameVelocity ZERO = new FrameVelocity(new Vector3d(), new Vector3d(), new Vector3d());

    public FrameVelocity {
        linear = new Vector3d(linear);
        angular = new Vector3d(angular);
        center = new Vector3d(center);
    }

    /** 刚体上某点的世界速度。 */
    public Vector3d at(Vector3d worldPoint) {
        return new Vector3d(angular).cross(new Vector3d(worldPoint).sub(center)).add(linear);
    }
}

package com.aeroportal.portal;

import java.util.Optional;
import org.joml.Vector3d;

/** 用线段与门面求交来判定跨越，避免只看两端符号而漏掉高速实体。 */
public final class PortalCrossingDetector {

    private PortalCrossingDetector() {
    }

    public record Crossing(Vector3d point, Vector3d local) {
    }

    public static Optional<Crossing> detect(PortalGeometry portal, Vector3d previous, Vector3d current) {
        double d0 = portal.signedDistance(previous);
        double d1 = portal.signedDistance(current);

        // 同侧、或任一端正好落在平面上（d == 0）都不算跨越：
        // 平面上那一点留给下一 tick 用非零的 d 判定，避免贴面时反复触发。
        if (d0 * d1 >= 0.0) {
            return Optional.empty();
        }

        double t = d0 / (d0 - d1);
        if (t < 0.0 || t > 1.0) {
            return Optional.empty();
        }

        Vector3d hit = new Vector3d(previous).lerp(current, t);
        Vector3d local = portal.toLocal(hit);
        if (!portal.containsLocal(local.x, local.y)) {
            return Optional.empty();
        }
        return Optional.of(new Crossing(hit, local));
    }
}

package com.aeroportal.client;

import com.aeroportal.portal.PortalGeometry;
import java.util.Optional;
import org.joml.Matrix4f;
import org.joml.Vector3d;
import org.joml.Vector4f;

/** 把门的四个角投影到屏幕，得到 scissor 矩形。 */
public final class PortalScreenBounds {

    public record Bounds(int x, int y, int width, int height) {
    }

    private PortalScreenBounds() {
    }

    /**
     * 任一角落在相机后方（w <= 0）时返回 {@code empty}：此时透视结果不可靠，
     * 宁可不画，也不要画出全屏闪烁。
     */
    public static Optional<Bounds> compute(Matrix4f viewProjection, PortalGeometry portal,
                                           int screenWidth, int screenHeight) {
        double minX = Double.MAX_VALUE, minY = Double.MAX_VALUE;
        double maxX = -Double.MAX_VALUE, maxY = -Double.MAX_VALUE;

        for (int i = 0; i < 4; i++) {
            double u = (i & 1) == 0 ? 0.0 : portal.width();
            double v = (i & 2) == 0 ? 0.0 : portal.height();
            Vector3d corner = new Vector3d(portal.origin())
                    .fma(u, portal.axisW())
                    .fma(v, portal.axisH());

            Vector4f clip = viewProjection.transform(new Vector4f(
                    (float) corner.x, (float) corner.y, (float) corner.z, 1.0f));
            if (clip.w <= 1e-6f) {
                return Optional.empty();
            }
            double ndcX = clip.x / clip.w;
            double ndcY = clip.y / clip.w;
            minX = Math.min(minX, ndcX);
            maxX = Math.max(maxX, ndcX);
            minY = Math.min(minY, ndcY);
            maxY = Math.max(maxY, ndcY);
        }

        int x0 = (int) Math.floor((minX * 0.5 + 0.5) * screenWidth);
        int y0 = (int) Math.floor((minY * 0.5 + 0.5) * screenHeight);
        int x1 = (int) Math.ceil((maxX * 0.5 + 0.5) * screenWidth);
        int y1 = (int) Math.ceil((maxY * 0.5 + 0.5) * screenHeight);

        x0 = Math.max(0, Math.min(screenWidth, x0));
        y0 = Math.max(0, Math.min(screenHeight, y0));
        x1 = Math.max(0, Math.min(screenWidth, x1));
        y1 = Math.max(0, Math.min(screenHeight, y1));

        if (x1 <= x0 || y1 <= y0) {
            return Optional.empty();
        }
        return Optional.of(new Bounds(x0, y0, x1 - x0, y1 - y0));
    }
}

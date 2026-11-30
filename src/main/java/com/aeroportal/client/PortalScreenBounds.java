package com.aeroportal.client;

import com.aeroportal.portal.PortalGeometry;
import java.util.Optional;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3d;
import org.joml.Vector4f;

/**
 * 把门的四个角投影到屏幕，得到 scissor 矩形。
 *
 * <p><b>不要用渲染事件里的 model-view 矩阵</b>：那个矩阵在 stage 事件里的语义不保证是
 * "世界 → 视图"，实测用它算出来的 w 全是负的（包围盒恒为空）。这里用相机位置与朝向
 * 自己构造视图变换，语义确定、可单测。
 */
public final class PortalScreenBounds {

    public record Bounds(int x, int y, int width, int height) {
    }

    private PortalScreenBounds() {
    }

    /** 用世界坐标系下的相机姿态计算包围盒。 */
    public static Optional<Bounds> compute(Matrix4f projection, Vector3d cameraPos, Quaternionf cameraRotation,
                                           PortalGeometry portal, int screenWidth, int screenHeight) {
        Matrix4f view = new Matrix4f().rotation(new Quaternionf(cameraRotation).conjugate());
        Matrix4f viewProjection = new Matrix4f(projection).mul(view);

        double minX = Double.MAX_VALUE, minY = Double.MAX_VALUE;
        double maxX = -Double.MAX_VALUE, maxY = -Double.MAX_VALUE;

        for (int i = 0; i < 4; i++) {
            double u = (i & 1) == 0 ? 0.0 : portal.width();
            double v = (i & 2) == 0 ? 0.0 : portal.height();
            Vector3d corner = new Vector3d(portal.origin())
                    .fma(u, portal.axisW())
                    .fma(v, portal.axisH())
                    .sub(cameraPos);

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

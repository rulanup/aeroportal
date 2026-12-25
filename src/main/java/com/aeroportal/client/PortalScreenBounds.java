package com.aeroportal.client;

import com.aeroportal.portal.PortalGeometry;
import java.util.ArrayList;
import java.util.List;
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
 *
 * <p><b>斜门</b>（任意平面）下两个角可能落到近平面之后（w ≤ 0）：直接除会得到反向甚至无穷大的 NDC，
 * 整个包围盒就废了。旧实现遇到这种角直接放弃（返回空 → 调用方退回屏幕中央的兜底矩形，
 * 门里画面就画在错误的位置）。现在按多边形把矩形裁到 {@code w >= ε} 的一侧再取包围盒，
 * 剩下的部分仍然能给出正确的屏幕范围。
 */
public final class PortalScreenBounds {

    public record Bounds(int x, int y, int width, int height) {
    }

    /**
     * 计算两个屏幕包围盒的交集（用于把嵌套递归的子门、虚空兜底裁剪到外层门洞窗口内部）。
     * 任一侧为 {@code null} 时返回另一侧；完全不相交时返回宽或高为 0 的空矩形。
     */
    public static Bounds intersect(Bounds a, Bounds b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        int x0 = Math.max(a.x(), b.x());
        int y0 = Math.max(a.y(), b.y());
        int x1 = Math.min(a.x() + a.width(), b.x() + b.width());
        int y1 = Math.min(a.y() + a.height(), b.y() + b.height());
        return new Bounds(x0, y0, Math.max(0, x1 - x0), Math.max(0, y1 - y0));
    }

    /**
     * 把矩形向内侧收缩 {@code pixels} 像素（保持不小于 1×1）。
     *
     * <h2>为什么嵌套子门要内缩</h2>
     * <p>包围盒用 {@code floor/ceil} 取整，天生<b>多覆盖</b>最多 1 个像素（这是正确的保守方向：
     * 少覆盖会切掉门洞边缘）。但把同一个矩形再当<b>裁剪窗口</b>去裁内层门洞时，多覆盖的那 1 像素
     * 就把内层内容画到了外层门洞之外——正是门框边缘那条"细线/亮边"。所以：
     * 采样门面四边形用它自己精确的投影矩形（不内缩），而<b>给内层当 scissor</b> 时内缩 1 像素。
     *
     * @param pixels 收缩量；{@code <= 0} 时原样返回
     */
    public static Bounds inset(Bounds bounds, int pixels) {
        if (bounds == null || pixels <= 0) {
            return bounds;
        }
        int x = bounds.x() + pixels;
        int y = bounds.y() + pixels;
        int width = bounds.width() - pixels * 2;
        int height = bounds.height() - pixels * 2;
        if (width < 1) {
            width = 1;
            x = bounds.x() + Math.max(0, (bounds.width() - 1) / 2);
        }
        if (height < 1) {
            height = 1;
            y = bounds.y() + Math.max(0, (bounds.height() - 1) / 2);
        }
        return new Bounds(x, y, width, height);
    }

    /** 近平面阈值：w 比它还小的点在相机后面（或正落在相机平面上），不能直接做齐次除法。 */
    private static final float NEAR_W_EPSILON = 1e-6f;

    private PortalScreenBounds() {
    }

    /** 用世界坐标系下的相机姿态计算包围盒。 */
    public static Optional<Bounds> compute(Matrix4f projection, Vector3d cameraPos, Quaternionf cameraRotation,
                                           PortalGeometry portal, int screenWidth, int screenHeight) {
        return Optional.ofNullable(computeOrNull(projection, cameraPos, cameraRotation, portal, screenWidth, screenHeight));
    }

    /** 与 {@link #compute} 完全相同的结果，但不分配多边形数组、List 或 Vector4f 顶点对象。 */
    public static Bounds computeOrNull(Matrix4f projection, Vector3d cameraPos, Quaternionf cameraRotation,
                                       PortalGeometry portal, int screenWidth, int screenHeight) {
        Matrix4f view = new Matrix4f().rotation(new Quaternionf(cameraRotation).conjugate());
        Matrix4f viewProjection = new Matrix4f(projection).mul(view);

        Vector4f tmp = new Vector4f();
        Vector3d cornerTmp = new Vector3d();
        double u0 = 0.0, v0 = 0.0;
        cornerTmp.set(portal.origin()).fma(u0, portal.axisW()).fma(v0, portal.axisH()).sub(cameraPos);
        viewProjection.transform((float) cornerTmp.x, (float) cornerTmp.y, (float) cornerTmp.z, 1.0f, tmp);
        float c0x = tmp.x, c0y = tmp.y, c0z = tmp.z, c0w = tmp.w;
        double u1 = portal.width(), v1 = 0.0;
        cornerTmp.set(portal.origin()).fma(u1, portal.axisW()).fma(v1, portal.axisH()).sub(cameraPos);
        viewProjection.transform((float) cornerTmp.x, (float) cornerTmp.y, (float) cornerTmp.z, 1.0f, tmp);
        float c1x = tmp.x, c1y = tmp.y, c1z = tmp.z, c1w = tmp.w;
        double u2 = portal.width(), v2 = portal.height();
        cornerTmp.set(portal.origin()).fma(u2, portal.axisW()).fma(v2, portal.axisH()).sub(cameraPos);
        viewProjection.transform((float) cornerTmp.x, (float) cornerTmp.y, (float) cornerTmp.z, 1.0f, tmp);
        float c2x = tmp.x, c2y = tmp.y, c2z = tmp.z, c2w = tmp.w;
        double u3 = 0.0, v3 = portal.height();
        cornerTmp.set(portal.origin()).fma(u3, portal.axisW()).fma(v3, portal.axisH()).sub(cameraPos);
        viewProjection.transform((float) cornerTmp.x, (float) cornerTmp.y, (float) cornerTmp.z, 1.0f, tmp);
        float c3x = tmp.x, c3y = tmp.y, c3z = tmp.z, c3w = tmp.w;

        double minX = Double.MAX_VALUE, minY = Double.MAX_VALUE;
        double maxX = -Double.MAX_VALUE, maxY = -Double.MAX_VALUE;
        boolean emitted = false;

        // Edge 0 -> 1
        {
            float cx = c0x, cy = c0y, cz = c0z, cw = c0w;
            float nx = c1x, ny = c1y, nz = c1z, nw = c1w;
            boolean ci = cw >= NEAR_W_EPSILON, nIn = nw >= NEAR_W_EPSILON;
            if (ci) {
                double ndcX = cx / cw, ndcY = cy / cw;
                if (ndcX < minX) minX = ndcX; if (ndcX > maxX) maxX = ndcX;
                if (ndcY < minY) minY = ndcY; if (ndcY > maxY) maxY = ndcY;
                emitted = true;
            }
            if (ci != nIn) {
                float t = (NEAR_W_EPSILON - cw) / (nw - cw);
                // 与 Vector4f.lerp 一致的 fma(other - self, t, self) 运算顺序
                float lx = org.joml.Math.fma(nx - cx, t, cx), ly = org.joml.Math.fma(ny - cy, t, cy), lw = org.joml.Math.fma(nw - cw, t, cw);
                double ndcX = lx / lw, ndcY = ly / lw;
                if (ndcX < minX) minX = ndcX; if (ndcX > maxX) maxX = ndcX;
                if (ndcY < minY) minY = ndcY; if (ndcY > maxY) maxY = ndcY;
                emitted = true;
            }
        }
        // Edge 1 -> 2
        {
            float cx = c1x, cy = c1y, cz = c1z, cw = c1w;
            float nx = c2x, ny = c2y, nz = c2z, nw = c2w;
            boolean ci = cw >= NEAR_W_EPSILON, nIn = nw >= NEAR_W_EPSILON;
            if (ci) {
                double ndcX = cx / cw, ndcY = cy / cw;
                if (ndcX < minX) minX = ndcX; if (ndcX > maxX) maxX = ndcX;
                if (ndcY < minY) minY = ndcY; if (ndcY > maxY) maxY = ndcY;
                emitted = true;
            }
            if (ci != nIn) {
                float t = (NEAR_W_EPSILON - cw) / (nw - cw);
                // 与 Vector4f.lerp 一致的 fma(other - self, t, self) 运算顺序
                float lx = org.joml.Math.fma(nx - cx, t, cx), ly = org.joml.Math.fma(ny - cy, t, cy), lw = org.joml.Math.fma(nw - cw, t, cw);
                double ndcX = lx / lw, ndcY = ly / lw;
                if (ndcX < minX) minX = ndcX; if (ndcX > maxX) maxX = ndcX;
                if (ndcY < minY) minY = ndcY; if (ndcY > maxY) maxY = ndcY;
                emitted = true;
            }
        }
        // Edge 2 -> 3
        {
            float cx = c2x, cy = c2y, cz = c2z, cw = c2w;
            float nx = c3x, ny = c3y, nz = c3z, nw = c3w;
            boolean ci = cw >= NEAR_W_EPSILON, nIn = nw >= NEAR_W_EPSILON;
            if (ci) {
                double ndcX = cx / cw, ndcY = cy / cw;
                if (ndcX < minX) minX = ndcX; if (ndcX > maxX) maxX = ndcX;
                if (ndcY < minY) minY = ndcY; if (ndcY > maxY) maxY = ndcY;
                emitted = true;
            }
            if (ci != nIn) {
                float t = (NEAR_W_EPSILON - cw) / (nw - cw);
                // 与 Vector4f.lerp 一致的 fma(other - self, t, self) 运算顺序
                float lx = org.joml.Math.fma(nx - cx, t, cx), ly = org.joml.Math.fma(ny - cy, t, cy), lw = org.joml.Math.fma(nw - cw, t, cw);
                double ndcX = lx / lw, ndcY = ly / lw;
                if (ndcX < minX) minX = ndcX; if (ndcX > maxX) maxX = ndcX;
                if (ndcY < minY) minY = ndcY; if (ndcY > maxY) maxY = ndcY;
                emitted = true;
            }
        }
        // Edge 3 -> 0
        {
            float cx = c3x, cy = c3y, cz = c3z, cw = c3w;
            float nx = c0x, ny = c0y, nz = c0z, nw = c0w;
            boolean ci = cw >= NEAR_W_EPSILON, nIn = nw >= NEAR_W_EPSILON;
            if (ci) {
                double ndcX = cx / cw, ndcY = cy / cw;
                if (ndcX < minX) minX = ndcX; if (ndcX > maxX) maxX = ndcX;
                if (ndcY < minY) minY = ndcY; if (ndcY > maxY) maxY = ndcY;
                emitted = true;
            }
            if (ci != nIn) {
                float t = (NEAR_W_EPSILON - cw) / (nw - cw);
                // 与 Vector4f.lerp 一致的 fma(other - self, t, self) 运算顺序
                float lx = org.joml.Math.fma(nx - cx, t, cx), ly = org.joml.Math.fma(ny - cy, t, cy), lw = org.joml.Math.fma(nw - cw, t, cw);
                double ndcX = lx / lw, ndcY = ly / lw;
                if (ndcX < minX) minX = ndcX; if (ndcX > maxX) maxX = ndcX;
                if (ndcY < minY) minY = ndcY; if (ndcY > maxY) maxY = ndcY;
                emitted = true;
            }
        }

        if (!emitted) {
            return null;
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
            return null;
        }
        return new Bounds(x0, y0, x1 - x0, y1 - y0);
    }

    /**
     * Sutherland–Hodgman：把矩形裁到 {@code w >= NEAR_W_EPSILON} 的一侧。
     *
     * <p>用 {@code w} 而不是真正的近平面对 {@code -w <= z} 做裁剪，是因为后面只做齐次除法：
     * 只要 w 足够大，除法就不会炸；多留下来的那一小片会被屏幕范围夹住，不影响正确性。
     */
    private static List<Vector4f> clipAgainstNearPlane(Vector4f[] corners) {
        List<Vector4f> output = new ArrayList<>(corners.length + 2);
        for (int i = 0; i < corners.length; i++) {
            Vector4f current = corners[i];
            Vector4f next = corners[(i + 1) % corners.length];
            boolean currentInside = current.w >= NEAR_W_EPSILON;
            boolean nextInside = next.w >= NEAR_W_EPSILON;
            if (currentInside) {
                output.add(current);
            }
            if (currentInside != nextInside) {
                float t = (NEAR_W_EPSILON - current.w) / (next.w - current.w);
                output.add(new Vector4f(current).lerp(next, t));
            }
        }
        return output;
    }
}

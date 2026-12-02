package com.aeroportal.client;

import org.joml.FrustumIntersection;
import org.joml.Matrix4fc;
import org.joml.Vector4f;
import org.joml.Vector4fc;

/**
 * 视锥与投影矩阵防死循环保护。
 *
 * <p>原版 {@link net.minecraft.client.renderer.culling.Frustum#offsetToFullyIncludeCameraCube}
 * 假定投影矩阵是标准对称透视视锥，其中 {@code viewVector = matrix^T * (0, 0, 1, 0)}
 * 指向相机正前方，且沿着 {@code -viewVector} 每次退 4 格必定进入 6 个裁剪面内部。
 * 当重入 {@code LevelRenderer#renderLevel} 使用斜近裁剪面（{@link ObliqueProjection}）
 * 或近距离/极端角度构建出倾斜或退化的投影/视锥时，{@code viewVector} 会偏离甚至翻转，
 * 导致该 {@code while/for} 循环永远无法满足 {@code intersectAab(...) == -2} 而卡死 {@code Render thread}。
 */
public final class PortalFrustumGuard {

    /** 传送门重入渲染期间单次立方体偏移允许的最大迭代步数。 */
    public static final int MAX_PORTAL_OFFSET_STEPS = 16;

    /** 常态帧下的保底迭代上限，避免异常模组状态或极端视角触发无限循环。 */
    public static final int MAX_DEFAULT_OFFSET_STEPS = 128;

    private static final double MIN_VIEW_VECTOR_LEN_SQ = 1e-6;
    private static final float OFFSET_DISTANCE = 4.0f;

    /**
     * 偏移执行结果，包含最终相机偏移坐标、是否成功落入 6 面之内以及实际步数。
     */
    public record Result(double camX, double camY, double camZ, boolean converged, int iterations) {
    }

    private PortalFrustumGuard() {
    }

    /** 校验 4x4 矩阵全部 16 个分量均为有限值（无 NaN / Infinity）。 */
    public static boolean isFiniteMatrix(Matrix4fc m) {
        if (m == null) {
            return false;
        }
        return Float.isFinite(m.m00()) && Float.isFinite(m.m01()) && Float.isFinite(m.m02()) && Float.isFinite(m.m03())
                && Float.isFinite(m.m10()) && Float.isFinite(m.m11()) && Float.isFinite(m.m12()) && Float.isFinite(m.m13())
                && Float.isFinite(m.m20()) && Float.isFinite(m.m21()) && Float.isFinite(m.m22()) && Float.isFinite(m.m23())
                && Float.isFinite(m.m30()) && Float.isFinite(m.m31()) && Float.isFinite(m.m32()) && Float.isFinite(m.m33());
    }

    /** 校验四维向量各分量均为有限值。 */
    public static boolean isFiniteVector(Vector4fc v) {
        return v != null
                && Float.isFinite(v.x())
                && Float.isFinite(v.y())
                && Float.isFinite(v.z())
                && Float.isFinite(v.w());
    }

    /**
     * 校验视锥后退向量有效：各轴有限且三维长度平方不小于阈值（防止零向量导致原点纹丝不动）。
     */
    public static boolean isValidViewVector(Vector4fc viewVector) {
        if (viewVector == null
                || !Float.isFinite(viewVector.x())
                || !Float.isFinite(viewVector.y())
                || !Float.isFinite(viewVector.z())) {
            return false;
        }
        double lenSq = (double) viewVector.x() * viewVector.x()
                + (double) viewVector.y() * viewVector.y()
                + (double) viewVector.z() * viewVector.z();
        return Double.isFinite(lenSq) && lenSq >= MIN_VIEW_VECTOR_LEN_SQ;
    }

    /** 校验一次相机立方体偏移调用的所有前置状态是否有效。 */
    public static boolean isValidState(int step, double camX, double camY, double camZ, Vector4f viewVector) {
        return step > 0
                && Double.isFinite(camX)
                && Double.isFinite(camY)
                && Double.isFinite(camZ)
                && isValidViewVector(viewVector);
    }

    /**
     * 执行有界且防御退化的相机立方体视锥偏移。
     *
     * <p>若输入状态无效（非正步长、NaN/Inf 坐标、零/退化 {@code viewVector}）或在
     * {@code maxSteps} 步内未能满足 {@code intersectAab == -2}，则回滚为原始 {@code (camX, camY, camZ)}
     * 立即返回，彻底阻断死循环并避免把视锥拉偏。
     */
    public static Result offsetBounded(FrustumIntersection intersection,
                                       double camX, double camY, double camZ,
                                       Vector4f viewVector, int step, int maxSteps) {
        if (intersection == null || maxSteps <= 0 || !isValidState(step, camX, camY, camZ, viewVector)) {
            return new Result(camX, camY, camZ, false, 0);
        }

        double minX = Math.floor(camX / (double) step) * (double) step;
        double minY = Math.floor(camY / (double) step) * (double) step;
        double minZ = Math.floor(camZ / (double) step) * (double) step;
        double maxX = Math.ceil(camX / (double) step) * (double) step;
        double maxY = Math.ceil(camY / (double) step) * (double) step;
        double maxZ = Math.ceil(camZ / (double) step) * (double) step;

        double curX = camX;
        double curY = camY;
        double curZ = camZ;
        double stepX = (double) (viewVector.x() * OFFSET_DISTANCE);
        double stepY = (double) (viewVector.y() * OFFSET_DISTANCE);
        double stepZ = (double) (viewVector.z() * OFFSET_DISTANCE);

        int iterations = 0;
        while (iterations < maxSteps) {
            int test = intersection.intersectAab(
                    (float) (minX - curX),
                    (float) (minY - curY),
                    (float) (minZ - curZ),
                    (float) (maxX - curX),
                    (float) (maxY - curY),
                    (float) (maxZ - curZ));
            if (test == FrustumIntersection.INSIDE) {
                return new Result(curX, curY, curZ, true, iterations);
            }
            curX -= stepX;
            curY -= stepY;
            curZ -= stepZ;
            iterations++;
            if (!Double.isFinite(curX) || !Double.isFinite(curY) || !Double.isFinite(curZ)) {
                return new Result(camX, camY, camZ, false, iterations);
            }
        }

        return new Result(camX, camY, camZ, false, iterations);
    }
}

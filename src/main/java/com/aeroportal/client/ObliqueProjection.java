package com.aeroportal.client;

import com.aeroportal.portal.PortalGeometry;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3d;
import org.joml.Vector4f;

/**
 * 斜近裁剪面（Lengyel）：把投影矩阵的近平面替换成任意平面，从而裁掉门框外的一切。
 *
 * <p>平面用视图空间方程 {@code n·p + d = 0} 表示，保留 {@code n·p + d >= 0} 的一侧。
 *
 * <p><b>索引约定</b>：JOML 的字段是 {@code m<col><row>}（m10 是第 0 列第 1 行），
 * 所以 Lengyel 公式里的 {@code P[row][col]} 对应 JOML 的 {@code m<col><row>}。
 * 写成 m<row><col> 会让修改落到错误的矩阵元素上，表现为"裁剪完全不生效"。
 */
public final class ObliqueProjection {

    /**
     * 最近一次 {@link #applyIfPossible} 实际采用的远平面安全缩放系数（1.0 = 未缩放）。
     */
    public static volatile float lastFarScale = 1.0f;

    /**
     * 斜投影前向深度合法性下界：若相机前方 20m / 65m 的采样点落到 {@code z_ndc < -0.95}
     * （例如地面被斜近平面裁空成纯蓝天），立即判定斜投影退化并回退标准透视。
     */
    public static final double FORWARD_SAMPLE_MIN_Z_NDC = -0.95;

    private ObliqueProjection() {
    }

    /** 原地修改并返回 {@code projection}（等价于 {@link #applyIfPossible}，但丢弃"是否生效"这一位）。 */
    public static Matrix4f apply(Matrix4f projection, Vector4f plane) {
        applyIfPossible(projection, plane);
        return projection;
    }

    /**
     * 原地把近平面换成 {@code plane}，并<b>报告是否真的生效</b>。
     *
     * <p><b>为什么必须回报这一位：</b>本方法有若干退化出口（矩阵/平面非有限、标准透视分量缺失、
     * 平面与近平面近平行导致 {@code dot ≈ 0}）。这些出口原来只是"静默返回原矩阵"，
     * 而静默失效的表现就是<b>门内突然出现一大块目标门框的黑曜石</b>——现象与"裁剪面算错"
     * 完全一样，排查时会去怀疑数学，而真正的原因在这里根本没执行。
     * 调用方拿到 {@code false} 就能把它记进诊断位（{@code PortalRenderHook.lastObliqueApplied}），
     * 让"斜裁剪没生效"变成可观测事实而不是靠肉眼猜。
     *
     * @return true 表示投影矩阵的第三行已被替换（近平面 = 给定平面）
     */
    public static boolean applyIfPossible(Matrix4f projection, Vector4f plane) {
        lastFarScale = 1.0f;
        if (!PortalFrustumGuard.isFiniteMatrix(projection) || !PortalFrustumGuard.isFiniteVector(plane)) {
            return false;
        }
        if (Math.abs(projection.m00()) < 1e-9f
                || Math.abs(projection.m11()) < 1e-9f
                || Math.abs(projection.m23()) < 1e-9f) {
            return false;
        }

        float sign = Math.signum(plane.w);
        if (sign == 0.0f) {
            sign = 1.0f;
        }

        // P[2][0]=m02, P[2][1]=m12, P[2][2]=m22, P[3][2]=m23, P[0][0]=m00, P[1][1]=m11
        Vector4f q = new Vector4f(
                (sign + projection.m02()) / projection.m00(),
                (sign + projection.m12()) / projection.m11(),
                -1.0f,
                (1.0f + projection.m22()) / projection.m23());

        float dot = plane.x * q.x + plane.y * q.y + plane.z * q.z + plane.w * q.w;
        if (!Float.isFinite(dot) || Math.abs(dot) < 1e-9f) {
            return false; // 退化：平面与近平面平行且过原点，或产生非有限值，保持原样
        }

        Vector4f c = new Vector4f(plane).mul(2.0f / dot);
        // Lengyel 只在「裁剪面与近平面平行」时保证远平面不变。裁剪面一倾斜，z_ndc=+1 那个面
        // 也跟着倾斜，于是远处几何会越过 z_ndc=1 被**远平面**截断——实机表现就是平视门洞时
        // 几十格外的草地整片消失（实测：距门 1 格、pitch=2°、前方 65 格的地面 zNdc=1.0027）。
        // 抬头/低头改变了裁剪面与视线的夹角，截断位置随之移动，所以看起来像"抬头就恢复"。
        //
        // 修法：按原始视锥远平面四角求 max((c·p)/w)，超过 2 就把 c 等比缩小，
        // 把 z=+1 面推到原始远平面之外。近平面仍精确落在给定平面上——那里 c·p 恒为 0，
        // 等比缩放不改变它；代价只是深度分辨率变粗（远比"远景被切掉"可接受）。
        float farScale = farPlaneSafeScale(projection, c);
        lastFarScale = farScale;
        if (farScale < 1.0f) {
            c.mul(farScale);
        }
        float m02 = c.x - projection.m03();
        float m12 = c.y - projection.m13();
        float m22 = c.z - projection.m23();
        float m32 = c.w - projection.m33();
        if (!Float.isFinite(m02) || !Float.isFinite(m12) || !Float.isFinite(m22) || !Float.isFinite(m32)) {
            return false;
        }

        // 第三行 = c - 第四行：P[3][0]=m03, P[3][1]=m13, P[3][2]=m23, P[3][3]=m33
        projection.m02(m02);
        projection.m12(m12);
        projection.m22(m22);
        projection.m32(m32);
        return true;
    }

    /**
     * 按输出矩阵实测前向 NDC 深度合法性，替代纯几何阈值猜测：
     * <ul>
     *   <li>仅当矩阵合法且 {@link #applyIfPossible} 成功写入后，采样相机前方 5m、20m、65m；</li>
     *   <li>若任一采样出现 {@code NaN}/非有限、{@code zNdc20 < -0.95}、{@code zNdc65 < -0.95}
     *       或发生深度反转（{@code zNdc65 <= zNdc20}），返回 {@code null} 以回退标准透视投影。</li>
     * </ul>
     */
    public static Matrix4f applyValidatedOrNull(Matrix4f baseProjection, Vector4f plane) {
        if (!PortalFrustumGuard.isFiniteMatrix(baseProjection) || !PortalFrustumGuard.isFiniteVector(plane)) {
            lastFarScale = 1.0f;
            return null;
        }
        Matrix4f candidate = new Matrix4f(baseProjection);
        if (!applyIfPossible(candidate, plane) || !isForwardDepthValid(candidate)) {
            lastFarScale = 1.0f;
            return null;
        }
        return candidate;
    }

    /** 校验视图空间前向射线（5m / 20m / 65m）经 {@code projection} 变换后的 NDC 深度是否合法且单调递增。 */
    public static boolean isForwardDepthValid(Matrix4f projection) {
        if (!PortalFrustumGuard.isFiniteMatrix(projection)) {
            return false;
        }
        double z5 = forwardRayClipZ(projection, 5.0);
        double z20 = forwardRayClipZ(projection, 20.0);
        double z65 = forwardRayClipZ(projection, 65.0);
        if (!Double.isFinite(z5) || !Double.isFinite(z20) || !Double.isFinite(z65)) {
            return false;
        }
        if (z20 < FORWARD_SAMPLE_MIN_Z_NDC || z65 < FORWARD_SAMPLE_MIN_Z_NDC) {
            return false;
        }
        return z65 > z20;
    }

    /** 计算视图空间前向 {@code (0, 0, -distance, 1)} 经 {@code projection} 投影后的 {@code z_ndc}。 */
    public static double forwardRayClipZ(Matrix4f projection, double distance) {
        if (projection == null || !Double.isFinite(distance) || distance <= 0.0) {
            return Double.NaN;
        }
        Vector4f clip = projection.transform(new Vector4f(0.0f, 0.0f, (float) -distance, 1.0f));
        if (!Float.isFinite(clip.z) || !Float.isFinite(clip.w) || Math.abs(clip.w) < 1.0e-6f) {
            return Double.NaN;
        }
        return clip.z / clip.w;
    }

    /**
     * 让远平面不被斜裁剪面"拉进来"的缩放系数（1.0 表示无需调整）。
     *
     * <p>推导：替换第三行后 {@code z_ndc = (c·p)/w - 1}。近平面处 {@code c·p = 0} 恒为 -1；
     * 远平面处要求 {@code (c·p)/w <= 2}。{@code (c·p)/w} 在远平面矩形上是线性的，
     * 极值必在四角，所以取四角最大值即可。
     *
     * <p>远平面距离从投影矩阵反解：{@code far = m32 / (m22 + 1)}，横向半宽/半高由
     * {@code 1/m00}、{@code 1/m11} 得到。矩阵不标准（例如 bob 被折进来）时宁可不动，
     * 也不要用一个错的比例去改深度映射。
     */
    private static float farPlaneSafeScale(Matrix4f projection, Vector4f c) {
        if (Math.abs(projection.m00()) < 1e-9f || Math.abs(projection.m11()) < 1e-9f) {
            return 1.0f;
        }
        float tanX = 1.0f / projection.m00();
        float tanY = 1.0f / projection.m11();
        float denom = projection.m22() + 1.0f;
        if (!Float.isFinite(tanX) || !Float.isFinite(tanY) || Math.abs(denom) < 1e-6f) {
            return 1.0f;
        }
        float far = projection.m32() / denom;
        if (!Float.isFinite(far) || far <= 0.0f) {
            return 1.0f;
        }
        // 沿 4 条角射线在**多个距离**上采样，而不是只看远平面。
        //
        // 为什么只采远平面不够：沿一条射线（视图空间 eye 在原点，p = t·d，w = t）有
        //   ratio(t) = (c·p)/w = c.x·dx + c.y·dy + c.z·dz + c.w/t
        // 最后一项随 t 变化——它**不是**常数。远平面上 t 最大、该项最小，于是
        // "最大值在远平面"只在 c.w <= 0 时成立。近距离微俯视（实机 D≈1.4、pitch≈-3°）
        // 恰好让 c.w > 0 且 t 小，ratio 在 20 格处冲到 1.58，z_ndc > 1 被远平面切掉，
        // 表现就是"只剩门下孤岛"。
        //
        // 采样下限取 1 格：比这更近的几何已经在相机附近，本来就会被近平面/玩家头部挡住，
        // 为它把整个深度范围压扁不划算。
        float maxRatio = Float.NEGATIVE_INFINITY;
        float[] distances = {1.0f, 2.0f, 4.0f, 8.0f, 16.0f, 32.0f, far};
        for (float t : distances) {
            if (t <= 0.0f || t > far) {
                continue;
            }
            for (int sx = -1; sx <= 1; sx += 2) {
                for (int sy = -1; sy <= 1; sy += 2) {
                    float px = sx * t * tanX;
                    float py = sy * t * tanY;
                    float ratio = (c.x * px + c.y * py + c.z * (-t) + c.w) / t;
                    if (Float.isFinite(ratio)) {
                        maxRatio = Math.max(maxRatio, ratio);
                    }
                }
            }
        }
        if (!Float.isFinite(maxRatio) || maxRatio <= 2.0f) {
            return 1.0f;
        }
        // 下限 0.05：极端斜角下宁可保留一点深度精度，也不让缩放把深度范围压成一条线
        return Math.max(0.05f, 2.0f / maxRatio);
    }

    /**
     * 近距离保护：当观察眼位到门平面的垂直距离 {@code dist} 小于 {@code forwardOffset}（如 {@code 0.56}）时，
     * 动态收紧前推量至 {@code Math.min(forwardOffset, dist * 0.5)}，防止贴脸穿门前一瞬间
     * 斜近裁剪面越过眼位导致门内画面被整块切空。
     */
    public static double safeForwardOffset(double forwardOffset, double perpendicularDistance) {
        if (!(forwardOffset > 0.0) || !(perpendicularDistance > 0.0)
                || !Double.isFinite(forwardOffset) || !Double.isFinite(perpendicularDistance)) {
            return 0.0;
        }
        return perpendicularDistance < forwardOffset
                ? Math.min(forwardOffset, perpendicularDistance * 0.5)
                : forwardOffset;
    }

    /**
     * 观察空间斜裁剪平面 {@code C} 分量（朝向相机前向 {@code -Z}）的最小绝对值阈值：
     * 低于 {@code 0.18} 说明裁剪面接近掠射（如 {@code |C| ≈ 0.087 ~ 0.095}），
     * 斜投影会让 {@code zNdc20} 暴涨到 {@code 5.49 ~ 9.65} 并毁坏视锥裁剪，应跳过斜裁剪。
     */
    public static final float GRAZING_PLANE_Z_EPSILON = 0.18f;

    /**
     * 次级掠射保护：当裁剪面偏侧（{@code |C| < 0.30}）且正向相机侧带有正偏移（{@code D > 0.25}）时，
     * 裁剪面紧贴或略过近平面边缘，同样跳过斜裁剪退回标准透视。
     */
    public static final float GRAZING_BEHIND_CAMERA_Z_EPSILON = 0.30f;

    /** 配合 {@link #GRAZING_BEHIND_CAMERA_Z_EPSILON} 判定的归一化平面 {@code D} 分量下限。 */
    public static final float GRAZING_BEHIND_CAMERA_W_LIMIT = 0.25f;

    /**
     * 校验并修正观察空间斜裁剪平面方向，确保其始终朝向虚拟相机前方可视半空间（{@code C < 0}）：
     * <ul>
     *   <li>若平面非有限或 {@code |C| < 0.18}（大斜角掠射），返回 {@code null} 以跳过斜裁剪；</li>
     *   <li>若 {@code C > 0}（法线算反），自动将四元组 {@code (A, B, C, D)} 整体取反使 {@code C < 0}；</li>
     *   <li>规范化后若 {@code |C| < 0.30 && D > 0.25}，同样返回 {@code null} 以避免近平面越界失真。</li>
     * </ul>
     */
    public static Vector4f ensureForwardHalfSpace(Vector4f plane) {
        if (!PortalFrustumGuard.isFiniteVector(plane)) {
            return null;
        }
        if (Math.abs(plane.z) < GRAZING_PLANE_Z_EPSILON) {
            return null;
        }
        Vector4f normalized = plane.z > 0.0f
                ? new Vector4f(-plane.x, -plane.y, -plane.z, -plane.w)
                : new Vector4f(plane);
        if (Math.abs(normalized.z) < GRAZING_BEHIND_CAMERA_Z_EPSILON
                && normalized.w > GRAZING_BEHIND_CAMERA_W_LIMIT) {
            return null;
        }
        return normalized;
    }

    /**
     * 计算目标侧出口门在视图空间下的斜裁剪平面方程 {@code n·p + d = 0}，
     * 并沿出口外法线前推 {@code forwardOffset} 格，彻底裁掉与出口平面共面或微突出
     * 门框内缘的黑曜石/门框方块（消除门内画面顶部的死黑边）。
     *
     * <p>保留侧是 {@code n·p + d >= 0}，即<b>沿出口外法线那一侧</b>——也就是"出口门前方的目标世界"。
     * 通过 {@link #ensureForwardHalfSpace(Vector4f)} 保证观察空间 {@code C < 0}，
     * 并在掠射退化（{@code |C| < 1e-3}）时返回 {@code null} 跳过斜裁剪。
     *
     * @return 视图空间平面；几何退化或掠射时返回 {@code null}，
     *         调用方必须据此跳过斜裁剪而不是拿一个坏平面去改投影矩阵
     */
    public static Vector4f destinationClipPlane(PortalGeometry destination,
                                                Vector3d cameraEye,
                                                Quaternionf viewRotation,
                                                double forwardOffset) {
        if (destination == null || cameraEye == null || viewRotation == null) {
            return null;
        }
        Vector3d normalWorld = destination.normal();
        Vector3d clipOrigin = new Vector3d(destination.origin()).fma(forwardOffset, normalWorld);
        Vector3d normalView = new Quaternionf(viewRotation).transform(normalWorld, new Vector3d());
        Vector3d pointView = new Quaternionf(viewRotation)
                .transform(clipOrigin.sub(cameraEye), new Vector3d());
        double d = -normalView.dot(pointView);
        Vector4f plane = new Vector4f((float) normalView.x, (float) normalView.y, (float) normalView.z, (float) d);
        return ensureForwardHalfSpace(plane);
    }
}

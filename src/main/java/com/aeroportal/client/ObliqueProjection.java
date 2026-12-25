package com.aeroportal.client;

import com.aeroportal.portal.PortalGeometry;
import java.util.ArrayList;
import java.util.List;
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
     * 斜投影前向深度合法性下界：若相机前方 5m / 20m / 65m 的采样点<b>落在裁剪面保留侧</b>
     * 却仍被压到 {@code z_ndc < -0.95}（例如地面被斜近平面裁空成纯蓝天），
     * 立即判定斜投影退化并回退标准透视。
     *
     * <p>为什么强调"保留侧"：相机在出口门后方 8 格时，视线 5 格处的点还在门平面背后，
     * 被裁掉是正确行为；对它套这条下界会把正常姿态误判成退化（实测 420 组常规姿态里 168 组中招）。
     */
    public static final double FORWARD_SAMPLE_MIN_Z_NDC = -0.95;

    /**
     * 斜投影前向深度合法性上界：采样点落到 {@code z_ndc > 0.98} 说明斜投影把<b>远平面</b>也带斜了，
     * 20~65 格外本该可见的远景会被 GPU 远裁剪面整片切掉（实机表现：门内只剩近处约 6.5 格孤岛
     * 悬在蓝天里，远景草地全没了）。
     *
     * <p>为什么是 0.98 而不是 1.0：{@code z_ndc = 1} 就是远裁剪面本身，顶点在浮点里稍微超一点
     * 就会被裁掉，贴着 1 判定等于没有余量；0.02 与下界的 0.05 余量是同一套保守口径。
     */
    public static final double FORWARD_SAMPLE_MAX_Z_NDC = 0.98;

    /**
     * 远平面安全缩放系数的下限。撞到它说明这个裁剪面已经把可用深度范围压到底，
     * 再怎么压也换不来"远平面不越界"——此时整条斜投影必须判定为退化
     * （{@link #applyValidatedOrNull} 返回 {@code null}），而不是输出一个必然越界的矩阵。
     */
    public static final float MIN_FAR_SCALE = 0.05f;

    /**
     * 远平面安全缩放的<b>目标</b> {@code (c·p)/w} 上界：{@code z_ndc = (c·p)/w - 1}，
     * 所以 1.98 对应 {@code z_ndc = 0.98}，与 {@link #FORWARD_SAMPLE_MAX_Z_NDC} 是同一个数。
     * 把缩放目标定在校验线上（而不是 1.0），才能让"通过校验"等价于"远平面不越界"。
     */
    private static final float FAR_RATIO_LIMIT = (float) (1.0 + FORWARD_SAMPLE_MAX_Z_NDC);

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
        // 修法：按原始视锥求 max((c·p)/w)，超过目标就把 c 等比缩小，把 z=+1 面推到原始远平面之外。
        // 近平面仍精确落在给定平面上——那里 c·p 恒为 0，等比缩放不改变它；
        // 代价只是深度分辨率变粗（远比"远景被切掉"可接受）。
        // 注意：缩放有下限，所以"缩了之后仍然越界"是可能的——那种平面必须整条判退化，
        // 不能把矩阵交出去（见 applyValidatedOrNull / isFarPlaneWithinDepthRange）。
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
     *   <li>若任一采样出现 {@code NaN}/非有限、越过 {@code [-0.95, 0.98]} 深度区间
     *       或深度不再随距离递增，返回 {@code null} 以回退标准透视投影；</li>
     *   <li>还要额外校验视锥<b>角点</b>的深度极值（{@link #isFarPlaneWithinDepthRange}），
     *       否则缩放撞到下限时"已经压到最小却仍然越界"的矩阵会被当成合法输出。</li>
     * </ul>
     */
    public static Matrix4f applyValidatedOrNull(Matrix4f baseProjection, Vector4f plane) {
        return applyValidatedOrNull(baseProjection, plane, null, null, null);
    }

    /**
     * 在 {@link #applyValidatedOrNull(Matrix4f, Vector4f)} 之外，额外校验<b>出口门槛前方地面</b>的 NDC 深度。
     *
     * <h2>为什么前向射线（5m/20m/65m）不够</h2>
     * <p>那三个点取的是<b>相机视线</b>上的点。微俯视时视线打在地面上，但门槛正后方那几格草地
     * 在视线的<b>下方</b>——斜近平面把它们推到 {@code z_ndc < -0.95} 时，前向采样依然全部合格，
     * 玩家看到的却是"门槛后面被切出一道空带"。门槛（{@code exitBottomY - 0.05}）与前方
     * {@code 0.5m ~ 8m} 正是这条空带出现的位置。
     *
     * @param groundSamples 世界坐标采样点（用 {@link #thresholdGroundSamples} 生成）；{@code null}/空表示跳过该校验
     * @return 通过全部校验的斜投影矩阵；任一采样越界则返回 {@code null}（调用方回退标准对称透视）
     */
    public static Matrix4f applyValidatedOrNull(Matrix4f baseProjection, Vector4f plane,
                                                Quaternionf viewRotation, Vector3d eye,
                                                List<Vector3d> groundSamples) {
        if (!PortalFrustumGuard.isFiniteMatrix(baseProjection) || !PortalFrustumGuard.isFiniteVector(plane)) {
            lastFarScale = 1.0f;
            return null;
        }
        Matrix4f candidate = new Matrix4f(baseProjection);
        if (!applyIfPossible(candidate, plane)
                || !isForwardDepthValid(candidate, plane)
                || !isFarPlaneWithinDepthRange(baseProjection, candidate)
                || !isGroundDepthValid(candidate, viewRotation, eye, groundSamples)) {
            lastFarScale = 1.0f;
            return null;
        }
        return candidate;
    }

    /** 门槛下沿再往下探的距离：门框方块自身厚 1 格、门面在中轴平面上，取 0.05 只吃掉亚像素级误差。 */
    public static final double THRESHOLD_GROUND_DROP = 0.05;

    /** 门槛前方地面的最近采样距离（格）。再近就是门框方块本身。 */
    public static final double THRESHOLD_GROUND_MIN_DISTANCE = 0.5;

    /** 门槛前方地面的最远采样距离（格）：8 格之外已由雾与视距主导，切不切看不出差别。 */
    public static final double THRESHOLD_GROUND_MAX_DISTANCE = 8.0;

    /**
     * 出口门槛前方地面的采样点（世界坐标）。
     *
     * <p>高度取门的四个角里<b>最低</b>那个再减 {@link #THRESHOLD_GROUND_DROP}——不直接用
     * {@code origin.y}：门可以是斜的，也可以是 Sable 子层级里被旋转过的，只有"最低角点"才真是门槛下沿。
     *
     * <p>水平方向取门法向在水平面上的投影。法向竖直（地板门/顶棚门）时没有"门槛前方"可言，
     * 返回空列表跳过该校验——那种门的地面关系由前向射线覆盖。
     */
    public static List<Vector3d> thresholdGroundSamples(PortalGeometry destination) {
        if (destination == null) {
            return List.of();
        }
        double minY = Double.POSITIVE_INFINITY;
        double centerX = 0.0;
        double centerZ = 0.0;
        for (int i = 0; i < 4; i++) {
            double u = (i == 1 || i == 2) ? destination.width() : 0.0;
            double v = (i >= 2) ? destination.height() : 0.0;
            Vector3d corner = new Vector3d(destination.origin())
                    .fma(u, destination.axisW())
                    .fma(v, destination.axisH());
            minY = Math.min(minY, corner.y);
            centerX += corner.x * 0.25;
            centerZ += corner.z * 0.25;
        }
        Vector3d normal = destination.normal();
        Vector3d horizontal = new Vector3d(normal.x, 0.0, normal.z);
        if (!(horizontal.lengthSquared() > 1.0e-8)) {
            return List.of();
        }
        horizontal.normalize();
        double groundY = minY - THRESHOLD_GROUND_DROP;
        double[] distances = {THRESHOLD_GROUND_MIN_DISTANCE, 1.0, 2.0, 4.0, THRESHOLD_GROUND_MAX_DISTANCE};
        List<Vector3d> samples = new ArrayList<>(distances.length);
        for (double t : distances) {
            samples.add(new Vector3d(centerX, groundY, centerZ).fma(t, horizontal));
        }
        return samples;
    }

    /**
     * 校验一组世界坐标采样点经 {@code projection} 变换后的 NDC 深度。
     *
     * <p>只查<b>相机前方</b>的点（{@code w > 0}）：相机背后的点被近平面裁掉是正确的，
     * 对它要求深度范围没有意义（与 {@link #isForwardDepthValid} 里"下界只对保留侧生效"同一口径）。
     */
    public static boolean isGroundDepthValid(Matrix4f projection, Quaternionf viewRotation, Vector3d eye,
                                             List<Vector3d> groundSamples) {
        if (groundSamples == null || groundSamples.isEmpty()) {
            return true;
        }
        if (!PortalFrustumGuard.isFiniteMatrix(projection) || viewRotation == null || eye == null) {
            return false;
        }
        Quaternionf view = new Quaternionf(viewRotation);
        Vector3d viewSpace = new Vector3d();
        Vector4f clip = new Vector4f();
        for (Vector3d sample : groundSamples) {
            if (sample == null || !Double.isFinite(sample.x) || !Double.isFinite(sample.y) || !Double.isFinite(sample.z)) {
                return false;
            }
            viewSpace.set(sample).sub(eye);
            view.transform(viewSpace, viewSpace);
            projection.transform((float) viewSpace.x, (float) viewSpace.y, (float) viewSpace.z, 1.0f, clip);
            if (!Float.isFinite(clip.z) || !Float.isFinite(clip.w)) {
                return false;
            }
            if (clip.w <= 1.0e-6f) {
                continue; // 相机背后：被近平面裁掉是正确行为
            }
            double zNdc = clip.z / clip.w;
            if (!Double.isFinite(zNdc)) {
                return false;
            }
            if (zNdc < FORWARD_SAMPLE_MIN_Z_NDC || zNdc > FORWARD_SAMPLE_MAX_Z_NDC) {
                return false;
            }
        }
        return true;
    }

    /**
     * 校验视图空间前向射线（5m / 20m / 65m）经 {@code projection} 变换后的 NDC 深度是否
     * 落在 {@code [-0.95, 0.98]} 内，且随距离单调递增。
     *
     * <p>没有裁剪平面信息时按"三个采样点都在保留侧"的保守口径处理（与旧实现一致）；
     * 渲染主路径用带平面信息的重载 {@link #isForwardDepthValid(Matrix4f, Vector4f)}。
     */
    public static boolean isForwardDepthValid(Matrix4f projection) {
        return isForwardDepthValid(projection, null);
    }

    /**
     * 校验前向 NDC 深度：下界只对<b>落在裁剪面保留侧</b>的采样点生效，上界对所有采样点生效。
     *
     * <p><b>为什么下界必须区分保留侧</b>：相机在出口门后方 8 格时，视线 5 格处的点本来就在
     * 门平面背后——相机与门之间的一切都该被斜近平面裁掉，对它要求 {@code z_ndc >= -0.95}
     * 会把这种<b>完全正常</b>的姿态误判成退化（实测：420 组常规姿态里有 168 组因此被误拒，
     * 等于把 40% 的门内画面退回标准透视、重新露出目标门框的黑曜石）。
     * 只有保留侧的点才有资格要求 {@code z_ndc >= -0.95}：那里被压到 -1 以下才说明斜投影裁错了。
     *
     * @param plane 视图空间斜裁剪平面（{@code n·p + d >= 0} 为保留侧）；{@code null} 表示全部按保留侧处理
     */
    private static boolean isForwardDepthValid(Matrix4f projection, Vector4f plane) {
        if (!PortalFrustumGuard.isFiniteMatrix(projection)) {
            return false;
        }
        Vector4f forwardTmp = new Vector4f();
        double z5 = forwardRayClipZInto(projection, 5.0, forwardTmp);
        double z20 = forwardRayClipZInto(projection, 20.0, forwardTmp);
        double z65 = forwardRayClipZInto(projection, 65.0, forwardTmp);
        if (!Double.isFinite(z5) || !Double.isFinite(z20) || !Double.isFinite(z65)) {
            return false;
        }
        // 下界：只查保留侧的点（见方法注释里的 8 格反例）。
        if (onKeepSide(plane, 5.0) && z5 < FORWARD_SAMPLE_MIN_Z_NDC) {
            return false;
        }
        if (onKeepSide(plane, 20.0) && z20 < FORWARD_SAMPLE_MIN_Z_NDC) {
            return false;
        }
        if (onKeepSide(plane, 65.0) && z65 < FORWARD_SAMPLE_MIN_Z_NDC) {
            return false;
        }
        // 上界：旧实现完全没查，于是"斜投影把 20m/65m 地面推到 z_ndc = 5.29 / 5.69"这种矩阵
        // 被判为合法——远景被远裁剪面整片切掉，门里只剩近处孤岛悬在蓝天里。
        // 被裁掉的点 z_ndc < -1，不可能越过 +0.98，所以上界不必区分保留侧。
        if (z20 > FORWARD_SAMPLE_MAX_Z_NDC || z65 > FORWARD_SAMPLE_MAX_Z_NDC) {
            return false;
        }
        // 5m 不得比 20m 更远：那说明深度随距离**递减**，远的东西反而更靠近近平面、会被近平面裁掉。
        // 20m→65m 用严格递增：退化平面（c.w == 0）会让三点深度完全相同，深度映射变成常数、
        // 完全失去区分度，必须回退——ObliqueProjectionNearRangeTest 钉着这条回归。
        return z5 <= z20 && z65 > z20;
    }

    /**
     * 视图空间前向 {@code distance} 格处的点 {@code (0, 0, -distance)} 是否落在裁剪面保留侧
     * （{@code n·p + d >= 0}）。{@code plane == null} 时按保留侧处理。
     */
    private static boolean onKeepSide(Vector4f plane, double distance) {
        if (plane == null) {
            return true;
        }
        double value = -plane.z * distance + plane.w;
        return !Double.isFinite(value) || value >= 0.0;
    }

    /** 计算视图空间前向 {@code (0, 0, -distance, 1)} 经 {@code projection} 投影后的 {@code z_ndc}。 */
    public static double forwardRayClipZ(Matrix4f projection, double distance) {
        return forwardRayClipZInto(projection, distance, new Vector4f());
    }

    private static double forwardRayClipZInto(Matrix4f projection, double distance, Vector4f clip) {
        if (projection == null || !Double.isFinite(distance) || distance <= 0.0) {
            return Double.NaN;
        }
        clip.set(0.0f, 0.0f, (float) -distance, 1.0f).mul(projection);
        if (!Float.isFinite(clip.z) || !Float.isFinite(clip.w) || Math.abs(clip.w) < 1.0e-6f) {
            return Double.NaN;
        }
        return clip.z / clip.w;
    }

    /**
     * 让远平面不被斜裁剪面"拉进来"的缩放系数（1.0 表示无需调整）。
     *
     * <p>推导：替换第三行后 {@code z_ndc = (c·p)/w - 1}。近平面处 {@code c·p = 0} 恒为 -1；
     * 视锥内要求 {@code (c·p)/w <= FAR_RATIO_LIMIT}（即 {@code z_ndc <= 0.98}）。
     * {@code (c·p)/w} 在任一固定深度上是线性的（极值在四角），且沿射线只由 {@code c.w/t} 随距离单调，
     * 所以视锥内的极值必在 {@code t = far} 或 {@code t → 1} 的某个角点上。
     *
     * <p>远平面距离从投影矩阵反解：{@code far = m32 / (m22 + 1)}，横向半宽/半高由
     * {@code 1/m00}、{@code 1/m11} 得到。矩阵不标准（例如 bob 被折进来）时宁可不动，
     * 也不要用一个错的比例去改深度映射。
     *
     * <p>返回值的下限是 {@link #MIN_FAR_SCALE}：撞到下限时返回下限（而不是 0 或异常），
     * 由调用方 {@link #applyValidatedOrNull} 用 {@link #isFarPlaneWithinDepthRange} 判成退化。
     * 这样 {@link #applyIfPossible} 的既有语义（能写就写、如实回报）不受影响。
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
        // 解析求视锥内 (c·p)/w 的极值，而不是按距离列表采样。
        //
        // 沿一条角射线（视图空间 eye 在原点，p = (sx·t·tanX, sy·t·tanY, -t)，w = t）有
        //   ratio(t) = c.x·sx·tanX + c.y·sy·tanY - c.z + c.w/t
        // 前两项与 t 无关，只有 c.w/t 随 t 单调：c.w <= 0 时极值在 t = far，c.w > 0 时极值在 t → 1。
        // 所以**极值只可能落在这两个端点**，按 {1,2,4,8,16,32,far} 采样是白跑（而且一旦有人
        // 改动采样表就会漏掉真实极值）。取 |c.x| / |c.y| 即等价于选让两项同号的那个角点。
        float corner = Math.abs(c.x) * tanX + Math.abs(c.y) * tanY - c.z;
        float extreme = c.w <= 0.0f ? c.w / far : c.w;
        float maxRatio = corner + extreme;
        if (!Float.isFinite(maxRatio) || maxRatio <= FAR_RATIO_LIMIT) {
            return 1.0f;
        }
        // 目标不是 z_ndc = 1，而是 FORWARD_SAMPLE_MAX_Z_NDC：校验用的正是 0.98 这条线，
        // 若只把极值压到 1.0，一个**其实没被裁**的矩阵（贴近门的正面门，极值 0.985）会被校验拒掉，
        // "通过校验"与"远平面不越界"就变成两件不同的事。按 0.98 求缩放让两者重合。
        float required = FAR_RATIO_LIMIT / maxRatio;
        if (required >= 1.0f) {
            return 1.0f;
        }
        // 撞到下限说明这个平面已经换不到安全的深度映射。这里返回下限而不是 0/异常，
        // 是为了不改变 applyIfPossible"尽量写、如实报告"的既有语义；退化判定交给
        // applyValidatedOrNull 里的 isFarPlaneWithinDepthRange（它会看到极值仍然越界）。
        return Math.max(MIN_FAR_SCALE, required);
    }

    /**
     * 校验输出矩阵的<b>远平面极端角点</b>也没有越过 {@code z_ndc = FORWARD_SAMPLE_MAX_Z_NDC}。
     *
     * <p>为什么光查前向射线不够：{@code farPlaneSafeScale} 撞到下限 {@link #MIN_FAR_SCALE} 时，
     * 输出矩阵本身就是自相矛盾的——"已经压到最小了，却仍然越界"。此时前向射线上那三个点
     * <b>可能</b>恰好还在范围内（越界发生在视锥角点），{@link #isForwardDepthValid} 于是放行，
     * 玩家看到的却是画面边缘的远景被整片切掉。这里直接查极值，把"压到下限仍然越界"判成退化。
     *
     * <p>极值从输出矩阵反解：第三行 = c - 第四行，而第四行没有被替换，
     * 所以 {@code c = row2 + row3}；{@code tanX / tanY / far} 取基准投影（输出矩阵的 m22/m32 已被改写，
     * 不能再用它反解远平面距离）。
     *
     * <p>基准矩阵不是标准透视（反解不出 tan/far）时返回 {@code false}（fail-closed）：
     * Lengyel 行替换本身就假定标准透视，这种输入宁可回退标准透视，也不要拿一个算不准的比例放行。
     */
    private static boolean isFarPlaneWithinDepthRange(Matrix4f baseProjection, Matrix4f obliqueProjection) {
        if (!PortalFrustumGuard.isFiniteMatrix(baseProjection)
                || !PortalFrustumGuard.isFiniteMatrix(obliqueProjection)) {
            return false;
        }
        float tanX = 1.0f / baseProjection.m00();
        float tanY = 1.0f / baseProjection.m11();
        float denom = baseProjection.m22() + 1.0f;
        if (!Float.isFinite(tanX) || !Float.isFinite(tanY) || Math.abs(denom) < 1e-6f) {
            return false;
        }
        float far = baseProjection.m32() / denom;
        if (!Float.isFinite(far) || far <= 0.0f) {
            return false;
        }
        float cx = obliqueProjection.m02() + baseProjection.m03();
        float cy = obliqueProjection.m12() + baseProjection.m13();
        float cz = obliqueProjection.m22() + baseProjection.m23();
        float cw = obliqueProjection.m32() + baseProjection.m33();
        if (!Float.isFinite(cx) || !Float.isFinite(cy) || !Float.isFinite(cz) || !Float.isFinite(cw)) {
            return false;
        }
        float corner = Math.abs(cx) * tanX + Math.abs(cy) * tanY - cz;
        float extreme = cw <= 0.0f ? cw / far : cw;
        float ratio = corner + extreme;
        // 1e-2 的绝对容差对应 z_ndc 上 0.01 的余量（1.99 仍 < 1.0 的实际裁剪面），
        // 用来吸收 float 往返误差，而不是给"越界"留后门。
        return Float.isFinite(ratio) && ratio <= FAR_RATIO_LIMIT + 1.0e-2f;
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
        Quaternionf viewRot = new Quaternionf(viewRotation);
        Vector3d normalView = viewRot.transform(normalWorld, new Vector3d());
        Vector3d pointView = viewRot.transform(clipOrigin.sub(cameraEye), new Vector3d());
        double d = -normalView.dot(pointView);
        Vector4f plane = new Vector4f((float) normalView.x, (float) normalView.y, (float) normalView.z, (float) d);
        return ensureForwardHalfSpace(plane);
    }
}

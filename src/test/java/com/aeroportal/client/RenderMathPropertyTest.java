package com.aeroportal.client;

import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalTransform;
import com.aeroportal.portal.Pose;
import org.joml.Matrix4f;
import org.joml.Quaterniond;
import org.joml.Quaternionf;
import org.joml.Vector3d;
import org.joml.Vector4f;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 渲染数学的<b>不变量</b>测试：不锁逐点像素值，只锁"任何正确实现都必须满足"的关系
 * （对称、单调、往返、正比、只改某一行）。逐点数值写死在测试里只会随夹具一起腐化，
 * 而这类关系一旦被破坏——比如索引按行读、往返换了基底——画面会静默变错。
 *
 * <p><b>JOML 列主序提醒（本项目踩过）</b>：字段名是 {@code m<列><行>}，即 {@code mXY} 是
 * 第 X 列第 Y 行。对透视矩阵这意味着 {@code m23 = -1} 属于 <b>w 行</b>（w = -z_view），
 * 而 z 行的常数项是 {@code m32}。按"行主序"读会把断言写在实现根本不会碰的元素上，
 * 这种断言永远为真——本文件里凡是断言"某元素没被改动"的地方都按列主序取下标。
 */
class RenderMathPropertyTest {

    private static final float FOV = (float) Math.toRadians(70.0);
    private static final float NEAR = 0.05f;
    private static final float FAR = 1000.0f;
    private static final int SCREEN_W = 640;
    private static final int SCREEN_H = 480;

    /** 门面 2x3：竖长方形，这样轴搞反（宽高对调）不会被正方形的对称性掩盖。 */
    private static final double PORTAL_W = 2.0;
    private static final double PORTAL_H = 3.0;

    private static Matrix4f perspective() {
        return new Matrix4f().perspective(FOV, (float) SCREEN_W / SCREEN_H, NEAR, FAR);
    }

    /**
     * 造一扇"法向朝 +Z（朝相机）"的门：轴 W = +X、H = +Y，origin 取最小角，
     * 与 {@link PortalGeometry} 的约定一致（{@code normal = axisW × axisH}）。
     */
    private static PortalGeometry portalCenteredAt(double centerX, double centerY, double centerZ) {
        return new PortalGeometry(
                new Vector3d(centerX - PORTAL_W / 2.0, centerY - PORTAL_H / 2.0, centerZ),
                new Vector3d(1.0, 0.0, 0.0),
                new Vector3d(0.0, 1.0, 0.0),
                PORTAL_W, PORTAL_H);
    }

    /** 出发端：原点处、法向 +Z。 */
    private static PortalGeometry srcPortal() {
        return portalCenteredAt(0.0, 0.0, 0.0);
    }

    /** 目标端：沿 +X 平移 10 格，尺寸与朝向都和出发端相同（往返可逆的前提）。 */
    private static PortalGeometry dstPortal() {
        return portalCenteredAt(10.0, 0.0, 0.0);
    }

    /** 故意用非轴对齐的相机朝向，避免"只有对齐才算得对"的伪通过。 */
    private static Pose tiltedCamera() {
        return new Pose(new Vector3d(1.0, 1.0, 2.0), new Quaterniond().rotateY(0.6).rotateX(0.25));
    }

    /**
     * 把门的法向翻到另一侧，但矩形本身不动：反 axisW <b>并且</b>把锚点移到另一端。
     *
     * <p>只反 axisW 不换锚点，矩形会沿 axisW 整体漂一个门宽——这是真会发生的 bug，
     * 服务端建门处（{@code PortalFrameBlock}）专门为此同步换了锚点。
     */
    private static PortalGeometry flipNormalKeepingRectangle(PortalGeometry g) {
        return new PortalGeometry(
                new Vector3d(g.origin()).fma(g.width(), g.axisW()),
                new Vector3d(g.axisW()).negate(),
                new Vector3d(g.axisH()),
                g.width(), g.height());
    }

    private static float ndcZ(Matrix4f m, float viewZ) {
        Vector4f clip = m.transform(new Vector4f(0.0f, 0.0f, viewZ, 1.0f));
        return clip.z / clip.w;
    }

    // ------------------------------------------------------------------
    // 1. PortalScreenBounds：包围盒的位置与面积不变量
    // ------------------------------------------------------------------

    @Test
    void boundsCenterStaysOnScreenCenterWhileCameraFacesPortalCenter() {
        Matrix4f projection = perspective();
        for (double distance : new double[]{6.0, 12.0, 24.0}) {
            PortalGeometry portal = portalCenteredAt(0.0, 0.0, -distance);
            PortalScreenBounds.Bounds b = PortalScreenBounds
                    .compute(projection, new Vector3d(), new Quaternionf(), portal, SCREEN_W, SCREEN_H)
                    .orElseThrow(() -> new AssertionError("相机正对门中心时包围盒不该为空，distance=" + distance));
            // 门关于视图轴对称 => 投影后 min + max = 0 => 包围盒中心恒在屏幕中心。
            // 视图变换用错（没取共轭、或多个转置）都会让中心偏出去。
            assertEquals(SCREEN_W / 2.0, b.x() + b.width() / 2.0, 1.0, "水平中心应贴屏幕中心，distance=" + distance);
            assertEquals(SCREEN_H / 2.0, b.y() + b.height() / 2.0, 1.0, "垂直中心应贴屏幕中心，distance=" + distance);
        }
    }

    @Test
    void boundsAreaShrinksStrictlyAsCameraMovesAway() {
        Matrix4f projection = perspective();
        double[] distances = {6.0, 12.0, 24.0};
        long[] areas = new long[distances.length];
        for (int i = 0; i < distances.length; i++) {
            PortalScreenBounds.Bounds b = PortalScreenBounds
                    .compute(projection, new Vector3d(), new Quaternionf(),
                            portalCenteredAt(0.0, 0.0, -distances[i]), SCREEN_W, SCREEN_H)
                    .orElseThrow();
            areas[i] = (long) b.width() * b.height();
            // 面积必须来自真实投影，而不是"被屏幕边界钳到 0"的假象
            assertTrue(b.width() > 0 && b.height() > 0, "包围盒必须非退化，distance=" + distances[i]);
            assertTrue(b.x() > 0 && b.y() > 0 && b.x() + b.width() < SCREEN_W && b.y() + b.height() < SCREEN_H,
                    "不该触到屏幕边界，否则面积不再反映投影，distance=" + distances[i]);
        }
        assertTrue(areas[0] > areas[1], "距离变大面积必须变小：" + areas[0] + " -> " + areas[1]);
        assertTrue(areas[1] > areas[2], "距离变大面积必须变小：" + areas[1] + " -> " + areas[2]);
        // 透视的 1/z² 律：距离翻倍 -> 面积约 1/4。容差放宽到 ±15%，
        // 只用来排除"面积和距离无关/线性"这类实现错误；整数取整会带进几个百分点噪声。
        for (int i = 1; i < distances.length; i++) {
            double ratio = (double) areas[i - 1] / areas[i];
            assertTrue(ratio > 3.4 && ratio < 4.6, "距离翻倍时面积比应接近 4，实际 " + ratio);
        }
    }

    @Test
    void portalBehindRotatedCameraYieldsEmptyBounds() {
        Matrix4f projection = perspective();
        // 偏航 90°：相机改为朝 -X 看，于是 x = -5 的门在正前方、x = +5 的门在背后。
        // 刻意不用 180°：180° 的四元数共轭是它自己，取不取共轭得到同一个旋转，
        // 那样的夹具分不出"视图矩阵到底有没有用上相机朝向"（实测：180° 夹具抓不到这个 bug）。
        Quaternionf yaw90 = new Quaternionf().rotationY((float) Math.toRadians(90.0));
        assertTrue(PortalScreenBounds
                        .compute(projection, new Vector3d(), yaw90, doorFacingX(-5.0), SCREEN_W, SCREEN_H)
                        .isPresent(),
                "偏航 90° 后 x=-5 的门在正前方，包围盒必须非空");
        assertTrue(PortalScreenBounds
                        .compute(projection, new Vector3d(), yaw90, doorFacingX(5.0), SCREEN_W, SCREEN_H)
                        .isEmpty(),
                "偏航 90° 后 x=+5 的门应完全在相机背后，包围盒必须为空");
    }

    /** 位于 x = centerX 处、门面垂直于 X 的门：轴 W = +Z、H = +Y，尺寸与主夹具一致。 */
    private static PortalGeometry doorFacingX(double centerX) {
        return new PortalGeometry(
                new Vector3d(centerX, -PORTAL_H / 2.0, -PORTAL_W / 2.0),
                new Vector3d(0.0, 0.0, 1.0),
                new Vector3d(0.0, 1.0, 0.0),
                PORTAL_W, PORTAL_H);
    }

    // ------------------------------------------------------------------
    // 2. PortalCameraMath.virtualCamera：往返与平面镜像
    // ------------------------------------------------------------------

    @Test
    void virtualCameraRoundTripRestoresOriginalCamera() {
        Pose camera = tiltedCamera();
        Pose virtual = PortalCameraMath.virtualCamera(srcPortal(), dstPortal(), camera);
        assertNotNull(virtual);

        // 再镜像一次（dst -> src）。这里刻意走 PortalTransform 本体而不是再调一次
        // virtualCamera：虚拟相机恒落在 dst 的背面，会被"进入侧"守卫拒绝（见下面的 @Disabled）。
        Vector3d backPosition = PortalTransform.mapPosition(dstPortal(), srcPortal(), virtual.position());
        Quaterniond backRotation = PortalTransform.rotationBetween(dstPortal(), srcPortal())
                .mul(new Quaterniond(virtual.rotation()), new Quaterniond());

        assertEquals(camera.position().x, backPosition.x, 1e-9, "往返后位置应回到原相机");
        assertEquals(camera.position().y, backPosition.y, 1e-9, "往返后位置应回到原相机");
        assertEquals(camera.position().z, backPosition.z, 1e-9, "往返后位置应回到原相机");

        // 四元数的正负号代表同一个旋转，直接比分量会误判；改为比"对三个基向量的作用"。
        Vector3d[] axes = {new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), new Vector3d(0, 0, 1)};
        for (Vector3d axis : axes) {
            Vector3d expected = camera.rotation().transform(new Vector3d(axis));
            Vector3d actual = backRotation.transform(new Vector3d(axis));
            assertEquals(expected.x, actual.x, 1e-9, "往返后朝向应回到原相机，axis=" + axis);
            assertEquals(expected.y, actual.y, 1e-9, "往返后朝向应回到原相机，axis=" + axis);
            assertEquals(expected.z, actual.z, 1e-9, "往返后朝向应回到原相机，axis=" + axis);
        }
    }

    @Test
    void virtualCameraKeepsDistanceFromPortalPlane() {
        Pose camera = tiltedCamera();
        Pose virtual = PortalCameraMath.virtualCamera(srcPortal(), dstPortal(), camera);
        assertNotNull(virtual);

        double inFront = srcPortal().signedDistance(camera.position());
        double behindDst = dstPortal().signedDistance(virtual.position());
        assertTrue(inFront > 0.0, "夹具前提：相机应在 src 的进入侧");
        // 门两侧的变换是刚体旋转：到各自平面的距离必须守恒，只是换了侧。
        // 距离算错会让透视里的近裁/缩放整片漂移。
        assertEquals(inFront, -behindDst, 1e-9, "虚拟相机到 dst 的距离应等于相机到 src 的距离（侧反转）");
    }

    @Test
    void flippedPortalNormalMirrorsVirtualCameraAcrossPlane() {
        PortalGeometry dst = dstPortal();
        PortalGeometry flipped = flipNormalKeepingRectangle(dst);
        assertEquals(-1.0, flipped.normal().dot(dst.normal()), 1e-9, "夹具前提：翻面后法向应相反");
        // 翻面必须不动矩形：锚点仍在同一平面上，且"另一端"恰好与原锚点重合
        assertEquals(0.0, dst.signedDistance(flipped.origin()), 1e-9, "翻面后锚点必须仍落在门平面上");
        assertEquals(0.0, new Vector3d(flipped.origin()).fma(flipped.width(), flipped.axisW())
                .sub(dst.origin()).length(), 1e-9, "翻面后矩形的另一端必须与原锚点重合（矩形没动）");

        // 相机正好在门中轴线上：翻面后的虚拟相机是原虚拟相机关于门平面的<b>精确镜像</b>。
        assertFlippedNormalMirror(new Pose(new Vector3d(0.0, 0.0, 2.0), new Quaterniond()), "正对门中心");
        // 偏轴相机：多出一项面内镜像（见 helper 里的注释），必须仍然满足。
        assertFlippedNormalMirror(tiltedCamera(), "偏离门中轴线");
    }

    /**
     * 把"法向反转"的几何后果拆成三条可分别证伪的关系。
     *
     * <p>设相机在 src 局部的 {@code (u, v, d)}、门宽 {@code w}。原朝向下虚拟相机相对 dst 原点为
     * {@code (w-u)W + vH - dN}；矩形不动地翻法向时锚点换到另一端、{@code axisW} 也反了，结果变成
     * {@code uW + vH + dN}。于是：
     * <ul>
     *   <li>法向分量精确取反（虚拟相机换到门平面另一侧）；</li>
     *   <li>{@code axisH} 分量不变；</li>
     *   <li>{@code axisW} 分量关于门中线 {@code w/2} 镜像——相机在轴线上（{@code u = w/2}）时退化成不变。</li>
     * </ul>
     * 第三条正是"翻面时只反 axisW 不换锚点"会踩的坑：那种门把虚拟相机整体推走一个门宽。
     */
    private static void assertFlippedNormalMirror(Pose camera, String label) {
        PortalGeometry dst = dstPortal();
        PortalGeometry flipped = flipNormalKeepingRectangle(dst);
        Pose virtual = PortalCameraMath.virtualCamera(srcPortal(), dst, camera);
        Pose mirrored = PortalCameraMath.virtualCamera(srcPortal(), flipped, camera);
        assertNotNull(virtual, label + "：原朝向应能算出虚拟相机");
        assertNotNull(mirrored, label + "：翻面后应仍能算出虚拟相机");

        Vector3d origin = dst.origin();
        Vector3d relative = new Vector3d(virtual.position()).sub(origin);
        Vector3d relativeMirrored = new Vector3d(mirrored.position()).sub(origin);
        // 比"在门基底上的投影分量"而不是比世界坐标：结论不依赖夹具恰好轴对齐。
        assertEquals(-relative.dot(dst.normal()), relativeMirrored.dot(dst.normal()), 1e-9,
                label + "：法向分量应关于门平面取反（虚拟相机换侧）");
        assertEquals(relative.dot(dst.axisH()), relativeMirrored.dot(dst.axisH()), 1e-9,
                label + "：面内 axisH 分量应不变");
        assertEquals(PORTAL_W - relative.dot(dst.axisW()), relativeMirrored.dot(dst.axisW()), 1e-9,
                label + "：面内 axisW 分量应关于门中线镜像");

        // 位置之外朝向也必须刚好转 180°：镜像后的相机是"从另一面看回来"。
        assertEquals(Math.PI, new Quaterniond(mirrored.rotation()).difference(virtual.rotation()).angle(), 1e-9,
                label + "：翻面后虚拟相机朝向应与原朝向相差 180°");
    }

    @Test
    @Disabled("实测不成立（偏轴相机）：翻面后虚拟相机只在法向分量上关于门平面镜像，面内 axisW 分量还要再对门中线"
            + "镜像——因为'矩形不动地翻法向'必然把 axisW 一并反过来（锚点换到另一端）。实测相机落在 src 局部"
            + " u=2（门宽 W=2 的边缘）时，两点的 axisW 分量相差 2.0，正好一个门宽；只有相机位于门中轴线"
            + "（u = w/2）时才是严格镜像。正确关系见 flippedPortalNormalMirrorsVirtualCameraAcrossPlane。")
    void flippedNormalMakesVirtualCameraAnExactPlaneMirrorForAnyCamera() {
        Pose camera = tiltedCamera();
        PortalGeometry dst = dstPortal();
        Pose virtual = PortalCameraMath.virtualCamera(srcPortal(), dst, camera);
        Pose mirrored = PortalCameraMath.virtualCamera(srcPortal(), flipNormalKeepingRectangle(dst), camera);
        assertNotNull(virtual);
        assertNotNull(mirrored);
        Vector3d origin = dst.origin();
        Vector3d relative = new Vector3d(virtual.position()).sub(origin);
        Vector3d relativeMirrored = new Vector3d(mirrored.position()).sub(origin);
        // 字面意义上的"关于门平面对称"：三个分量里只有法向取反
        assertEquals(relative.dot(dst.axisW()), relativeMirrored.dot(dst.axisW()), 1e-9, "axisW 分量应不变");
        assertEquals(-relative.dot(dst.normal()), relativeMirrored.dot(dst.normal()), 1e-9, "法向分量应取反");
    }

    @Test
    @Disabled("实测不成立：虚拟相机恒落在 dst 背面（d_dst = -d_src），第二次调用 virtualCamera 会被"
            + "“进入侧”守卫直接拒绝并返回 null，因此经 virtualCamera 的往返拿不到原相机。"
            + "真往返见 virtualCameraRoundTripRestoresOriginalCamera（走 PortalTransform 本体）。"
            + "疑似缺口：若将来做嵌套透视（门里看门），第二层会拿到 null 而静默不渲染。")
    void secondPassThroughVirtualCameraReturnsOriginalCamera() {
        Pose camera = tiltedCamera();
        Pose virtual = PortalCameraMath.virtualCamera(srcPortal(), dstPortal(), camera);
        assertNotNull(virtual);
        Pose back = PortalCameraMath.virtualCamera(dstPortal(), srcPortal(), virtual);
        assertNotNull(back, "按往返语义，第二次镜像应返回原相机");
        assertEquals(camera.position().x, back.position().x, 1e-9);
        assertEquals(camera.position().y, back.position().y, 1e-9);
        assertEquals(camera.position().z, back.position().z, 1e-9);
    }

    // ------------------------------------------------------------------
    // 3. ObliqueProjection：裁剪平面就是给定平面，且只改 z 行
    // ------------------------------------------------------------------

    /** 与近平面平行的裁剪面：保留 -z - 1 >= 0 一侧（即 z <= -1）。 */
    private static Vector4f planeAtZMinusOne() {
        return new Vector4f(0.0f, 0.0f, -1.0f, -1.0f);
    }

    /** 倾斜裁剪面 0.6x + 0.3y - 0.8z - 1 = 0：四个分量都非零，索引写错会立刻暴露。 */
    private static Vector4f tiltedPlane() {
        return new Vector4f(0.6f, 0.3f, -0.8f, -1.0f);
    }

    @Test
    void obliqueProjectionNeverTouchesTheWComponent() {
        Matrix4f original = perspective();
        Matrix4f oblique = ObliqueProjection.apply(new Matrix4f(original), planeAtZMinusOne());
        for (float viewZ : new float[]{-FAR, -5.0f, -1.0f, -0.5f}) {
            float wOriginal = original.transform(new Vector4f(0.0f, 0.0f, viewZ, 1.0f)).w;
            float wOblique = oblique.transform(new Vector4f(0.0f, 0.0f, viewZ, 1.0f)).w;
            // 斜裁剪按定义只替换 z 行；w 仍是 -z_view。这条同时是列主序的哨兵：
            // 若有人把 m02/m12/m22/m32 写成 m20/m21/m22/m23（按行读），w 会立刻变形。
            assertEquals(wOriginal, wOblique, 1e-4f, "斜裁剪不得改动 w 分量，viewZ=" + viewZ);
            assertEquals(-viewZ, wOblique, 1e-4f, "透视的 w 分量必须等于 -z_view，viewZ=" + viewZ);
        }
        assertTrue(oblique.transform(new Vector4f(0.0f, 0.0f, -FAR, 1.0f)).w > 0.0f,
                "远平面上的点在斜裁剪后 w 仍是正值（不可能变负）");
    }

    @Test
    @Disabled("实测不成立：斜裁剪只改写 z 行，w 分量恒为 -z_view，远平面点（z = -1000）的 w 实测为 +1000。"
            + "“只保留门内”靠的是 z' > w'（门外点的 z_ndc < -1 被剔除），不是 w 变负——"
            + "w 变负会连 x/y 映射一起失效。真正的裁剪断言见 obliqueClipsPointsOutsideThePlane。")
    void farPlanePointHasNegativeWAfterObliqueProjection() {
        Matrix4f oblique = ObliqueProjection.apply(perspective(), planeAtZMinusOne());
        float w = oblique.transform(new Vector4f(0.0f, 0.0f, -FAR, 1.0f)).w;
        assertTrue(w < 0.0f, "按原假设，远平面点的 w 应为负，实际 " + w);
    }

    @Test
    void obliqueClipPlaneMapsExactlyToTheNdcBoundary() {
        // 平行近平面的裁剪面：z = -1 上的点
        assertOnPlaneMapsToBoundary(planeAtZMinusOne(), new Vector3d(0.0, 0.0, -1.0));
        // 倾斜裁剪面上的两个不同点（0.6x + 0.3y - 0.8z - 1 = 0）。
        // 若矩阵元素写错索引，"平行特殊情况"可能仍然对，倾斜面一定暴露。
        assertOnPlaneMapsToBoundary(tiltedPlane(), new Vector3d(0.5, 0.25, -0.78125));
        assertOnPlaneMapsToBoundary(tiltedPlane(), new Vector3d(-0.4, 0.0, -1.55));
    }

    private static void assertOnPlaneMapsToBoundary(Vector4f plane, Vector3d point) {
        Matrix4f oblique = ObliqueProjection.apply(perspective(), plane);
        Vector4f clip = oblique.transform(new Vector4f((float) point.x, (float) point.y, (float) point.z, 1.0f));
        assertTrue(Math.abs(clip.w) > 1e-3f, "裁剪边界点不该落在 w = 0（退化），点=" + point);
        // 裁剪面上的点必须正好落在 z_ndc = -1：这是"近平面被替换成该平面"的定义，
        // 也是斜裁剪唯一能证明自己生效的可判定信号。
        assertEquals(-1.0f, clip.z / clip.w, 1e-3f, "裁剪面上的点必须映射到 z_ndc = -1，点=" + point);
    }

    @Test
    void obliqueClipsPointsOutsideThePlane() {
        Matrix4f original = perspective();
        Matrix4f oblique = ObliqueProjection.apply(new Matrix4f(original), planeAtZMinusOne());

        // 门内（比裁剪面更远）：必须留在裁剪体里
        for (float viewZ : new float[]{-2.0f, -5.0f, -FAR}) {
            float ndc = ndcZ(oblique, viewZ);
            assertTrue(ndc > -1.0f && ndc <= 1.0f, "门内的点必须保留，viewZ=" + viewZ + " z_ndc=" + ndc);
        }
        // 相机与裁剪面之间：必须被裁掉（z_ndc < -1）
        for (float viewZ : new float[]{-0.5f, -0.9f}) {
            float ndc = ndcZ(oblique, viewZ);
            assertTrue(ndc < -1.0f, "相机与裁剪面之间的点必须被裁掉，viewZ=" + viewZ + " z_ndc=" + ndc);
            // 对照组：原始投影下这些点完全在裁剪体内。
            // 两条同时成立才说明"裁掉"确实是斜裁剪做的，而不是投影本来就裁。
            float ndcPlain = ndcZ(original, viewZ);
            assertTrue(ndcPlain > -1.0f && ndcPlain < 1.0f,
                    "原始投影不该裁掉这些点，viewZ=" + viewZ + " z_ndc=" + ndcPlain);
        }
    }

    @Test
    void obliqueClipScaleIsPositiveAndConstant() {
        Vector4f plane = tiltedPlane();
        Matrix4f oblique = ObliqueProjection.apply(perspective(), plane);
        float scale = Float.NaN;
        for (Vector3d p : new Vector3d[]{new Vector3d(0.0, 0.0, -2.0), new Vector3d(0.3, -0.2, -4.0)}) {
            Vector4f clip = oblique.transform(new Vector4f((float) p.x, (float) p.y, (float) p.z, 1.0f));
            float planeValue = plane.x * (float) p.x + plane.y * (float) p.y + plane.z * (float) p.z + plane.w;
            assertTrue(Math.abs(planeValue) > 1e-3f, "夹具前提：点不落在裁剪面上，点=" + p);
            float current = (clip.z + clip.w) / planeValue;
            // z' + w' = c·p 必须正比于平面方程：比例系数为正是"保留 n·p + d >= 0 那一侧"
            // 的唯一证据，系数变负会把整扇门裁空（画面全黑）。
            assertTrue(current > 0.0f, "缩放系数必须为正，否则保留的半空间反了，点=" + p + " 系数=" + current);
            if (Float.isNaN(scale)) {
                scale = current;
            } else {
                assertEquals(scale, current, 1e-3f, "(z' + w') 必须正比于平面方程，系数与点无关");
            }
        }
        assertFalse(Float.isNaN(scale), "至少要检查一个点");
    }

    @Test
    void obliqueOnlyRewritesTheZRow() {
        Matrix4f original = perspective();
        Matrix4f oblique = ObliqueProjection.apply(new Matrix4f(original), tiltedPlane());

        float[] before = new float[16];
        float[] after = new float[16];
        original.get(before);
        oblique.get(after);

        boolean zRowChanged = false;
        for (int col = 0; col < 4; col++) {
            for (int row = 0; row < 4; row++) {
                int index = col * 4 + row; // 列主序：第 col 列第 row 行的下标
                if (row == 2) {
                    zRowChanged |= Math.abs(before[index] - after[index]) > 1e-6f;
                } else {
                    assertEquals(before[index], after[index], 1e-6f,
                            "只有 z 行可以被改写，m" + col + row + " 不该被碰");
                }
            }
        }
        assertTrue(zRowChanged, "倾斜裁剪面下 z 行必须真的变化，否则这条断言是空的");
        // x/y 缩放不动，屏幕包围盒与 scissor 的横纵映射才继续有效
        assertEquals(original.m00(), oblique.m00(), 1e-6f, "m00（x 缩放）不该被斜裁剪改动");
        assertEquals(original.m11(), oblique.m11(), 1e-6f, "m11（y 缩放）不该被斜裁剪改动");
    }

    // ------------------------------------------------------------------
    // 夹具自检：几何构造本身不合法时，上面所有断言都会变成噪声
    // ------------------------------------------------------------------

    @Test
    void fixturesRejectIllFormedGeometry() {
        // PortalGeometry 的三条不变量（归一化、正交、正尺寸）。测试夹具一旦破坏它们，
        // 投影断言会因为"门本来就不对"而失真，所以专门锁住。
        assertThrows(IllegalArgumentException.class, () -> new PortalGeometry(
                new Vector3d(), new Vector3d(2.0, 0.0, 0.0), new Vector3d(0.0, 1.0, 0.0), 2.0, 3.0),
                "未归一化的 axisW 必须被拒绝");
        assertThrows(IllegalArgumentException.class, () -> new PortalGeometry(
                new Vector3d(), new Vector3d(1.0, 0.0, 0.0), new Vector3d(1.0, 0.0, 0.0), 2.0, 3.0),
                "非正交的 axisW/axisH 必须被拒绝");
        assertThrows(IllegalArgumentException.class, () -> new PortalGeometry(
                new Vector3d(), new Vector3d(1.0, 0.0, 0.0), new Vector3d(0.0, 1.0, 0.0), 0.0, 3.0),
                "非正宽度必须被拒绝");
    }
}

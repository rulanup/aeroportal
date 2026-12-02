package com.aeroportal.client;

import com.aeroportal.portal.PortalGeometry;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 只测 {@link PortalSurfaceRenderer} 里能纯算的部分（角点展开、面积、法向、颜色包装）。
 *
 * <p>为什么不去 mock {@code MultiBufferSource}/{@code VertexConsumer}：
 * 这一层的价值全在"顶点摆在哪"，顶点算错再多 mock 也发现不了；
 * 而 vertex 提交本身要真实 GL 上下文与 BufferBuilder 状态，单测里 mock 出来只是在测 mock。
 * 顶点摆放是否真的进了画面，交给真客户端截图那条路径（见 ClientSmokeHarness 的门面像素断言）。
 */
class PortalSurfaceRendererTest {

    private static final double EPS = 1e-9;

    /** 轴对齐：原点 (0,0,0)，法向 +Z，宽 2 高 3。 */
    private static PortalGeometry axisAligned() {
        return new PortalGeometry(new Vector3d(0, 0, 0), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
    }

    /**
     * 船载门的典型形态：基底非轴对齐（axisW 斜在世界 XZ 面上），验证面积/法向的结论不依赖轴对齐。
     * axisW=(0.6,0,-0.8)、axisH=(0,1,0) 时 normal = axisW × axisH = (0.8,0,0.6)。
     */
    private static PortalGeometry oblique() {
        return new PortalGeometry(new Vector3d(10, -5, 3), new Vector3d(0.6, 0, -0.8),
                new Vector3d(0, 1, 0), 1.5, 2.2);
    }

    /** 三角形 (0,1,2) + (2,3,0) 的面积和。四边形只要共面且凸，这个和就是它的真实面积。 */
    private static double quadArea(Vector3d[] corners) {
        return triangleArea(corners[0], corners[1], corners[2])
                + triangleArea(corners[0], corners[2], corners[3]);
    }

    private static double triangleArea(Vector3d a, Vector3d b, Vector3d c) {
        Vector3d e1 = new Vector3d(b).sub(a);
        Vector3d e2 = new Vector3d(c).sub(a);
        return new Vector3d(e1).cross(e2).length() / 2.0;
    }

    /** 绕序决定的面法向：与 PortalGeometry.normal() 同向才算一致。 */
    private static Vector3d windingNormal(Vector3d[] corners) {
        Vector3d e1 = new Vector3d(corners[1]).sub(corners[0]);
        Vector3d e2 = new Vector3d(corners[2]).sub(corners[1]);
        return new Vector3d(e1).cross(e2).normalize();
    }

    private static void assertVectorEquals(Vector3d expected, Vector3d actual) {
        assertEquals(expected.x, actual.x, EPS, "x");
        assertEquals(expected.y, actual.y, EPS, "y");
        assertEquals(expected.z, actual.z, EPS, "z");
    }

    @Test
    void faceCornersFollowOriginAndAxesInOrder() {
        PortalGeometry g = axisAligned();
        Vector3d[] c = PortalSurfaceRenderer.quadCorners(g);

        assertEquals(4, c.length);
        // 顺序必须是「左下 → 右下 → 右上 → 左上」，PortalRenderHook 的描边循环也是这个顺序
        assertVectorEquals(new Vector3d(0, 0, 0), c[0]);
        assertVectorEquals(new Vector3d(2, 0, 0), c[1]);
        assertVectorEquals(new Vector3d(2, 3, 0), c[2]);
        assertVectorEquals(new Vector3d(0, 3, 0), c[3]);
    }

    @Test
    void faceCornersUseLocalExpansionForObliqueGeometry() {
        PortalGeometry g = oblique();
        Vector3d[] c = PortalSurfaceRenderer.quadCorners(g);

        // 四个角都必须是 origin + u*axisW + v*axisH 展开出来的具体点
        assertVectorEquals(g.fromLocal(new Vector3d(0, 0, 0)), c[0]);
        assertVectorEquals(g.fromLocal(new Vector3d(g.width(), 0, 0)), c[1]);
        assertVectorEquals(g.fromLocal(new Vector3d(g.width(), g.height(), 0)), c[2]);
        assertVectorEquals(g.fromLocal(new Vector3d(0, g.height(), 0)), c[3]);
    }

    @Test
    void faceCornersLieOnPortalPlane() {
        for (PortalGeometry g : new PortalGeometry[]{axisAligned(), oblique()}) {
            for (Vector3d corner : PortalSurfaceRenderer.quadCorners(g)) {
                assertEquals(0.0, g.signedDistance(corner), EPS,
                        "角点必须落在门面上，否则门面会歪出描边");
            }
        }
    }

    @Test
    void faceAreaEqualsWidthTimesHeight() {
        assertEquals(2 * 3, quadArea(PortalSurfaceRenderer.quadCorners(axisAligned())), EPS);
        assertEquals(1.5 * 2.2, quadArea(PortalSurfaceRenderer.quadCorners(oblique())), EPS);
    }

    @Test
    void faceWindingMatchesGeometryNormal() {
        for (PortalGeometry g : new PortalGeometry[]{axisAligned(), oblique()}) {
            Vector3d winding = windingNormal(PortalSurfaceRenderer.quadCorners(g));
            Vector3d normal = g.normal();
            // 同向（而不是反向）：法向传错时 debugQuads 仍会画出来，但光照/调试视图会显示成反面
            assertVectorEquals(normal, winding);
            assertTrue(winding.dot(normal) > 0.0, "绕序法向必须与 geometry.normal() 同侧");
        }
    }

    @Test
    void centerLineStraddlesMidWidthAndSpansFullHeight() {
        PortalGeometry g = axisAligned();
        Vector3d[] c = PortalSurfaceRenderer.centerLineCorners(g);
        double half = PortalSurfaceRenderer.CENTER_LINE_HALF_WIDTH;

        // 用 toLocal 转回门面坐标检查：中线在 u 上以 width/2 对称，v 上覆盖满高
        assertVectorEquals(new Vector3d(1.0 - half, 0.0, PortalSurfaceRenderer.CENTER_LINE_OFFSET),
                g.toLocal(c[0]));
        assertVectorEquals(new Vector3d(1.0 + half, 0.0, PortalSurfaceRenderer.CENTER_LINE_OFFSET),
                g.toLocal(c[1]));
        assertVectorEquals(new Vector3d(1.0 + half, 3.0, PortalSurfaceRenderer.CENTER_LINE_OFFSET),
                g.toLocal(c[2]));
        assertVectorEquals(new Vector3d(1.0 - half, 3.0, PortalSurfaceRenderer.CENTER_LINE_OFFSET),
                g.toLocal(c[3]));
    }

    @Test
    void centerLineOffsetStaysOnEntrySide() {
        // 抬起的 d 必须为正 (= 法向/进入侧)：远了会让中线飘出门面，负了会被门面自身遮掉
        for (PortalGeometry g : new PortalGeometry[]{axisAligned(), oblique()}) {
            for (Vector3d corner : PortalSurfaceRenderer.centerLineCorners(g)) {
                double d = g.toLocal(corner).z;
                assertEquals(PortalSurfaceRenderer.CENTER_LINE_OFFSET, d, EPS);
                assertTrue(d > 0.0 && d < 0.1, "中线偏移应在毫米级，实际 " + d);
            }
        }
    }

    @Test
    void centerLineAreaEqualsItsThicknessTimesHeight() {
        PortalGeometry g = axisAligned();
        double expected = (2 * PortalSurfaceRenderer.CENTER_LINE_HALF_WIDTH) * g.height();
        assertEquals(expected, quadArea(PortalSurfaceRenderer.centerLineCorners(g)), EPS);
    }

    @Test
    void centerLineWindingMatchesFaceWinding() {
        // 中线与门面共用同一份法向（render 里只算一次 normal），绕序必须同向，否则两者一个正面一个反面
        PortalGeometry g = oblique();
        assertVectorEquals(g.normal(), windingNormal(PortalSurfaceRenderer.centerLineCorners(g)));
    }

    @Test
    void centerLineStaysInsideNarrowPortal() {
        // 宽度小于 2*halfWidth 的极端门：halfWidth 要收窄，否则中线会漏到门面外
        PortalGeometry narrow = new PortalGeometry(new Vector3d(0, 0, 0), new Vector3d(1, 0, 0),
                new Vector3d(0, 1, 0), 0.1, 2);
        double half = PortalSurfaceRenderer.centerLineHalfWidth(narrow);
        assertTrue(half > 0.0 && half <= 0.1 / 2.0, "半宽必须能被门宽容下，实际 " + half);
        for (Vector3d corner : PortalSurfaceRenderer.centerLineCorners(narrow)) {
            Vector3d local = narrow.toLocal(corner);
            assertTrue(narrow.containsLocal(local.x, local.y), "中线角点跑出门面外 " + local);
        }
    }

    @Test
    void withAlphaReplacesAlphaAndKeepsRgb() {
        // 0.35 * 255 = 89.25 → round = 89 = 0x59
        assertEquals(0x59102030, PortalSurfaceRenderer.withAlpha(0xFF102030, PortalSurfaceRenderer.FACE_ALPHA));
        assertEquals(0xFF102030, PortalSurfaceRenderer.withAlpha(0x102030, 1.0F));
        assertEquals(0x00102030, PortalSurfaceRenderer.withAlpha(0xFF102030, 0.0F));
    }

    @Test
    void withAlphaClampsOutOfRangeAlpha() {
        // 调用方传了越界 alpha 也不能把整块面变成透明或让位移溢出到 RGB
        assertEquals(0xFF102030, PortalSurfaceRenderer.withAlpha(0xFF102030, 2.0F));
        assertEquals(0x00102030, PortalSurfaceRenderer.withAlpha(0xFF102030, -1.0F));
    }

    @Test
    void quadCornersWithMarginExpandsInPlaneWithoutTilting() {
        double margin = PortalSurfaceRenderer.PORTAL_QUAD_EDGE_MARGIN;
        for (PortalGeometry g : new PortalGeometry[]{axisAligned(), oblique()}) {
            Vector3d[] expanded = PortalSurfaceRenderer.quadCornersWithMargin(g, margin);
            assertEquals(4, expanded.length);
            for (Vector3d corner : expanded) {
                assertEquals(0.0, g.signedDistance(corner), EPS, "外扩角点仍必须严格共面");
            }
            assertVectorEquals(g.normal(), windingNormal(expanded));
            double expectedArea = (g.width() + 2.0 * margin) * (g.height() + 2.0 * margin);
            assertEquals(expectedArea, quadArea(expanded), EPS);
            assertVectorEquals(new Vector3d(-margin, -margin, 0.0), g.toLocal(expanded[0]));
            assertVectorEquals(new Vector3d(g.width() + margin, g.height() + margin, 0.0), g.toLocal(expanded[2]));
        }
    }

    /**
     * 源侧门框外框裁剪：门面必须沿法向朝观察者前移到门框前表面内侧。
     *
     * <p>两条建门路径给出两种平面位置，判据必须分别成立：
     * <ul>
     *   <li>黑曜石门框扫描器：门面在 1 格厚方块层正中心（半整数坐标）→ 前移 0.5 - ε；</li>
     *   <li>两角点门框路径：门面在方块边界（整数坐标）→ 不前移（前移会让门洞看起来变大）。</li>
     * </ul>
     */
    /**
     * 门面必须**零厚度薄片、严格贴在中轴平面上**，不许沿法向推出门框。
     *
     * <p>回归锚点：曾经这里返回 0.5-ε（想用几何外推模拟 IP 的逐片元外框裁剪），
     * 实机上表现为斜看/俯看时深色薄片悬空飘出黑曜石边框。现在两条建门路径都必须是 0。
     */
    @Test
    void testApertureCapOffsetIsAlwaysZeroForThinSheetGeometry() {
        PortalGeometry centered = new PortalGeometry(new Vector3d(0, 0, 5.5),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        assertEquals(0.0, PortalSurfaceRenderer.apertureCapOffset(centered), EPS,
                "黑曜石扫描器路径（门框居中）也不许前移——前移就会飘出边框");

        PortalGeometry boundary = new PortalGeometry(new Vector3d(0, 0, 5.0),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        assertEquals(0.0, PortalSurfaceRenderer.apertureCapOffset(boundary), EPS,
                "两角点门框路径同样不许前移");

        // 端到端：真正画出去的四角必须与门平面共面（有符号距离为 0）
        for (PortalGeometry g : new PortalGeometry[]{centered, boundary}) {
            Vector3d[] corners = PortalSurfaceRenderer.quadCornersWithMarginAndOffset(
                    g, PortalSurfaceRenderer.PORTAL_QUAD_EDGE_MARGIN,
                    PortalSurfaceRenderer.apertureCapOffset(g));
            for (Vector3d corner : corners) {
                assertEquals(0.0, g.signedDistance(corner), EPS,
                        "门面四角必须严格落在门框中轴平面上，不许突出边框");
            }
        }
    }

    /** 前移只改深度与覆盖，不改画面内容：四角必须整体平移同样的量，形状与面积不变。 */
    /**
     * {@code quadCornersWithMarginAndOffset} 的平移语义本身仍要成立（回退内衬与将来可能
     * 的偏移都用它），但**当前生产取值必须是 0**——这条用例把"能力"与"默认策略"分开钉住。
     */
    @Test
    void testOffsetQuadIsAPureTranslationAlongTheNormal() {
        PortalGeometry g = new PortalGeometry(new Vector3d(0, 0, 5.5),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        assertEquals(0.0, PortalSurfaceRenderer.apertureCapOffset(g), EPS,
                "生产默认偏移必须为 0（零厚度薄片贴中轴平面）");
        double offset = 0.5;

        Vector3d[] flat = PortalSurfaceRenderer.quadCornersWithMargin(g, 0.0);
        Vector3d[] lifted = PortalSurfaceRenderer.quadCornersWithMarginAndOffset(g, 0.0, offset);

        assertEquals(flat.length, lifted.length);
        for (int i = 0; i < flat.length; i++) {
            assertVectorEquals(new Vector3d(flat[i]).fma(offset, g.normal()), lifted[i]);
        }
        // 形状不变：面积与绕序法向都必须与未前移时一致
        assertEquals(quadArea(flat), quadArea(lifted), EPS);
        assertVectorEquals(windingNormal(flat), windingNormal(lifted));
        // 前移后每个角点到门平面的有符号距离都等于 offset
        for (Vector3d corner : lifted) {
            assertEquals(offset, g.signedDistance(corner), EPS);
        }
    }

    @Test
    void multiSizePortalsKeepQuadCornersWithinInteriorOpeningAndCoplanar() {
        double margin = PortalSurfaceRenderer.PORTAL_QUAD_EDGE_MARGIN;
        for (double[] dim : new double[][]{{2.0, 2.0}, {4.0, 4.0}, {5.0, 3.0}}) {
            PortalGeometry g = new PortalGeometry(
                    new Vector3d(-5.0, -60.0, -11.0),
                    new Vector3d(1.0, 0.0, 0.0),
                    new Vector3d(0.0, 1.0, 0.0),
                    dim[0], dim[1]);
            Vector3d[] corners = PortalSurfaceRenderer.quadCornersWithMarginAndOffset(
                    g, margin, PortalSurfaceRenderer.apertureCapOffset(g));
            for (Vector3d corner : corners) {
                assertEquals(0.0, g.signedDistance(corner), EPS,
                        "多尺寸门面四角必须严格落在门框平面上，禁止斜视角悬空出框");
                Vector3d local = g.toLocal(corner);
                assertTrue(local.x >= -margin - EPS && local.x <= dim[0] + margin + EPS);
                assertTrue(local.y >= -margin - EPS && local.y <= dim[1] + margin + EPS);
                assertEquals(0.0, local.z, EPS);
            }
        }
    }

    @Test
    void framedObsidianPortalAlignsFlushToObserverFrontWhileFramelessStaysZeroThickness() {
        PortalGeometry centered = new PortalGeometry(
                new Vector3d(0.0, -59.0, 10.5),
                new Vector3d(1.0, 0.0, 0.0),
                new Vector3d(0.0, 1.0, 0.0),
                2.0, 3.0);

        // 有实体黑曜石边框且居中落面（z=10.5）：从 +normal 观察时推至 10.5 + 0.502 = 11.002，
        // 从 -normal（flipped）观察时推至 10.5 - 0.502 = 9.998，消除 0.5 格内壁隧道遮挡。
        double offsetFront = PortalSurfaceRenderer.framedSurfaceOffset(centered, true, 3.0);
        assertEquals(PortalSurfaceRenderer.FRAME_FLUSH_OFFSET, offsetFront, EPS);
        PortalGeometry frontFlush = PortalSurfaceRenderer.offsetGeometry(centered, offsetFront);
        assertEquals(11.002, frontFlush.origin().z, EPS);

        PortalGeometry backCentered = centered.flipped();
        double offsetBack = PortalSurfaceRenderer.framedSurfaceOffset(backCentered, true, 3.0);
        assertEquals(PortalSurfaceRenderer.FRAME_FLUSH_OFFSET, offsetBack, EPS);
        PortalGeometry backFlush = PortalSurfaceRenderer.offsetGeometry(backCentered, offsetBack);
        assertEquals(9.998, backFlush.origin().z, EPS);

        // 无实体黑曜石边框（纯二维自由门 / smoke 悬空门）必须保持 0.0 偏移，绝不跳变
        assertEquals(0.0, PortalSurfaceRenderer.framedSurfaceOffset(centered, false, 3.0), EPS);
        assertSame(centered, PortalSurfaceRenderer.offsetGeometry(centered, 0.0));

        // 贴近穿门前（距离 < 0.532）时收紧偏移量，保留至少 0.03 格眼位前隙防止门面越过相机
        double closeOffset = PortalSurfaceRenderer.framedSurfaceOffset(centered, true, 0.20);
        assertEquals(0.17, closeOffset, EPS);
        assertEquals(0.0, PortalSurfaceRenderer.framedSurfaceOffset(centered, true, 0.02), EPS);
    }
}

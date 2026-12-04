package com.aeroportal.portal;

import java.util.Optional;
import java.util.UUID;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import org.joml.Matrix3d;
import org.joml.Quaterniond;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 90° 与 180° 门对的朝向变换、以及「点击面（放置面）」在过门后的搬运。
 *
 * <p>既有的 {@code PortalTransformRotationTest} 覆盖的是同向（0°）、宽度不同、互相垂直与 45° 偏航，
 * <b>没有</b>把 90° 与 180° 这两个「整轴」情形单独钉住。整轴情形恰恰是最容易被"顺手写反"的地方：
 * 45° 时任何转置/共轭错误都会让画面明显歪掉，而 90°/180° 时错误结果仍然是一个漂亮的轴对齐旋转，
 * 渲染与碰撞都照常工作，只是玩家过门后朝向镜像或左右颠倒——这种错只能靠断言抓。
 *
 * <h2>被钉住的契约</h2>
 * <pre>
 *   位置：mapPosition(src,dst,p) = dst.fromLocal(width_dst − u, v, −d)      // (u,v,d) = src.toLocal(p)
 *   方向：rotateDirection(src,dst,v) = R·v,  R = D·Sᵀ
 *         S = [W  H  N]、D = [−W′  H′  −N′]（两者都按<b>列</b>装基向量）
 * </pre>
 * <p>R 的语义就是 {@code (u,v,d) → (−u, v, −d)} 这个局部翻转搬到世界系里的样子，
 * 所以它必然是刚体（det = +1）。一旦有人把 {@code w − u} 省成 {@code u}，det 变成 −1，
 * 玩家过门后左右手互换，而 {@code rotationBetween} 再也解释不了 {@code mapPosition}。
 *
 * <h2>为什么「180° 对门」要分成两种配置测</h2>
 * <p>「180°」这个说法在门对上有歧义，而两种配置的 R 完全不同，混用就会写出永远失败的断言：
 * <ul>
 *   <li><b>背对背</b>（目标门 axisW 取反 ⇒ 法向 −Z）：D 与 S 完全相同 ⇒ <b>R = I</b>，
 *       方向一个都不变；u 的镜像完全由平移项 {@code dst.width·W′} 承担；</li>
 *   <li><b>同向对</b>（目标门基底与源门完全相同，法向仍 +Z，只是被挪到 z=−10）：
 *       <b>R = diag(−1, 1, −1)</b>，即绕 Y 转 180°——前后互换、左右互换、上下保持。</li>
 * </ul>
 * <p>两种都测，因为实机里两种门对都会出现；把「哪种配置该给哪组数字」写死在测试里，
 * 比在注释里口头约定可靠。
 *
 * <h2>不等宽门对：反向变换不是恒等</h2>
 * <p>{@code u} 的镜像用的是<b>目标门</b>宽度（{@code dst.width − u}），所以 A→B→A 不是恒等，
 * 而是每次沿 axisW <b>漂移 srcWidth − dstWidth</b>（源宽 2、目标宽 4 时漂移 −2）。
 * 这是当前约定的直接后果（等宽门才满足对合），不是浮点误差；连续穿越会累积，
 * 因此把它作为断言而不是"大概没问题"。
 */
class CrossPortalPlacementRotationTest {

    private static final double EPS = 1e-9;

    private static final ResourceKey<Level> OVERWORLD =
            ResourceKey.create(Registries.DIMENSION, ResourceLocation.withDefaultNamespace("overworld"));

    /** 六个轴对齐的点击面法向，顺序固定为 +X, −X, +Y, −Y, +Z, −Z。 */
    private static final Vector3d[] FACES = {
            new Vector3d(1, 0, 0), new Vector3d(-1, 0, 0),
            new Vector3d(0, 1, 0), new Vector3d(0, -1, 0),
            new Vector3d(0, 0, 1), new Vector3d(0, 0, -1)
    };

    // ------------------------------------------------------------------ 几何构造

    private static Vector3d v(double x, double y, double z) {
        return new Vector3d(x, y, z);
    }

    /** 源门：原点 (0,0,0)，2×3 竖直门，法向 +Z（玩家站在 z>0 一侧看着它）。 */
    private static PortalGeometry sourceDoor() {
        return new PortalGeometry(v(0, 0, 0), v(1, 0, 0), v(0, 1, 0), 2.0, 3.0);
    }

    /**
     * 背对背 180°：axisW 取反 ⇒ 法向 −Z，位于 (0,0,−10)。
     *
     * <p>两扇门的「进入侧」背向彼此，所以过门后世界方向<b>不变</b>（R = I）。
     */
    private static PortalGeometry backToBackDoor() {
        return new PortalGeometry(v(0, 0, -10), v(-1, 0, 0), v(0, 1, 0), 2.0, 3.0);
    }

    /**
     * 同向 180°：基底与源门完全相同（法向仍 +Z），只是被挪到 z=−10。
     *
     * <p>两侧基底相同意味着过门是绕 Y 的 180° 旋转（R = diag(−1,1,−1)）。
     */
    private static PortalGeometry sameFacingDoor() {
        return new PortalGeometry(v(0, 0, -10), v(1, 0, 0), v(0, 1, 0), 2.0, 3.0);
    }

    /** 90°：法向 +X（axisW = −Z），位于 (10,0,0)，同样 2×3。 */
    private static PortalGeometry rightAngleDoor() {
        return new PortalGeometry(v(10, 0, 0), v(0, 0, -1), v(0, 1, 0), 2.0, 3.0);
    }

    /** 比源门宽一倍的同向门：宽 4、高 3、法向 +Z，位于 (20,0,0)。 */
    private static PortalGeometry widerDoor() {
        return new PortalGeometry(v(20, 0, 0), v(1, 0, 0), v(0, 1, 0), 4.0, 3.0);
    }

    /** 一条只用于给 {@code CrossPortalRay.find} 提供记录载体的门对（两侧都走世界坐标系）。 */
    private static PortalLink linkBetween(PortalGeometry src, PortalGeometry dst) {
        return PortalLink.of(UUID.randomUUID(),
                PortalEndpoint.world(src.origin(), src.axisW(), src.axisH(), src.width(), src.height()),
                PortalEndpoint.world(dst.origin(), dst.axisW(), dst.axisH(), dst.width(), dst.height()),
                OVERWORLD, OVERWORLD);
    }

    // ------------------------------------------------------------------ 断言工具

    private static void assertVec(Vector3d expected, Vector3d actual, String message) {
        assertEquals(0.0, expected.distance(actual), EPS,
                message + "：期望 " + expected + "，实际 " + actual);
    }

    // ------------------------------------------------------- 180°：背对背（R = I）

    /**
     * 背对背 180°：位置被镜像，方向<b>一个都不变</b>。
     *
     * <p>为什么这条重要：直觉容易认为「180° 对门 ⇒ 前后互换」，于是写出
     * {@code rotateDirection(src,dst,(0,0,-1)) == (0,0,1)}。但背对背配置下
     * W→−W′=(1,0,0)、H→H′=(0,1,0)、N→−N′=(0,0,1) 三列恰好拼成单位矩阵，R 就是恒等。
     * 真正的「过门后换了个方向」由平移项 {@code dst.origin + dst.width·W′} 承担：
     * u 沿 −X 展开，所以世界 x 由 +0.5 变成 −1.5。方向不翻、位置翻，两者缺一不可。
     */
    @Test
    void backToBackHalfTurnMirrorsPositionButKeepsEveryDirection() {
        PortalGeometry src = sourceDoor();
        PortalGeometry dst = backToBackDoor();

        // 局部 (0.5,1,0) → 局部 (2−0.5, 1, 0)；dst 的 axisW = −X ⇒ 1.5·(−X) ⇒ 世界 x = −1.5
        assertVec(v(-1.5, 1.0, -10.0), PortalTransform.mapPosition(src, dst, v(0.5, 1, 0)),
                "背对背 180° 的位置映射");

        // R = I：视线、侧向、竖直、法向全部原样带过去
        assertVec(v(0, 0, -1), PortalTransform.rotateDirection(src, dst, v(0, 0, -1)), "视线 −Z");
        assertVec(v(1, 0, 0), PortalTransform.rotateDirection(src, dst, v(1, 0, 0)), "侧向 +X");
        assertVec(v(0, 1, 0), PortalTransform.rotateDirection(src, dst, v(0, 1, 0)), "竖直 +Y");
        assertVec(v(0, 0, 1), PortalTransform.rotateDirection(src, dst, v(0, 0, 1)), "源门法向 +Z");

        // 位置镜像必须真实发生：同一个 u=1 在两侧落在世界 x 的异号两侧，
        // 否则"背对背"退化成"平移复制"，玩家过门后会跑到门框镜像之外。
        Vector3d srcPoint = src.fromLocal(v(1.0, 1.5, 0.0));
        Vector3d dstPoint = PortalTransform.mapPosition(src, dst, srcPoint);
        assertEquals(1.0, srcPoint.x, EPS, "源侧 u=1 落在世界 x=+1");
        assertEquals(-1.0, dstPoint.x, EPS, "目标侧应落在世界 x=−1（u 按目标宽度镜像后沿 −X 展开）");
        assertEquals(1.5, dstPoint.y, EPS, "v 不参与镜像");
        assertEquals(-10.0, dstPoint.z, EPS, "落点必须在目标门平面上");
    }

    // --------------------------------------------------- 180°：同向对（绕 Y 180°）

    /**
     * 同向对 180°：R = diag(−1,1,−1)，即绕 Y 转 180°——前后互换、左右互换、上下保持。
     *
     * <p>这组数值同时是「180° 对门」最常被引用的那组期望值
     * （{@code (0.5,1,0) → (1.5,1,−10)}、{@code −Z → +Z}、{@code +X → −X}）。
     * 关键在于它对应的几何是<b>两侧基底完全相同</b>（法向都是 +Z），而不是 axisW 取反：
     * 若把 axisW 取反（法向 −Z）却期望这组值，那条断言永远不会通过。
     * 把两种配置分开写，是为了让"哪一种几何配哪一组数字"变成可执行的契约。
     */
    @Test
    void sameFacingHalfTurnRotatesAboutTheVerticalAxis() {
        PortalGeometry src = sourceDoor();
        PortalGeometry dst = sameFacingDoor();

        assertVec(v(1.5, 1.0, -10.0), PortalTransform.mapPosition(src, dst, v(0.5, 1, 0)),
                "同向 180° 的位置映射");
        assertVec(v(0, 0, 1), PortalTransform.rotateDirection(src, dst, v(0, 0, -1)),
                "视线前后互换：−Z → +Z");
        assertVec(v(-1, 0, 0), PortalTransform.rotateDirection(src, dst, v(1, 0, 0)),
                "左右互换：+X → −X");
        assertVec(v(0, 1, 0), PortalTransform.rotateDirection(src, dst, v(0, 1, 0)),
                "竖直门不翻上下：+Y → +Y（玩家不会倒立）");
    }

    // ---------------------------------------------------------------- 90° 门对

    /**
     * 90°：视线 −Z 被转成目标门法向 +X，位置映射到 (10,1,−1.5)。
     *
     * <p>这条锁的是"绕竖直轴转 90° 后，进入方向与目标门法向同向"这件事。
     * 转错方向（−90° 而非 +90°）会得到 (0,0,−1) 或 (0,0,1)，位置却仍是 (10,1,±1.5)——
     * 只看位置断言抓不到，必须同时断言方向。
     */
    @Test
    void rightAngleDoorRotatesLookOntoTheDestinationNormal() {
        PortalGeometry src = sourceDoor();
        PortalGeometry dst = rightAngleDoor();

        // 视线 −Z（穿过源门的方向）→ +X，即目标门法向：出口方向沿法向，与落点同侧
        assertVec(v(1, 0, 0), PortalTransform.rotateDirection(src, dst, v(0, 0, -1)), "视线 −Z → +X");
        // 反向自查：源门法向 +Z → −X（目标门的 axisW 方向）
        assertVec(v(-1, 0, 0), PortalTransform.rotateDirection(src, dst, v(0, 0, 1)), "源门法向 +Z → −X");
        // 竖直方向必须保持：两侧 axisH 都是 +Y，门都是竖直的
        assertVec(v(0, 1, 0), PortalTransform.rotateDirection(src, dst, v(0, 1, 0)), "竖直 +Y 保持");

        // 局部 (0.5,1,0) → (2−0.5, 1, 0)；dst 的 axisW = −Z ⇒ 世界 z = −1.5
        assertVec(v(10.0, 1.0, -1.5), PortalTransform.mapPosition(src, dst, v(0.5, 1, 0)),
                "90° 的位置映射");
    }

    // ------------------------------------------------- 放置面（点击面）的搬运

    /**
     * 玩家在源侧点到的方块面，过门后是目标侧的哪一面——三组配对各一张表。
     *
     * <p><b>为什么这条比"方向旋转对了"更强</b>：跨门放置方块时，客户端要用源侧的点击面
     * 推出目标侧的贴面，服务端要独立复核。两边对不上就表现为"过门后放到了方块的另一侧"
     * 或"放置方向反了"，而几何上完全合法、日志里没有任何痕迹。逐面写死是最省事的判据。
     *
     * <p>表的读法：源侧点击面法向 → 目标侧应当看到的贴面法向。
     * <ul>
     *   <li>90°：+X→+Z、+Z→−X（两个水平面互相交换并换号），±Y 不动；</li>
     *   <li>同向 180°：+X→−X、+Z→−Z（水平面全部翻到反面），±Y 不动；</li>
     *   <li>背对背 180°：六个面全部原样（R = I）。</li>
     * </ul>
     */
    @Test
    void placementFaceMapsOntoTheRotatedFace() {
        assertFaceTable(sourceDoor(), rightAngleDoor(), new Vector3d[]{
                v(0, 0, 1), v(0, 0, -1), v(0, 1, 0), v(0, -1, 0), v(-1, 0, 0), v(1, 0, 0)
        }, "90° 门");

        assertFaceTable(sourceDoor(), sameFacingDoor(), new Vector3d[]{
                v(-1, 0, 0), v(1, 0, 0), v(0, 1, 0), v(0, -1, 0), v(0, 0, -1), v(0, 0, 1)
        }, "同向 180° 门");

        assertFaceTable(sourceDoor(), backToBackDoor(), FACES.clone(), "背对背 180° 门");
    }

    private static void assertFaceTable(PortalGeometry src, PortalGeometry dst, Vector3d[] expected, String label) {
        for (int i = 0; i < FACES.length; i++) {
            assertVec(expected[i], PortalTransform.rotateDirection(src, dst, FACES[i]),
                    label + "：面 " + FACES[i] + " 应映射到 " + expected[i]);
        }
    }

    /**
     * 六个面经旋转后仍是单位、轴对齐、且两两不同（一个朝向置换）。
     *
     * <p>为什么需要这条而不仅是逐面表：逐面表只证明"这六个数对"，而"结果仍是一个合法的
     * 轴对齐朝向"是更基本的性质——一旦 R 里混进了斜分量（比如把 90° 的轴取错成斜轴，
     * 或把四元数归一化漏掉），面法向会变成非轴对齐向量，方块朝向就会随机化，
     * 而逐面表在浮点容差下可能仍然"通过"几个面。
     */
    @Test
    void rotatedFacesStayUnitAxisAlignedAndDistinct() {
        assertFacePermutation(sourceDoor(), rightAngleDoor(), "90° 门");
        assertFacePermutation(sourceDoor(), sameFacingDoor(), "同向 180° 门");
        assertFacePermutation(sourceDoor(), backToBackDoor(), "背对背 180° 门");
    }

    private static void assertFacePermutation(PortalGeometry src, PortalGeometry dst, String label) {
        Vector3d[] images = new Vector3d[FACES.length];
        for (int i = 0; i < FACES.length; i++) {
            Vector3d mapped = PortalTransform.rotateDirection(src, dst, FACES[i]);
            images[i] = mapped;
            assertEquals(1.0, mapped.length(), EPS, label + "：面 " + FACES[i] + " 旋转后应仍是单位向量");

            int axisAligned = 0;
            for (int axis = 0; axis < 3; axis++) {
                double component = axis == 0 ? mapped.x : axis == 1 ? mapped.y : mapped.z;
                if (Math.abs(Math.abs(component) - 1.0) <= EPS) {
                    axisAligned++;
                } else {
                    assertEquals(0.0, component, EPS,
                            label + "：面 " + FACES[i] + " 旋转后必须轴对齐，实际 " + mapped);
                }
            }
            assertEquals(1, axisAligned, label + "：面 " + FACES[i] + " 旋转后应恰好有一个 ±1 分量");
        }
        // 双射：六个面必须映射到六个不同的面（否则朝向被压扁，两个面撞到同一方向）
        for (int i = 0; i < images.length; i++) {
            for (int j = i + 1; j < images.length; j++) {
                assertTrue(images[i].distance(images[j]) > 0.5,
                        label + "：面 " + FACES[i] + " 与 " + FACES[j] + " 映射到了同一方向 " + images[i]);
            }
        }
    }

    /**
     * 面法向与自身旋转结果的点积符号，取决于门对是"转了 90°"还是"转了 180°"。
     *
     * <p>这条断言的作用是<b>防止有人把"点积恒为正"当成不变量</b>：
     * <ul>
     *   <li>背对背 180°（R = I）：六个面点积恒为 +1——只有这一种配对满足"全部为正"；</li>
     *   <li>90°：四个水平面点积恰为 0（+X→+Z 是正交），两个竖直面为 +1，因此只能断言<b>非负</b>；</li>
     *   <li>同向 180°：±X/±Z 翻到反面，点积 −1（面真的朝向反了），±Y 为 +1。</li>
     * </ul>
     * <p>把三种符号写死，等于把"过门后玩家看到的是同一个面还是反面"钉成事实；
     * 如果哪天有人把 {@code w − u} 改成 {@code u}（镜像反射），180° 那两组的符号会整体翻转。
     */
    @Test
    void faceDotProductWithItsOwnImageDependsOnThePairing() {
        for (Vector3d face : FACES) {
            assertEquals(1.0, face.dot(PortalTransform.rotateDirection(sourceDoor(), backToBackDoor(), face)),
                    EPS, "背对背 180°：面 " + face + " 与自身旋转结果应同向（点积 +1）");
        }

        // 90°：水平面转 90° 后正交（0），竖直面保持（+1）
        assertEquals(0.0, v(1, 0, 0).dot(PortalTransform.rotateDirection(sourceDoor(), rightAngleDoor(), v(1, 0, 0))),
                EPS, "90°：+X 应转到 +Z，与 +X 正交");
        assertEquals(0.0, v(0, 0, 1).dot(PortalTransform.rotateDirection(sourceDoor(), rightAngleDoor(), v(0, 0, 1))),
                EPS, "90°：+Z 应转到 −X，与 +Z 正交");
        assertEquals(1.0, v(0, 1, 0).dot(PortalTransform.rotateDirection(sourceDoor(), rightAngleDoor(), v(0, 1, 0))),
                EPS, "90°：竖直面 +Y 保持");

        // 同向 180°：水平面全部翻到反面（−1），竖直面保持（+1）
        assertEquals(-1.0, v(1, 0, 0).dot(PortalTransform.rotateDirection(sourceDoor(), sameFacingDoor(), v(1, 0, 0))),
                EPS, "同向 180°：+X 应翻到 −X");
        assertEquals(-1.0, v(0, 0, 1).dot(PortalTransform.rotateDirection(sourceDoor(), sameFacingDoor(), v(0, 0, 1))),
                EPS, "同向 180°：+Z 应翻到 −Z");
        assertEquals(1.0, v(0, 1, 0).dot(PortalTransform.rotateDirection(sourceDoor(), sameFacingDoor(), v(0, 1, 0))),
                EPS, "同向 180°：竖直面 +Y 保持");
    }

    // ------------------------------------------------------- 穿门射线端到端

    /**
     * 从源门前方射入：出口点必须落在目标门<b>平面</b>上，且在目标门矩形<b>之内</b>。
     *
     * <p>为什么这条是端到端的判据：{@code mapPosition} 单测只看"某个点被搬到哪"，
     * 而 {@code CrossPortalRay.find} 还要经过"平面求交 + 矩形判定 + 归一化推进"三步。
     * 只要其中一步用了未归一化的 look，或把 {@code entryPoint} 用原始 look 推进，
     * 出口点就会飘离目标平面——此时门内交互的目标格会算到墙里，表现为"点门内方块没反应"。
     * 因此这里同时断言：signedDistance ≈ 0（在平面上）、u/v 落在门框内、方向已归一化。
     */
    @Test
    void rayThroughTheDoorLandsOnTheDestinationPlane() {
        PortalGeometry src = sourceDoor();
        PortalGeometry dst = rightAngleDoor();
        PortalLink link = linkBetween(src, dst);

        // 眼睛在 (1,1.5,5) 看向 −Z：与源门平面交于 (1,1.5,0)，u=1∈[0,2]、v=1.5∈[0,3]
        Optional<CrossPortalRay.Hit> maybe = CrossPortalRay.find(link, true, src, dst,
                v(1, 1.5, 5), v(0, 0, -1), 8.0);
        assertTrue(maybe.isPresent(), "视线穿过源门矩形，必须命中");

        CrossPortalRay.Hit hit = maybe.get();
        Vector3d exit = hit.exitPoint();

        // 出口点必须在目标门平面上（零厚度薄片：任何沿法向的偏移都说明映射多加了平移）
        assertEquals(0.0, dst.signedDistance(exit), EPS,
                "出口点必须落在目标门平面上，实际 signedDistance=" + dst.signedDistance(exit));

        // 换算到目标门局部：u∈[0,width]、v∈[0,height]，并且 u 是按目标宽度镜像过的 2−1=1
        Vector3d dstLocal = dst.toLocal(exit);
        assertTrue(dstLocal.x >= -EPS && dstLocal.x <= dst.width() + EPS,
                "u 越界：" + dstLocal.x + " 不在 [0," + dst.width() + "]");
        assertTrue(dstLocal.y >= -EPS && dstLocal.y <= dst.height() + EPS,
                "v 越界：" + dstLocal.y + " 不在 [0," + dst.height() + "]");
        assertTrue(dst.containsLocal(dstLocal.x, dstLocal.y), "出口点必须仍在目标门框内");
        assertEquals(1.0, dstLocal.x, EPS, "源侧 u=1 应镜像到目标侧 2−1=1");
        assertEquals(1.5, dstLocal.y, EPS, "v 不参与镜像");
        assertEquals(0.0, dstLocal.z, EPS, "d=0 进则 d=0 出（落点严格在平面上）");

        // 出口方向：已归一化的 R·look，90° 门对下为 +X
        assertVec(v(1, 0, 0), hit.exitDirection(), "出口方向");
        assertEquals(1.0, hit.exitDirection().length(), EPS, "出口方向必须已归一化");
    }

    /**
     * 180° 背对背门对的穿门射线：位置被镜像、方向不变，两者同时成立才算对。
     *
     * <p>与 90° 用例形成对照：那里"方向变了、位置也变了"，这里"位置变了、方向没变"。
     * 只看其中一项，都会漏掉"R 与 mapPosition 不是同一个变换"这类错。
     */
    @Test
    void rayThroughBackToBackDoorMirrorsPositionWithoutTurningTheLook() {
        PortalGeometry src = sourceDoor();
        PortalGeometry dst = backToBackDoor();
        PortalLink link = linkBetween(src, dst);

        Optional<CrossPortalRay.Hit> maybe = CrossPortalRay.find(link, true, src, dst,
                v(1, 1.5, 5), v(0, 0, -1), 8.0);
        assertTrue(maybe.isPresent(), "视线穿过源门矩形，必须命中");
        CrossPortalRay.Hit hit = maybe.get();

        assertEquals(0.0, dst.signedDistance(hit.exitPoint()), EPS, "出口点必须落在目标门平面上");
        assertVec(v(-1.0, 1.5, -10.0), hit.exitPoint(), "出口点世界坐标");
        assertVec(v(0, 0, -1), hit.exitDirection(), "背对背时视线方向不变");
        Vector3d dstLocal = dst.toLocal(hit.exitPoint());
        assertTrue(dst.containsLocal(dstLocal.x, dstLocal.y), "出口点必须仍在目标门框内");
    }

    // ------------------------------------------- 90° 门下剩余触及距离不变

    /**
     * {@code remainingReach = maxReach − entryDistance}，且入口距离就是眼睛到门面的<b>世界距离</b>。
     *
     * <p>为什么重要：穿门交互被门切成两段，{@code remainingReach} 是第二段的预算。
     * 若把"总距离"和"单段上限"混在一起，就会出现"在门这边 4.4 格、过门后还能再够 4.4 格"，
     * 玩家能隔门挖到 8.8 格外的方块。这里用两个不同的入眼距离各断言一次，
     * 证明它不是常数而是"真的扣掉了第一段"。
     *
     * <p>另一半断言是<b>刚体变换保距</b>：mapPosition 不改两点间距，所以出口侧的距离度量
     * 与入口侧一致——这正是"剩余额度"能原样带过门的数学依据。
     */
    @Test
    void remainingReachIsMaxReachMinusTheEntryDistance() {
        PortalGeometry src = sourceDoor();
        PortalGeometry dst = rightAngleDoor();
        PortalLink link = linkBetween(src, dst);
        double maxReach = 8.0;

        for (double eyeZ : new double[]{5.0, 2.0}) {
            Optional<CrossPortalRay.Hit> maybe = CrossPortalRay.find(link, true, src, dst,
                    v(1, 1.5, eyeZ), v(0, 0, -1), maxReach);
            assertTrue(maybe.isPresent(), "eyeZ=" + eyeZ + " 时必须命中");
            CrossPortalRay.Hit hit = maybe.get();

            assertEquals(eyeZ, hit.entryDistance(), EPS, "入口距离 = 眼睛到门面的世界距离");
            assertEquals(hit.entryDistance(), v(1, 1.5, eyeZ).distance(hit.entryPoint()), EPS,
                    "entryDistance 必须等于眼睛到入口点的欧氏距离（t 是世界单位）");
            assertEquals(maxReach - hit.entryDistance(), hit.remainingReach(), EPS,
                    "剩余额度必须是 maxReach 减去第一段");
            assertEquals(maxReach - eyeZ, hit.remainingReach(), EPS, "eyeZ=" + eyeZ + " 的剩余额度");
        }

        // 刚体保距：两点在源侧与目标侧的间距相同（镜像也不改距离，所以这条只锁"等距"）
        Vector3d p = v(0.4, 0.6, 1.2);
        Vector3d q = v(1.6, 2.4, -0.9);
        assertEquals(p.distance(q),
                PortalTransform.mapPosition(src, dst, p).distance(PortalTransform.mapPosition(src, dst, q)),
                EPS, "刚体变换必须保持两点间距");
    }

    // --------------------------------------------------------- 不等宽门对

    /**
     * 源宽 2、目标宽 4：{@code u} 用<b>目标</b>宽度镜像，0.5 → 3.5。
     *
     * <p>为什么这条不能省：{@code width − u} 里的 width 一旦误用源门宽度（2−0.5=1.5），
     * 落点会整体偏 2 格——玩家过门后贴着门框一侧，碰撞箱嵌进门柱被挤出门外，
     * 表现为"过门就被弹回"。而几何上仍然是合法刚体，不会抛异常。
     */
    @Test
    void unequalWidthsMirrorUByTheDestinationWidth() {
        PortalGeometry src = sourceDoor();
        PortalGeometry dst = widerDoor();

        Vector3d mapped = PortalTransform.mapPosition(src, dst, src.fromLocal(v(0.5, 1.0, 0.0)));
        Vector3d dstLocal = dst.toLocal(mapped);
        assertEquals(3.5, dstLocal.x, EPS, "u 必须按目标宽度镜像：4 − 0.5");
        assertEquals(1.0, dstLocal.y, EPS, "v 不参与镜像");
        assertEquals(0.0, dstLocal.z, EPS, "d=0 进则 d=0 出");
        assertEquals(23.5, mapped.x, EPS, "世界坐标：目标门原点 20 + 3.5（axisW = +X）");
        assertTrue(dst.containsLocal(dstLocal.x, dstLocal.y), "落点必须仍在目标门框内");
    }

    /**
     * 不等宽门对的往返<b>不是</b>恒等：u 每次漂移 {@code srcWidth − dstWidth}。
     *
     * <p>这是当前约定的直接后果（镜像用目标宽度），不是浮点误差：源宽 2、目标宽 4 时
     * 0.5 → 3.5 → 2−3.5 = −1.5，漂移 −2。把它写成断言而不是"大概没问题"，
     * 是因为连续穿越会累积漂移，而累积到门框外就会表现为"过几次门就被卡在门柱里"。
     * 等宽门（width 相同）才满足对合，这一点由既有 {@code PortalTransformRotationTest} 覆盖。
     */
    @Test
    void unequalWidthsRoundTripDriftsByTheWidthDifference() {
        PortalGeometry src = sourceDoor();
        PortalGeometry dst = widerDoor();

        Vector3d there = PortalTransform.mapPosition(src, dst, src.fromLocal(v(0.5, 1.0, 0.0)));
        Vector3d backLocal = src.toLocal(PortalTransform.mapPosition(dst, src, there));

        assertEquals(-1.5, backLocal.x, EPS, "往返后 u = 0.5 + (2 − 4)");
        assertEquals(0.5 + (src.width() - dst.width()), backLocal.x, EPS,
                "漂移量必须恰好是 srcWidth − dstWidth");
        assertEquals(1.0, backLocal.y, EPS, "漂移只发生在 u 上，v 回到原值");
        assertEquals(0.0, backLocal.z, EPS, "漂移只发生在 u 上，d 回到原值");
    }

    // ------------------------------------------------------------- 刚体性

    /**
     * 90° 与 180° 门对的 R 必须是<b>真旋转</b>：det = +1（不是镜像）、四元数单位长度、三列正交归一。
     *
     * <p>为什么必须显式断言 det 而不是只查"长度保持"：镜像反射同样保持长度、同样把基向量
     * 变成单位正交向量组，唯一区别就是 det = −1。若 {@code width − u} 被省成 {@code u}，
     * 位置映射变成反射，玩家过门后左右手互换（贴图里的文字反了），而等距断言全部照常通过。
     * 渲染侧用 {@code rotationBetween} 驱动虚拟相机，det = −1 的四元数根本不存在——
     * 它会被归一化成某个完全不同的旋转，门内画面开始朝反方向漂。
     */
    @Test
    void rotationDeterminantIsPlusOneForRightAngleAndHalfTurnPairs() {
        assertProperRotation(sourceDoor(), backToBackDoor(), "背对背 180°");
        assertProperRotation(sourceDoor(), sameFacingDoor(), "同向 180°");
        assertProperRotation(sourceDoor(), rightAngleDoor(), "90°");
        assertProperRotation(sourceDoor(), widerDoor(), "不等宽同向");
    }

    private static void assertProperRotation(PortalGeometry src, PortalGeometry dst, String label) {
        Quaterniond q = PortalTransform.rotationBetween(src, dst);
        assertEquals(1.0, q.lengthSquared(), EPS, label + "：四元数应为单位长度");

        // det 必须严格为 +1（不是 −1）：镜像会把 det 变成 −1，而等距断言抓不到
        assertEquals(1.0, new Matrix3d().rotation(q).determinant(), EPS,
                label + "：必须是刚体旋转（det=+1），不能是镜像");

        Vector3d c0 = q.transform(v(1, 0, 0));
        Vector3d c1 = q.transform(v(0, 1, 0));
        Vector3d c2 = q.transform(v(0, 0, 1));
        assertEquals(1.0, c0.length(), EPS, label + "：列 0 单位长度");
        assertEquals(1.0, c1.length(), EPS, label + "：列 1 单位长度");
        assertEquals(1.0, c2.length(), EPS, label + "：列 2 单位长度");
        assertEquals(0.0, c0.dot(c1), EPS, label + "：列 0 ⟂ 列 1");
        assertEquals(0.0, c0.dot(c2), EPS, label + "：列 0 ⟂ 列 2");
        assertEquals(0.0, c1.dot(c2), EPS, label + "：列 1 ⟂ 列 2");
    }

    /**
     * {@code mapPosition} 必须<b>就是</b> {@code rotationBetween} 对应的那个刚体变换：
     * 存在与 {@code p} 无关的平移 {@code t}，使 {@code mapPosition(p) = R·p + t}。
     *
     * <p>既有测试已对 0°/45°/垂直/不等宽四类门对钉过这条；本类补 90° 与两种 180° 配置，
     * 因为 180° 背对背是唯一 R = I 的情形——此时若实现把平移项漏掉（只做旋转），
     * "位置对、朝向反"退化成"朝向对、位置错"，同样必须被抓住。
     */
    @Test
    void mapPositionIsTheSameRigidTransformAsRotationBetween() {
        assertSameRigidTransform(sourceDoor(), backToBackDoor());
        assertSameRigidTransform(sourceDoor(), sameFacingDoor());
        assertSameRigidTransform(sourceDoor(), rightAngleDoor());
    }

    private static void assertSameRigidTransform(PortalGeometry src, PortalGeometry dst) {
        Quaterniond r = PortalTransform.rotationBetween(src, dst);
        Vector3d reference = v(0.3, 1.1, 2.2);
        // 平移量只能从一次映射反解，然后必须对所有 p 都成立——t 与 p 无关才是刚体
        Vector3d translation = new Vector3d(PortalTransform.mapPosition(src, dst, reference))
                .sub(r.transform(new Vector3d(reference)));
        for (double x = -3.0; x <= 3.01; x += 1.5) {
            for (double y = -1.0; y <= 3.01; y += 2.0) {
                for (double z = -6.0; z <= 6.01; z += 3.0) {
                    Vector3d p = v(x, y, z);
                    Vector3d expected = r.transform(new Vector3d(p)).add(translation);
                    assertEquals(0.0, expected.distance(PortalTransform.mapPosition(src, dst, p)), EPS,
                            "mapPosition 必须等于 R·p + t（t 与 p 无关）; p=" + p);
                }
            }
        }
    }
}

package com.aeroportal.portal;

import org.joml.Matrix3d;
import org.joml.Quaterniond;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 两侧门尺寸不同、以及两侧门互相垂直时的映射。
 *
 * <p>断言分两层：一层是 {@code mapPosition} 的纯向量语义（局部坐标怎么变、往返是否回到原处、
 * 距离是否保持），另一层是 {@code rotationBetween} 的<b>刚体性</b>——行列式为 +1（不是镜像）、
 * 三个基向量正交归一、四元数单位长度。
 *
 * <p><b>没有在此断言的部分</b>：方向基底的逐轴映射（{@code W→-W′}、{@code H→H′}、{@code N→-N′}）。
 * 现有的轴对齐用例无法区分"基底是按行还是按列装进 {@code Matrix3d}"——单位门两侧都是对角阵，
 * 转置是空操作；而 {@code rotationBetween} 用 9 参构造按列主序写入基底分量，一旦两侧基底不再
 * 互为对角（45° 偏航、互相垂直），它与 {@code mapPosition} 的线性部分就可能不一致。要锁死这条
 * 契约必须先在真实构建里跑一次，否则容易把错误行为当成约定固化下来。
 */
class PortalTransformRotationTest {

    @Test
    void verticalAndHorizontalDoorPairingsMapEveryBasisAndInvert() {
        PortalGeometry wall = new PortalGeometry(new Vector3d(3, 70, -4),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        PortalGeometry floor = new PortalGeometry(new Vector3d(20, 64, 5),
                new Vector3d(1, 0, 0), new Vector3d(0, 0, 1), 2, 3);
        PortalGeometry ceiling = new PortalGeometry(new Vector3d(-7, 80, 9),
                new Vector3d(-1, 0, 0), new Vector3d(0, 0, 1), 2, 3);
        assertBasisMapping(wall, floor, "wall-to-floor");
        assertBasisMapping(floor, wall, "floor-to-wall");
        assertBasisMapping(wall, ceiling, "wall-to-ceiling");
        assertBasisMapping(ceiling, wall, "ceiling-to-wall");
        assertBasisMapping(floor, ceiling, "floor-to-ceiling");
        assertBasisMapping(ceiling, floor, "ceiling-to-floor");
        assertRigid(wall, floor);
        assertRigid(wall, ceiling);
        assertRigid(floor, ceiling);
    }

    /**
     * 决定性断言：{@code rotationBetween(src, dst)} 必须把 src 的基底映射成
     * W→-W′、H→H′、N→-N′（这正是 {@code mapPosition} 线性部分要求的）。
     *
     * <p>轴对齐门两侧基底都是对角阵，转置是空操作，所以只有非对角配对（45° 偏航、
     * 互相垂直）才能区分"R = D·Sᵀ"与"R = Dᵀ·S"这两种写法。
     */
    @Test
    void rotationMapsSourceBasisOntoDeclaredTargetBasis() {
        assertBasisMapping(unit(), yaw45Dst(), "45° 偏航门");
        assertBasisMapping(unit(), perpendicularDst(), "互相垂直门");
        assertBasisMapping(unit(), wideDst(), "等宽同向门（对照）");
    }

    private static void assertBasisMapping(PortalGeometry src, PortalGeometry dst, String label) {
        Quaterniond r = PortalTransform.rotationBetween(src, dst);

        Vector3d w = r.transform(new Vector3d(src.axisW()));
        assertEquals(-1.0, w.dot(dst.axisW()), 1e-9, label + ": W 必须映射到 -W'");
        assertEquals(0.0, w.dot(dst.axisH()), 1e-9, label + ": W 不应有 H' 分量");
        assertEquals(0.0, w.dot(dst.normal()), 1e-9, label + ": W 不应有 N' 分量");

        Vector3d h = r.transform(new Vector3d(src.axisH()));
        assertEquals(1.0, h.dot(dst.axisH()), 1e-9, label + ": H 必须映射到 +H'");

        Vector3d n = r.transform(new Vector3d(src.normal()));
        assertEquals(-1.0, n.dot(dst.normal()), 1e-9, label + ": N 必须映射到 -N'");
    }

    private static final double S45 = Math.sqrt(0.5);

    /** 2×3 单位门，法向 +Z。 */
    private static PortalGeometry unit() {
        return new PortalGeometry(new Vector3d(), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
    }

    /** 比 A 宽一倍的目标门：宽 4 高 3，法向 +Z，位于 (20,0,0)。 */
    private static PortalGeometry wideDst() {
        return new PortalGeometry(new Vector3d(20, 0, 0), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 4, 3);
    }

    /** 与 A 垂直：法向 +X（axisW = -Z、axisH = +Y），同样 2×3。 */
    private static PortalGeometry perpendicularDst() {
        return new PortalGeometry(new Vector3d(10, 5, 0), new Vector3d(0, 0, -1), new Vector3d(0, 1, 0), 2, 3);
    }

    /** 与 A 同规格但整体偏航 45°，位于 (10,4,-3)。 */
    private static PortalGeometry yaw45Dst() {
        return new PortalGeometry(new Vector3d(10, 4, -3),
                new Vector3d(S45, 0, -S45), new Vector3d(0, 1, 0), 2, 3);
    }

    // ------------------------------------------------- 尺寸不同（宽 2 → 宽 4）

    @Test
    void unequalWidthsMirrorUByDestinationWidth() {
        PortalGeometry a = unit();
        PortalGeometry b = wideDst();

        // 源门局部 (u=0.25, v=1.0, d=0.5)
        Vector3d srcLocal = new Vector3d(0.25, 1.0, 0.5);
        Vector3d world = a.fromLocal(srcLocal);
        Vector3d dstLocal = b.toLocal(PortalTransform.mapPosition(a, b, world));

        // u 用的是<b>目标门</b>的宽度：u′ = dst.width - u = 4 - 0.25
        assertEquals(3.75, dstLocal.x, 1e-9);
        // v 不参与镜像
        assertEquals(1.0, dstLocal.y, 1e-9);
        // d 取反：从 A 的正面（d>0）进，落在 B 的背面（d<0），随后沿 B 的法向前行
        assertEquals(-0.5, dstLocal.z, 1e-9);
    }

    @Test
    void unequalWidthsMapEdgesOntoOppositeEdges() {
        PortalGeometry a = unit();
        PortalGeometry b = wideDst();

        // u=0 落到目标门的 u′=4（另一侧边缘）；u=2 落到 u′=2
        for (double u : new double[] {0.0, 0.5, 1.0, 1.75, 2.0}) {
            Vector3d dstLocal = b.toLocal(PortalTransform.mapPosition(a, b, a.fromLocal(new Vector3d(u, 1.5, 0))));
            assertEquals(b.width() - u, dstLocal.x, 1e-9, "u=" + u + " 应映射到 dst.width - u");
            assertEquals(1.5, dstLocal.y, 1e-9);
            // 落点必须仍然在目标门的矩形里：镜像没有把实体甩到门框外
            assertTrue(b.containsLocal(dstLocal.x, dstLocal.y), "u=" + u + " 的落点落在目标门框外");
        }
    }

    @Test
    void unequalWidthsRoundTripShiftsByWidthDifference() {
        PortalGeometry a = unit();
        PortalGeometry b = wideDst();

        Vector3d srcLocal = new Vector3d(0.25, 1.0, 0.5);
        Vector3d there = PortalTransform.mapPosition(a, b, a.fromLocal(srcLocal));
        Vector3d backLocal = a.toLocal(PortalTransform.mapPosition(b, a, there));

        // u 按"目标宽度"取镜像 ⇒ A→B→A 不是恒等，而是沿 axisW 平移 srcWidth - dstWidth = -2。
        // 只有等宽门才满足对合；尺寸不同的门连续穿越会累积漂移，这是当前 u 约定的直接后果。
        assertEquals(-1.75, backLocal.x, 1e-9);
        assertEquals(srcLocal.x + (a.width() - b.width()), backLocal.x, 1e-9);
        // v 与 d 仍能回到原值，漂移只发生在 u 上
        assertEquals(1.0, backLocal.y, 1e-9);
        assertEquals(0.5, backLocal.z, 1e-9);
    }

    // --------------------------------------------- 互相垂直（A 朝 +Z，B 朝 +X）

    @Test
    void perpendicularPortalsRoundTripIsIdentity() {
        PortalGeometry a = unit();
        PortalGeometry b = perpendicularDst();

        // 等宽门：局部 u 镜像两次即复原，所以往返必须回到原位
        Vector3d[] points = {
                new Vector3d(0.5, 1.2, 0.7),
                new Vector3d(1.9, 0.1, -3.0),
                new Vector3d(0.0, 3.0, 0.0)
        };
        for (Vector3d p : points) {
            Vector3d there = PortalTransform.mapPosition(a, b, p);
            Vector3d back = PortalTransform.mapPosition(b, a, there);
            assertEquals(0.0, back.distance(p), 1e-9, "垂直门往返应回到原位: " + p);
        }
    }

    @Test
    void perpendicularPortalsMapLocalCoordinates() {
        PortalGeometry a = unit();
        PortalGeometry b = perpendicularDst();

        Vector3d srcLocal = new Vector3d(0.5, 1.5, 0.8);
        Vector3d world = a.fromLocal(srcLocal);
        assertEquals(0.5, world.x, 1e-12);
        assertEquals(1.5, world.y, 1e-12);
        assertEquals(0.8, world.z, 1e-12);

        Vector3d mapped = PortalTransform.mapPosition(a, b, world);

        // 落点换算到 B 的局部坐标：u′=2-0.5, v′=1.5, d′=-0.8
        Vector3d dstLocal = b.toLocal(mapped);
        assertEquals(1.5, dstLocal.x, 1e-9);
        assertEquals(1.5, dstLocal.y, 1e-9);
        assertEquals(-0.8, dstLocal.z, 1e-9);

        // 世界坐标的期望值：B 的 axisW=-Z、axisH=+Y、法向=+X
        // origin(10,5,0) + 1.5·(0,0,-1) + 1.5·(0,1,0) + (-0.8)·(1,0,0)
        assertEquals(9.2, mapped.x, 1e-9);
        assertEquals(6.5, mapped.y, 1e-9);
        assertEquals(-1.5, mapped.z, 1e-9);
    }

    @Test
    void perpendicularPortalsPreserveDistance() {
        PortalGeometry a = unit();
        PortalGeometry b = perpendicularDst();

        Vector3d p = new Vector3d(0.3, 0.6, 1.4);
        Vector3d q = new Vector3d(1.8, 2.4, -0.9);

        Vector3d mp = PortalTransform.mapPosition(a, b, p);
        Vector3d mq = PortalTransform.mapPosition(a, b, q);

        // 刚体变换不改变两点间距（镜像也不改变，所以这条只锁"等距"，不锁方向）
        assertEquals(p.distance(q), mp.distance(mq), 1e-9);
    }

    @Test
    void perpendicularPortalsKeepUpVectorAndStayRigid() {
        PortalGeometry a = unit();
        PortalGeometry b = perpendicularDst();

        // 两扇门都是竖直的（axisH = +Y 完全相同），所以姿态映射必须保持"上"方向不变。
        // 这条与门是朝 +Z 还是 +X 无关，是语义上必然成立的。
        Vector3d up = PortalTransform.rotateDirection(a, b, new Vector3d(0, 1, 0));
        assertEquals(0.0, up.x, 1e-9);
        assertEquals(1.0, up.y, 1e-9);
        assertEquals(0.0, up.z, 1e-9);

        assertRigid(a, b);
    }

    // ------------------------------------------------ 旋转 45° 的两侧门往返

    @Test
    void yaw45PairRoundTripIsIdentity() {
        PortalGeometry a = unit();
        PortalGeometry b = yaw45Dst();

        Vector3d[] points = {
                new Vector3d(1.0, 2.0, -3.0),
                new Vector3d(0.2, 0.2, 0.2),
                new Vector3d(1.9, 2.9, 5.0)
        };
        for (Vector3d p : points) {
            Vector3d there = PortalTransform.mapPosition(a, b, p);
            Vector3d back = PortalTransform.mapPosition(b, a, there);
            assertEquals(0.0, back.distance(p), 1e-9, "45° 门往返应回到原位: " + p);
        }
    }

    @Test
    void yaw45PairKeepsUpVectorAndStayRigid() {
        PortalGeometry a = unit();
        PortalGeometry b = yaw45Dst();

        Vector3d up = PortalTransform.rotateDirection(a, b, new Vector3d(0, 1, 0));
        assertEquals(0.0, up.x, 1e-9);
        assertEquals(1.0, up.y, 1e-9);
        assertEquals(0.0, up.z, 1e-9);

        assertRigid(a, b);
    }

    @Test
    void lookAnglesMapByTheSameRotationForHorizontalPairsAndKeepYawAtVerticalPole() {
        PortalGeometry wall = new PortalGeometry(new Vector3d(), new Vector3d(1, 0, 0),
                new Vector3d(0, 1, 0), 2, 3);
        PortalGeometry floor = new PortalGeometry(new Vector3d(10, 64, 0), new Vector3d(1, 0, 0),
                new Vector3d(0, 0, 1), 2, 3);
        PortalTransform.YawPitch straightThrough = PortalTransform.mapYawPitch(wall, floor, 0.0F, 0.0F, 27.0F);
        assertEquals(-90.0F, straightThrough.pitch(), 1.0e-4F, "wall-forward +Z maps to floor-normal upward +Y");
        assertEquals(27.0F, straightThrough.yaw(), 1.0e-4F, "yaw is underdetermined at the vertical pole and must stay stable");

        PortalTransform.YawPitch incoming = new PortalTransform.YawPitch(38.0F, 31.0F);
        PortalTransform.YawPitch mapped = PortalTransform.mapYawPitch(wall, floor,
                incoming.yaw(), incoming.pitch(), incoming.yaw());
        Vector3d expected = PortalTransform.rotateDirection(wall, floor, look(incoming.yaw(), incoming.pitch()));
        Vector3d actual = look(mapped.yaw(), mapped.pitch());
        assertEquals(0.0, expected.distance(actual), 1.0e-6, "mapped yaw/pitch must reconstruct rotated look");
        PortalTransform.YawPitch restored = PortalTransform.mapYawPitch(floor, wall,
                mapped.yaw(), mapped.pitch(), mapped.yaw());
        assertEquals(0.0, look(incoming.yaw(), incoming.pitch()).distance(look(restored.yaw(), restored.pitch())), 1.0e-6);
    }

    /**
     * 竖直门对的 yaw 数值契约。
     *
     * <p>这是此前唯一的测试盲区：竖直门对之间只有位置往返 / 等距 / det=+1 断言，
     * 而这三条对"多转 180°"零区分力（任何旋转都满足）。这里直接断言<b>角度数值</b>，
     * 不满足于"映射后的 look 向量一致"——后者对 yaw 的等价类（±360）无约束力。
     *
     * <p>契约（{@code R} 的基底映射 W→-W′、H→H′、N→-N′ 的直接后果）：
     * <ul>
     *   <li><b>同向门对</b>（{@code N_dst == N_src}）：R 退化为绕 axisH 的 180°，出射 yaw = 入射 yaw + 180°；</li>
     *   <li><b>面对面门对</b>（{@code N_dst == -N_src}）：R 为恒等，出射 yaw 与入射 yaw 相同。</li>
     * </ul>
     */
    @Test
    void verticalPortalPairFlipsYawBy180ForSameNormalAndKeepsItForFacingNormals() {
        PortalGeometry src = new PortalGeometry(new Vector3d(), new Vector3d(1, 0, 0),
                new Vector3d(0, 1, 0), 2, 3);
        PortalGeometry sameNormal = new PortalGeometry(new Vector3d(20, 0, 0), new Vector3d(1, 0, 0),
                new Vector3d(0, 1, 0), 2, 3);
        // 面对面：axisW 取反后 normal = (-1,0,0)×(0,1,0) = (0,0,-1) = -N_src
        PortalGeometry facingNormal = new PortalGeometry(new Vector3d(0, 0, 20), new Vector3d(-1, 0, 0),
                new Vector3d(0, 1, 0), 2, 3);

        assertEquals(0.0, sameNormal.normal().dot(src.normal()) - 1.0, 1e-9, "同向门对的法向必须相同");
        assertEquals(0.0, facingNormal.normal().dot(src.normal()) + 1.0, 1e-9, "面对面门对的法向必须相反");

        for (float yaw : new float[]{0.0F, 30.0F, 90.0F, -135.0F, 179.0F}) {
            for (float pitch : new float[]{-60.0F, 0.0F, 60.0F}) {
                PortalTransform.YawPitch same = PortalTransform.mapYawPitch(src, sameNormal, yaw, pitch, yaw);
                assertEquals(0.0, wrapDegrees(same.yaw() - (yaw + 180.0F)), 1.0e-3,
                        "同向竖直门对必须转 180°; yaw=" + yaw + " pitch=" + pitch);
                assertEquals(pitch, same.pitch(), 1.0e-3, "同向竖直门对不应改变 pitch");

                PortalTransform.YawPitch facing = PortalTransform.mapYawPitch(src, facingNormal, yaw, pitch, yaw);
                assertEquals(0.0, wrapDegrees(facing.yaw() - yaw), 1.0e-3,
                        "面对面竖直门对必须保持 yaw; yaw=" + yaw + " pitch=" + pitch);
                assertEquals(pitch, facing.pitch(), 1.0e-3, "面对面竖直门对不应改变 pitch");

                // 数值契约之外再锁一条向量契约：yaw/pitch 反解出来的方向必须等于 R·look。
                Vector3d expectedSame = PortalTransform.rotateDirection(src, sameNormal,
                        PortalTransform.lookVector(yaw, pitch));
                assertEquals(0.0, expectedSame.distance(PortalTransform.lookVector(same.yaw(), same.pitch())), 1.0e-6);
                Vector3d expectedFacing = PortalTransform.rotateDirection(src, facingNormal,
                        PortalTransform.lookVector(yaw, pitch));
                assertEquals(0.0, expectedFacing.distance(PortalTransform.lookVector(facing.yaw(), facing.pitch())), 1.0e-6);
            }
        }
    }

    /**
     * 眼锚定脚位映射的契约：<b>眼位严格刚体、脚位沿世界竖直回退</b>。
     *
     * <p>这条用例是给后来者的"别乱改"护栏。对法向竖直的门（地板/天花板），
     * {@code R(up)} 与世界 up 反向，于是脚位比"脚位刚体映射"多出 {@code 2·eyeHeight = 3.24} 格。
     * 那看起来像 bug（落点比预期低 3.24 格），其实是眼位连续性的必然代价：渲染侧的虚拟相机
     * 用的正是映射后的<b>眼位</b>，把脚位改成刚体映射就会让穿门瞬间画面跳一下。
     * 要改必须连渲染侧一起改，单改这里属于"位置对、朝向反"的同类错误。
     */
    @Test
    void eyeAnchoredFeetMappingKeepsTheEyeRigidAndAcceptsTheVerticalOffset() {
        double eyeHeight = 1.62;
        PortalGeometry floorA = new PortalGeometry(new Vector3d(0, 64, 0),
                new Vector3d(1, 0, 0), new Vector3d(0, 0, -1), 2, 2);
        PortalGeometry floorB = new PortalGeometry(new Vector3d(10, 70, 0),
                new Vector3d(1, 0, 0), new Vector3d(0, 0, -1), 2, 2);
        Vector3d feet = floorA.fromLocal(new Vector3d(1.0, 0.0, 0.5));
        Vector3d eye = new Vector3d(feet).add(0, eyeHeight, 0);

        Vector3d mappedFeet = PortalTransform.mapPlayerFeetViaEye(floorA, floorB, feet, eyeHeight);
        Vector3d mappedEye = new Vector3d(mappedFeet).add(0, eyeHeight, 0);

        assertEquals(0.0, mappedEye.distance(PortalTransform.mapPosition(floorA, floorB, eye)), 1e-9,
                "眼位必须严格落在刚体映射上（虚拟相机与它同源）");
        assertEquals(2.0 * eyeHeight,
                mappedFeet.distance(PortalTransform.mapPosition(floorA, floorB, feet)), 1e-9,
                "法向竖直门上，脚位与脚位刚体映射必须恰好相差 2·eyeHeight（已知取舍，不是 bug）");

        // 墙↔墙：R(up) == up，两者必须逐位相同。
        PortalGeometry wallA = new PortalGeometry(new Vector3d(), new Vector3d(1, 0, 0),
                new Vector3d(0, 1, 0), 2, 3);
        PortalGeometry wallB = new PortalGeometry(new Vector3d(20, 0, 0), new Vector3d(1, 0, 0),
                new Vector3d(0, 1, 0), 2, 3);
        Vector3d wallFeet = wallA.fromLocal(new Vector3d(1.0, 0.0, 0.5));
        assertEquals(0.0, PortalTransform.mapPlayerFeetViaEye(wallA, wallB, wallFeet, eyeHeight)
                .distance(PortalTransform.mapPosition(wallA, wallB, wallFeet)), 1e-9,
                "墙↔墙的眼锚定脚位必须与脚位刚体映射逐位相同");
    }

    /** 把角度差归一到 (-180, 180]，避免 ±360 的等价代表元造成假失败。 */
    private static double wrapDegrees(double degrees) {
        double wrapped = degrees % 360.0;
        if (wrapped > 180.0) wrapped -= 360.0;
        if (wrapped <= -180.0) wrapped += 360.0;
        return wrapped;
    }

    private static Vector3d look(float yaw, float pitch) {
        double y = Math.toRadians(yaw), p = Math.toRadians(pitch);
        return new Vector3d(-Math.sin(y) * Math.cos(p), -Math.sin(p), Math.cos(y) * Math.cos(p));
    }

    @Test
    void rotationIsOrthonormalForEveryPairing() {
        // 三类配对都必须给出合法旋转：同向、垂直、偏航 45°
        PortalGeometry a = unit();
        assertRigid(a, a);
        assertRigid(a, wideDst());
        assertRigid(a, perpendicularDst());
        assertRigid(a, yaw45Dst());
    }

    /**
     * {@code mapPosition} 必须<b>就是</b> {@code rotationBetween} 对应的那个刚体变换：
     * 存在与 {@code p} 无关的平移 {@code t}，使 {@code mapPosition(p) == R·p + t}。
     *
     * <p><b>为什么这条比"往返可逆""两点等距"都强</b>：后两条对镜像反射同样成立
     * （反射也是等距、也可能对合），所以它们抓不到"位置映射与旋转映射不是同一个变换"这类错。
     * 而渲染侧正是用 {@code mapPosition} 算虚拟眼位、用 {@code rotationBetween} 算虚拟相机旋转——
     * 两者差一次转置/共轭，虚拟相机就"位置对、朝向反"，门内画面在主相机转动时朝反方向漂。
     *
     * <p>覆盖四类门对：同规格平移、宽度不同（2 → 4）、互相垂直、偏航 45°，且双向都查
     * （{@code a→b} 与 {@code b→a}）。宽度不同的门对不是等距映射，但"R 加常数平移"仍必须成立，
     * 因为 {@code w − u} 只把 {@code u} 的系数取 −1。
     */
    @Test
    void mapPositionIsTheRigidTransformOfRotationBetween() {
        PortalGeometry a = unit();
        PortalGeometry[] partners = {unit(), wideDst(), perpendicularDst(), yaw45Dst()};
        int checked = 0;
        for (PortalGeometry b : partners) {
            assertSameRigidTransform(a, b);
            assertSameRigidTransform(b, a);
            checked += 2;
        }
        assertTrue(checked >= 8, "门对覆盖不足; checked=" + checked);
    }

    /** 断言 {@code mapPosition(src,dst,·)} 与 {@code rotationBetween(src,dst)} 是同一个刚体变换。 */
    private static void assertSameRigidTransform(PortalGeometry src, PortalGeometry dst) {
        Quaterniond r = PortalTransform.rotationBetween(src, dst);
        Vector3d reference = new Vector3d(0.3, 1.1, 2.2);
        // 平移量只能从一次映射反解，然后必须对**所有** p 都成立——t 与 p 无关才是刚体
        Vector3d translation = new Vector3d(PortalTransform.mapPosition(src, dst, reference))
                .sub(r.transform(new Vector3d(reference)));
        for (double x = -6.0; x <= 6.01; x += 1.5) {
            for (double y = -2.0; y <= 6.01; y += 2.0) {
                for (double z = -8.0; z <= 8.01; z += 2.0) {
                    Vector3d p = new Vector3d(x, y, z);
                    Vector3d expected = r.transform(new Vector3d(p)).add(translation);
                    assertEquals(0.0, expected.distance(PortalTransform.mapPosition(src, dst, p)), 1e-9,
                            "mapPosition 必须等于 R·p + t（t 与 p 无关）; src=" + src.origin()
                                    + " dst=" + dst.origin() + " p=" + p);
                }
            }
        }
    }

    /**
     * 断言 {@code rotationBetween} 给出的是一个合法旋转：det = +1（不是镜像）、
     * 三列正交归一、四元数单位长度。方向映射的逐轴语义不在这里断言（见类注释）。
     */
    private static void assertRigid(PortalGeometry src, PortalGeometry dst) {
        Quaterniond q = PortalTransform.rotationBetween(src, dst);
        assertEquals(1.0, q.lengthSquared(), 1e-9, "四元数应为单位长度（lengthSquared=1）");

        assertEquals(1.0, new Matrix3d().rotation(q).determinant(), 1e-9,
                "必须是刚体旋转（det=+1），不能是镜像");

        // 用四元数变换三个世界轴来取旋转矩阵的各列：不依赖 Matrix3d 的取列 API
        Vector3d c0 = q.transform(new Vector3d(1, 0, 0));
        Vector3d c1 = q.transform(new Vector3d(0, 1, 0));
        Vector3d c2 = q.transform(new Vector3d(0, 0, 1));
        assertEquals(1.0, c0.length(), 1e-9);
        assertEquals(1.0, c1.length(), 1e-9);
        assertEquals(1.0, c2.length(), 1e-9);
        assertEquals(0.0, c0.dot(c1), 1e-9);
        assertEquals(0.0, c0.dot(c2), 1e-9);
        assertEquals(0.0, c1.dot(c2), 1e-9);
    }
}

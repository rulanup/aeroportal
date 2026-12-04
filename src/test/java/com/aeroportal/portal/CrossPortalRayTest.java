package com.aeroportal.portal;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 穿门射线：源门面求交 + 交点/方向映射 + 两段触及额度。
 *
 * <p>这一层的错全都<b>不会崩</b>，只会在实机里表现成"右键没反应"或"明明够不着却挖到了"：
 * <ul>
 *   <li>{@code entryDistance} 用未归一化的 {@code look} 推进射线（{@code eye + t*look}）时，
 *       非单位视线会把交点推到门平面之外——门那边看着是空的，服务端却按一个更远的点去反查方块；</li>
 *   <li>{@code remainingReach} 不扣 {@code entryDistance} 时，玩家在门这边 4 格、过门后又能拿满
 *       4.4 格，等于凭空多出一段触及距离；</li>
 *   <li>矩形判定漏掉边界（{@code u == width}）时，正好贴着门框柱站的人永远点不到门；</li>
 *   <li>{@code nearest} 不按维度过滤时，主世界与下界各有一份的同坐标门会让"站在主世界门口却
 *       命中下界那扇门"稳定复现。</li>
 * </ul>
 * <p>这些判据必须钉在纯函数里：客户端预测与服务端复核共用同一份数学，两侧一旦各写一份，
 * 分歧在日志里没有任何痕迹。
 */
class CrossPortalRayTest {

    // 纯 JUnit 不跑 Bootstrap：不能引用 Level.OVERWORLD（会触发 Level 的类静态初始化），现造维度键。
    private static final ResourceKey<Level> OVERWORLD =
            ResourceKey.create(Registries.DIMENSION, ResourceLocation.withDefaultNamespace("overworld"));
    private static final ResourceKey<Level> NETHER =
            ResourceKey.create(Registries.DIMENSION, ResourceLocation.withDefaultNamespace("the_nether"));

    /** 世界坐标系恒等姿态：端点里的 localOrigin 就是世界坐标。 */
    private static final PortalFrameProvider FRAMES = space -> Optional.of(Pose.IDENTITY);

    private static final double EPS = 1e-9;

    /** 门面几何：法向 = axisW × axisH，指向进入侧。 */
    private static PortalGeometry portal(double ox, double oy, double oz,
                                         Vector3d axisW, Vector3d axisH, double w, double h) {
        return new PortalGeometry(new Vector3d(ox, oy, oz), axisW, axisH, w, h);
    }

    /** 一扇 2×3、法向 +Z 的门（axisW=+X × axisH=+Y）。 */
    private static PortalGeometry doorFacingPositiveZ(double ox, double oy, double oz) {
        return portal(ox, oy, oz, v(1, 0, 0), v(0, 1, 0), 2.0, 3.0);
    }

    private static Vector3d v(double x, double y, double z) {
        return new Vector3d(x, y, z);
    }

    /** 一条两端都有效、两侧同维度的记录；几何由调用方给，测试只关心"命中了哪一条"。 */
    private static PortalLink link(PortalEndpoint a, PortalEndpoint b, ResourceKey<Level> dimA,
                                   ResourceKey<Level> dimB) {
        return PortalLink.of(UUID.randomUUID(), a, b, dimA, dimB);
    }

    private static PortalEndpoint endpoint(PortalGeometry g) {
        return PortalEndpoint.world(g.origin(), g.axisW(), g.axisH(), g.width(), g.height());
    }

    /** 基准记录：源门在 z=0、目标门在 z=10，两侧都是法向 +Z 的 2×3 门。 */
    private static PortalLink forwardLink() {
        return link(endpoint(doorFacingPositiveZ(0, 0, 0)), endpoint(doorFacingPositiveZ(10, 0, 0)),
                OVERWORLD, OVERWORLD);
    }

    /** 基准几何下的单侧求交：源门在 z=0、目标门在 z=10。 */
    private static Optional<CrossPortalRay.Hit> findForward(Vector3d eye, Vector3d look, double maxReach) {
        return CrossPortalRay.find(forwardLink(), true,
                doorFacingPositiveZ(0, 0, 0), doorFacingPositiveZ(10, 0, 0), eye, look, maxReach);
    }

    /** 正对门的基准场景：eye 在 z=4，门面在 z=0，进门距离恰好 4 格。 */
    private static Optional<CrossPortalRay.Hit> findForward(double maxReach) {
        return findForward(v(1, 1.5, 4), v(0, 0, -1), maxReach);
    }

    // ------------------------------------------------------------------ 正面命中与映射

    @Test
    void frontHitReportsTheEntryDistanceAndEntryPoint() {
        PortalLink expected = forwardLink();
        Optional<CrossPortalRay.Hit> found = CrossPortalRay.find(expected, true,
                doorFacingPositiveZ(0, 0, 0), doorFacingPositiveZ(10, 0, 0),
                v(1, 1.5, 4), v(0, 0, -1), 6.0);
        assertTrue(found.isPresent(), "正对门面 4 格、视线朝门：必须命中");
        CrossPortalRay.Hit hit = found.get();

        assertEquals(4.0, hit.entryDistance(), EPS,
                "眼睛在 z=4、门面在 z=0：进门距离必须是 4 格（沿归一化视线量的世界距离）");
        assertEquals(1.0, hit.entryPoint().x, EPS, "命中点的 u 必须等于视线的横向偏移");
        assertEquals(1.5, hit.entryPoint().y, EPS, "命中点的 v 必须等于视线的纵向偏移");
        assertEquals(0.0, hit.entryPoint().z, EPS, "交点必须落在源门面平面上（z=0）");
        assertTrue(hit.fromSideA(), "从 a 一侧看过去时 fromSideA 必须为 true，否则下游会按反方向映射");
        assertEquals(2.0, hit.remainingReach(), EPS,
                "剩余触及 = 6 - 4；两段距离必须分开记账，否则过门后等于凭空多一段额度");
        assertSame(expected, hit.link(),
                "命中必须原样带回被命中的那条记录：上层靠它决定这次交互发给哪个维度");
    }

    @Test
    void exitPointAndExitDirectionAreMappedOntoTheFarPortal() {
        CrossPortalRay.Hit hit = findForward(6.0).orElseThrow();

        // 局部 (u,v,d)=(1,1.5,0) 经 (w-u, v, -d) 映到 dst 的 (1,1.5,0)；dst.origin=(10,0,0)
        assertEquals(11.0, hit.exitPoint().x, EPS,
                "u=1 必须镜像成 u'=w-u=1 后再落到 dst 原点：少写 w-u 就是镜像反射，过门后左右手互换");
        assertEquals(1.5, hit.exitPoint().y, EPS, "v 不参与镜像，必须原样保留");
        assertEquals(0.0, hit.exitPoint().z, EPS, "d=0 映射后仍是 0：出口点必须落在 dst 平面上");
        assertEquals(0.0, doorFacingPositiveZ(10, 0, 0).signedDistance(hit.exitPoint()), EPS,
                "出口点到 dst 平面的有符号距离必须是 0（这是渲染侧算虚拟眼位的前提）");
        assertEquals(1.0, hit.exitDirection().z, EPS,
                "进门朝 -Z 穿过后必须从 dst 正面（+Z 法向）离开；方向转错 180° 会让门内画面朝反方向漂");
    }

    // ------------------------------------------------------------------ 触及距离边界

    @Test
    void portalBeyondMaxReachIsAMiss() {
        assertTrue(findForward(3.0).isEmpty(),
                "门在 4 格外、触及上限 3：必须判空，否则玩家能隔着 4 格点门");
    }

    @Test
    void exactlyAtMaxReachStillHitsWithZeroRemaining() {
        CrossPortalRay.Hit hit = findForward(4.0).orElseThrow();
        // 边界取闭区间（与 containsLocal 的闭区间语义一致）：恰好 4 格是"够得着"，
        // 但剩余额度必须是 0——若这里算成负数，下游会把"刚好够到"当成"还差一点"。
        assertEquals(4.0, hit.entryDistance(), EPS);
        assertEquals(0.0, hit.remainingReach(), EPS, "恰好用完触及额度时剩余必须是 0，不能是负数");
    }

    @Test
    void remainingReachIsMaxReachMinusEntryDistance() {
        CrossPortalRay.Hit hit = findForward(10.0).orElseThrow();
        assertEquals(6.0, hit.remainingReach(), EPS,
                "上限 10、进门 4：第二段只剩 6 格。不扣进门距离会让跨门挖矿的实际距离翻倍");
    }

    // ------------------------------------------------------------------ 门框矩形判定

    @Test
    void rayOutsideThePortalRectIsAMiss() {
        // u=3 已超出 width=2：门面所在的无限平面被命中，但矩形没被命中。
        // 只做平面求交不判矩形时，门框两侧的空气也会被当成"门"，玩家隔着墙就能穿门。
        assertTrue(findForward(v(3.0, 1.5, 4), v(0, 0, -1), 6.0).isEmpty(),
                "u=3 超出 width=2：平面命中但矩形外，必须判空");
    }

    @Test
    void coordinatesExactlyOnTheRectBorderAreInside() {
        assertTrue(findForward(v(2.0, 1.5, 4), v(0, 0, -1), 6.0).isPresent(),
                "u 恰好等于 width 必须算命中：门面贴着门框柱，边界判成框外会让贴框站立的人永远点不到门");
        assertTrue(findForward(v(1.0, 3.0, 4), v(0, 0, -1), 6.0).isPresent(),
                "v 恰好等于 height 同样必须算命中（上沿与门框横梁之间）");
    }

    // ------------------------------------------------------------------ 视线方向

    @Test
    void lookingAwayFromThePortalIsAMiss() {
        // 门在身后：平面求交给出负距离。若只判 |t|，背对门也能触发穿门交互。
        assertTrue(findForward(v(1, 1.5, 4), v(0, 0, 1), 6.0).isEmpty(),
                "背对门时必须判空（平面交点在眼睛后方）");
    }

    @Test
    void lookingThroughFromTheBackSideStillHits() {
        // 门是双面可穿的：站在背面朝 +Z 看同样要能穿过去，只是出口方向相反。
        // 若这里按法向符号把背面判成 miss，从门背面回来的人就永远回不去。
        Optional<CrossPortalRay.Hit> found = findForward(v(1, 1.5, -4), v(0, 0, 1), 6.0);
        assertTrue(found.isPresent(), "从背面朝门看必须命中（门是双面通道）");
        CrossPortalRay.Hit hit = found.get();
        assertEquals(4.0, hit.entryDistance(), EPS, "背面同样是 4 格，距离语义不区分正反侧");
        assertEquals(0.0, hit.entryPoint().z, EPS, "交点仍落在源门面平面上");
        assertEquals(0.0, doorFacingPositiveZ(10, 0, 0).signedDistance(hit.exitPoint()), EPS,
                "出口点必须落在 dst 平面上");
        assertEquals(-1.0, hit.exitDirection().z, EPS,
                "从背面穿入时应从 dst 的背面（-Z）离开：方向不取反会让出口方向指向门内");
    }

    @Test
    void nonUnitLookStillYieldsUnitExitDirectionAndACorrectEntryPoint() {
        Optional<CrossPortalRay.Hit> found = findForward(v(1, 1.5, 4), v(0, 0, -2), 6.0);
        assertTrue(found.isPresent(), "非单位视线只是长度不同，方向相同就必须命中");
        CrossPortalRay.Hit hit = found.get();
        // 关键回归点：t 是沿归一化方向量的世界距离，用原始 look 推进会把交点推到 z=-4。
        assertEquals(0.0, hit.entryPoint().z, EPS,
                "非单位 look 下交点仍必须落在 z=0：直接用 look 推进会推过头（eye + 4*(0,0,-2) = z=-4）");
        assertEquals(1.0, hit.exitDirection().length(), EPS,
                "出口方向必须已归一化：下游拿它算射线/速度时长度被放大 2 倍会让判定整体外扩");
    }

    // ------------------------------------------------------------------ 退化输入

    @Test
    void zeroLookIsAMiss() {
        // 零视线没有方向：归一化会得到 NaN，若放行则 NaN 一路传到方块反查，表现为随机命中。
        assertTrue(findForward(v(1, 1.5, 4), v(0, 0, 0), 6.0).isEmpty(),
                "零长度视线必须判空（否则归一化出的 NaN 会污染下游）");
    }

    @Test
    void nonPositiveOrNonFiniteReachIsAMiss() {
        assertTrue(findForward(0.0).isEmpty(), "触及上限为 0 时连门面本身都够不到");
        assertTrue(findForward(-1.0).isEmpty(), "负的触及上限必须判空");
        assertTrue(findForward(Double.NaN).isEmpty(),
                "NaN 上限必须判空：写成 x <= 0 的守卫会让 NaN 比较恒 false 而放行");
    }

    @Test
    void nonFiniteEyeIsAMiss() {
        assertTrue(findForward(v(Double.NaN, 1.5, 4), v(0, 0, -1), 6.0).isEmpty(),
                "眼位含 NaN 时必须判空，不能把 NaN 交点交给服务端去反查方块");
    }

    @Test
    void nonFiniteExitGeometryIsAMiss() {
        // dst 原点为 NaN 时 PortalGeometry 的校验放行（它只校验轴长/正交/尺寸），
        // 于是 NaN 只会在映射出 exitPoint 之后才暴露——必须在这一层拦住，否则 NaN 会流进渲染。
        PortalGeometry brokenDst = doorFacingPositiveZ(Double.NaN, 0, 0);
        Optional<CrossPortalRay.Hit> found = CrossPortalRay.find(
                link(endpoint(doorFacingPositiveZ(0, 0, 0)), endpoint(brokenDst), OVERWORLD, OVERWORLD),
                true, doorFacingPositiveZ(0, 0, 0), brokenDst, v(1, 1.5, 4), v(0, 0, -1), 6.0);
        assertTrue(found.isEmpty(), "映射出 NaN 出口点时必须判空（坏姿态的门不该产生一条 NaN 结果）");
    }

    @Test
    void nullInputsAreMissesInsteadOfThrowing() {
        PortalGeometry src = doorFacingPositiveZ(0, 0, 0);
        PortalGeometry dst = doorFacingPositiveZ(10, 0, 0);
        PortalLink pair = forwardLink();
        // 门列表来自存档，坏记录不该让整次交互抛异常——抛了玩家连"先拆掉坏门"都做不到。
        assertTrue(CrossPortalRay.find(null, true, src, dst, v(1, 1.5, 4), v(0, 0, -1), 6.0).isEmpty());
        assertTrue(CrossPortalRay.find(pair, true, null, dst, v(1, 1.5, 4), v(0, 0, -1), 6.0).isEmpty());
        assertTrue(CrossPortalRay.find(pair, true, src, null, v(1, 1.5, 4), v(0, 0, -1), 6.0).isEmpty());
        assertTrue(CrossPortalRay.find(pair, true, src, dst, null, v(0, 0, -1), 6.0).isEmpty());
        assertTrue(CrossPortalRay.find(pair, true, src, dst, v(1, 1.5, 4), null, 6.0).isEmpty());
        assertTrue(CrossPortalRay.nearest(null, FRAMES, OVERWORLD, v(1, 1.5, 4), v(0, 0, -1), 6.0).isEmpty());
        assertTrue(CrossPortalRay.nearest(List.of(), FRAMES, null, v(1, 1.5, 4), v(0, 0, -1), 6.0).isEmpty(),
                "眼所在维度未知时必须判空，不能当成「什么都能看见」");
    }

    // ------------------------------------------------------------------ 多条记录选择

    @Test
    void nearestPicksTheClosestPortal() {
        // eye 在 z=10 朝 -Z：z=6 的门是 4 格，z=2 的门是 8 格。两条都在上限 16 内。
        // 故意把远的放在集合前面：结果必须由距离决定，而不是由集合顺序决定。
        PortalLink far = link(endpoint(doorFacingPositiveZ(0, 0, 2)), endpoint(doorFacingPositiveZ(0, 0, -30)),
                OVERWORLD, OVERWORLD);
        PortalLink near = link(endpoint(doorFacingPositiveZ(0, 0, 6)), endpoint(doorFacingPositiveZ(0, 0, -20)),
                OVERWORLD, OVERWORLD);

        Optional<CrossPortalRay.Hit> picked = CrossPortalRay.nearest(List.of(far, near), FRAMES, OVERWORLD,
                v(1, 1.5, 10), v(0, 0, -1), 16.0);
        assertTrue(picked.isPresent(), "两扇门都在触及范围内，必须命中最近的那扇");
        assertEquals(4.0, picked.get().entryDistance(), EPS,
                "必须选 4 格那扇（集合顺序在前的是 8 格那扇）：按顺序取第一条会让玩家永远瞄准同一条记录");
        assertTrue(picked.get().fromSideA(), "两扇门都是 a 侧朝向玩家，命中侧必须是 a");
    }

    @Test
    void nearestIgnoresLinksInOtherDimensions() {
        // 同一套建筑在主世界与下界各有一份时，两扇门的坐标完全相同；
        // 不过滤维度就会出现"站在主世界门口，命中的却是下界那扇门"——而且因为它更近还会稳定胜出。
        PortalEndpoint a = endpoint(doorFacingPositiveZ(0, 0, 6));
        PortalEndpoint b = endpoint(doorFacingPositiveZ(0, 0, -20));

        assertTrue(CrossPortalRay.nearest(List.of(link(a, b, NETHER, NETHER)), FRAMES, OVERWORLD,
                v(1, 1.5, 10), v(0, 0, -1), 16.0).isEmpty(),
                "眼在主世界、记录两侧都在下界：必须完全跳过这条记录");

        // 同几何、只把 dimA 换成本维度：必须命中——证明上一条是维度过滤的结果，而不是几何算错了。
        Optional<CrossPortalRay.Hit> picked = CrossPortalRay.nearest(
                List.of(link(a, b, OVERWORLD, NETHER)), FRAMES, OVERWORLD,
                v(1, 1.5, 10), v(0, 0, -1), 16.0);
        assertTrue(picked.isPresent(), "a 侧在眼所在维度时必须命中（只过滤不可见的那一侧）");
        assertEquals(4.0, picked.get().entryDistance(), EPS);
        assertTrue(picked.get().fromSideA(), "眼在主世界看到的是 a 侧，fromSideA 必须为 true");
    }
}

package com.aeroportal.portal;

import java.util.UUID;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 热路径的两条硬约束：{@code moreClipped} 的逐轴符号语义，以及 {@code coarseHit} 的零分配粗筛。
 */
class CrossPortalCollisionQueryTest {

    /** 竖直门：平面 z=0.5，法向 +Z，孔径 2×2。 */
    private static final PortalEndpoint WALL = PortalEndpoint.world(new Vector3d(10.0, 0.0, 0.5),
            new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2.0, 2.0);

    // ---- moreClipped ----

    @Test
    void moreClippedTakesTheShorterValueOnEveryAxis() {
        Vec3 merged = CrossPortalCollisionQuery.moreClipped(
                new Vec3(0.5, -2.0, -1.5), new Vec3(0.2, -1.5, -1.0));
        assertEquals(0.2, merged.x, 1e-12);
        assertEquals(-1.5, merged.y, 1e-12);
        assertEquals(-1.0, merged.z, 1e-12);
    }

    @Test
    void moreClippedKeepsTheBaseWhenTheExtraIsLonger() {
        Vec3 merged = CrossPortalCollisionQuery.moreClipped(
                new Vec3(0.2, -0.5, -0.3), new Vec3(0.9, -2.0, -1.5));
        assertEquals(0.2, merged.x, 1e-12);
        assertEquals(-0.5, merged.y, 1e-12);
        assertEquals(-0.3, merged.z, 1e-12);
    }

    /** 反向绝不能采纳：那会把玩家推回去（"二次强拉"）。 */
    @Test
    void moreClippedRefusesOppositeSigns() {
        Vec3 merged = CrossPortalCollisionQuery.moreClipped(
                new Vec3(0.0, 0.0, -1.0), new Vec3(0.0, 0.0, 0.5));
        assertEquals(-1.0, merged.z, 1e-12);
    }

    @Test
    void moreClippedTreatsZeroExtraAsFullClip() {
        Vec3 merged = CrossPortalCollisionQuery.moreClipped(
                new Vec3(0.0, -0.8, -1.0), new Vec3(0.0, 0.0, -1.0));
        assertEquals(0.0, merged.y, 1e-12);
        assertEquals(-1.0, merged.z, 1e-12);
    }

    @Test
    void moreClippedIgnoresNaNOnOneAxisOnly() {
        Vec3 merged = CrossPortalCollisionQuery.moreClipped(
                new Vec3(0.4, -0.9, -0.6), new Vec3(0.1, Double.NaN, -0.2));
        assertEquals(0.1, merged.x, 1e-12);
        assertEquals(-0.9, merged.y, 1e-12);
        assertEquals(-0.2, merged.z, 1e-12);
    }

    @Test
    void moreClippedIsPerAxisIndependent() {
        Vec3 merged = CrossPortalCollisionQuery.moreClipped(
                new Vec3(1.0, 1.0, 1.0), new Vec3(0.1, 2.0, 0.5));
        assertEquals(0.1, merged.x, 1e-12);
        assertEquals(1.0, merged.y, 1e-12, "更长的轴必须保持原值");
        assertEquals(0.5, merged.z, 1e-12);
    }

    // ---- coarseHit ----

    @Test
    void coarseHitAcceptsApproachingEntityInFrontOfThePlane() {
        assertTrue(CrossPortalCollisionQuery.coarseHit(WALL, 11.0, 1.0, 0.5, new Vec3(0, 0, -0.3)));
    }

    @Test
    void coarseHitRejectsMotionAwayFromThePlane() {
        assertFalse(CrossPortalCollisionQuery.coarseHit(WALL, 11.0, 1.0, 0.5, new Vec3(0, 0, 0.3)));
    }

    @Test
    void coarseHitRejectsEntityBehindThePlane() {
        assertFalse(CrossPortalCollisionQuery.coarseHit(WALL, 11.0, 1.0, -2.0, new Vec3(0, 0, -0.3)));
    }

    @Test
    void coarseHitRejectsDistantEntity() {
        assertFalse(CrossPortalCollisionQuery.coarseHit(WALL, 100.0, 1.0, 0.5, new Vec3(0, 0, -0.3)));
    }

    @Test
    void coarseHitRejectsSubLevelEndpoints() {
        PortalEndpoint subLevel = PortalEndpoint.onSubLevel(UUID.randomUUID(),
                new Vector3d(10.0, 0.0, 0.5), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2.0, 2.0);
        assertFalse(CrossPortalCollisionQuery.coarseHit(subLevel, 11.0, 1.0, 0.5, new Vec3(0, 0, -0.3)));
    }

    @Test
    void coarseHitRejectsTinyMotion() {
        assertFalse(CrossPortalCollisionQuery.coarseHit(WALL, 11.0, 1.0, 0.5, new Vec3(0, 0, -1.0e-9)));
    }
}

package com.aeroportal.portal;

import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.AABB;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 跨门碰撞投影：把目标侧地形碰撞箱经门映射回源空间。
 *
 * <p>实机场景：竖直门 + 水平草地门，90° 映射后对侧草方块在竖直门内应形成一堵竖直的实体阻挡。
 * 几何取自实机同一形态：竖直门平面 {@code z=0.5}（孔径 x∈[10,12], y∈[0,2]），
 * 水平门平面 {@code y=-0.5}（孔径 x∈[0,2], z∈[-2,0]）。
 */
class CrossPortalCollisionTest {

    private static final PortalGeometry WALL = new PortalGeometry(new Vector3d(10.0, 0.0, 0.5),
            new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2.0, 2.0);

    private static final PortalGeometry FLOOR = new PortalGeometry(new Vector3d(0.0, -0.5, 0.0),
            new Vector3d(1, 0, 0), new Vector3d(0, 0, -1), 2.0, 2.0);

    /** 站在竖直门前的玩家碰撞箱（脚 0、身高 1.8、宽 0.8）。 */
    private static final AABB PLAYER_AT_WALL = new AABB(10.6, 0.0, 0.2, 11.4, 1.8, 0.8);

    @Test
    void wallToFloorMappingKeepsTheRigidRotationContract() {
        Vector3d mapped = PortalTransform.mapPosition(WALL, FLOOR, new Vector3d(11.0, 1.0, 0.5));
        assertEquals(1.0, mapped.x, 1e-9);
        assertEquals(-0.5, mapped.y, 1e-9);
        assertEquals(-1.0, mapped.z, 1e-9);
    }

    /** 水平门后方的草方块，映射回源空间必须是一堵竖立在前面的 1×1×1 实体墙。 */
    @Test
    void groundBlockBehindTheFloorPortalProjectsIntoAStandingWallInFrontOfTheWallPortal() {
        AABB grass = new AABB(0.0, -1.0, -1.0, 1.0, 0.0, 0.0);

        List<AABB> shapes = CrossPortalCollision.project(WALL, FLOOR, PLAYER_AT_WALL, (pos, sink) -> {
            if (pos.equals(new BlockPos(0, -1, -1))) {
                sink.accept(grass);
            }
        });

        assertEquals(1, shapes.size(), "应投影出一块碰撞箱");
        AABB box = shapes.get(0);
        assertEquals(11.0, box.minX, 1e-9);
        assertEquals(12.0, box.maxX, 1e-9);
        assertEquals(0.0, box.minY, 1e-9, "对侧地面必须在源空间立起来（不是继续平躺）");
        assertEquals(1.0, box.maxY, 1e-9);
        assertEquals(0.0, box.minZ, 1e-9);
        assertEquals(1.0, box.maxZ, 1e-9);
    }

    @Test
    void entityBehindThePortalPlaneGetsNoProjection() {
        AABB behind = new AABB(10.6, 0.0, -1.4, 11.4, 1.8, -0.8);
        List<AABB> shapes = CrossPortalCollision.project(WALL, FLOOR, behind,
                (pos, sink) -> sink.accept(new AABB(0.0, -1.0, -1.0, 1.0, 0.0, 0.0)));
        assertTrue(shapes.isEmpty(), "门背后的实体不该拿到投影碰撞");
    }

    @Test
    void entityOutsideTheApertureGetsNoProjection() {
        AABB outside = new AABB(20.6, 0.0, 0.2, 21.4, 1.8, 0.8);
        List<AABB> shapes = CrossPortalCollision.project(WALL, FLOOR, outside,
                (pos, sink) -> sink.accept(new AABB(0.0, -1.0, -1.0, 1.0, 0.0, 0.0)));
        assertTrue(shapes.isEmpty(), "不在孔径范围内的实体不该拿到投影碰撞");
    }

    @Test
    void projectionIsClippedToTheApertureRectangle() {
        // 目标侧方块落在孔径之外：映射回来 u ∈ [-1, 0]，与孔径 [0, 2] 只在边界相接 → 必须被裁掉
        List<AABB> shapes = CrossPortalCollision.project(WALL, FLOOR, PLAYER_AT_WALL,
                (pos, sink) -> sink.accept(new AABB(2.0, -1.0, -1.0, 3.0, 0.0, 0.0)));
        assertTrue(shapes.isEmpty(), "孔径外的投影必须裁掉，不能变成门旁的隐形墙");
    }

    @Test
    void onlyApproachingMotionProjectsCollision() {
        assertTrue(CrossPortalCollision.isApproaching(WALL, new Vector3d(0, 0, -0.2)),
                "朝门面走（法向反向）应参与投影");
        assertFalse(CrossPortalCollision.isApproaching(WALL, new Vector3d(0, 0, 0.2)),
                "刚穿门离开（沿法向）不得再被投影卡住");
        assertFalse(CrossPortalCollision.isApproaching(WALL, new Vector3d(0.2, 0, 0)));
    }

    @Test
    void projectionIsBoundedForPathologicalSamplers() {
        List<AABB> shapes = CrossPortalCollision.project(WALL, FLOOR, PLAYER_AT_WALL,
                (pos, sink) -> sink.accept(new AABB(-0.5, -0.5, -0.5, 0.5, 0.5, 0.5)));
        assertTrue(shapes.size() <= CrossPortalCollision.MAX_SHAPES,
                "采样必须受上限约束，不能无限增长");
    }
}

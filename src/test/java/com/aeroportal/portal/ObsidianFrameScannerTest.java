package com.aeroportal.portal;

import com.aeroportal.client.PortalRenderDebug;
import com.aeroportal.client.PortalSurfaceRenderer;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ObsidianFrameScannerTest {

    private static final ResourceKey<Level> OVERWORLD =
            ResourceKey.create(Registries.DIMENSION, ResourceLocation.withDefaultNamespace("overworld"));

    private static ObsidianFrameScanner.FullClassifier classifier(Set<BlockPos> obsidian, Set<BlockPos> solid) {
        return new ObsidianFrameScanner.FullClassifier() {
            @Override
            public boolean isFrame(BlockPos pos) {
                return obsidian.contains(pos);
            }

            @Override
            public boolean isOpen(BlockPos pos) {
                return !obsidian.contains(pos) && !solid.contains(pos);
            }
        };
    }

    private static Set<BlockPos> verticalFrameXY(int minX, int maxX, int minY, int maxY, int z, boolean includeCorners) {
        Set<BlockPos> blocks = new HashSet<>();
        for (int x = minX - 1; x <= maxX + 1; x++) {
            for (int y = minY - 1; y <= maxY + 1; y++) {
                boolean borderX = x == minX - 1 || x == maxX + 1;
                boolean borderY = y == minY - 1 || y == maxY + 1;
                if (borderX && borderY && !includeCorners) {
                    continue;
                }
                if (borderX || borderY) {
                    blocks.add(new BlockPos(x, y, z));
                }
            }
        }
        return blocks;
    }

    private static Set<BlockPos> horizontalFrame(int minX, int maxX, int minZ, int maxZ, int layerY) {
        Set<BlockPos> blocks = new HashSet<>();
        for (int x = minX - 1; x <= maxX + 1; x++) {
            for (int z = minZ - 1; z <= maxZ + 1; z++) {
                boolean borderX = x == minX - 1 || x == maxX + 1;
                boolean borderZ = z == minZ - 1 || z == maxZ + 1;
                if (borderX || borderZ) {
                    blocks.add(new BlockPos(x, layerY, z));
                }
            }
        }
        return blocks;
    }

    /**
     * 地板门的门面必须落在黑曜石层的<b>可行走顶面</b>，而不是层中心。
     *
     * <p>实机证据（2026-12-06 10:59 latest.log + 存档 aeroportal_links.dat）：
     * 地板门 origin.y=-59.5（层中心），黑曜石环占 y=-60..-59、顶面 -59.0，
     * 玩家存档脚位 y=-59.0 且 OnGround=true —— 511 个 v3_sample 的 signedDistance
     * 恒为 +0.5、crossing 恒为 false，脚永远到不了平面，因此一次都没触发。
     */
    @Test
    void horizontalFloorFramePlacesPlaneOnTheWalkableTopFace() {
        Set<BlockPos> obsidian = horizontalFrame(1, 2, 1, 3, 60);
        Optional<ObsidianFrameScanner.FrameMatch> result = ObsidianFrameScanner.scan(
                classifier(obsidian, Set.of()), OVERWORLD,
                new BlockPos(0, 60, 1), Direction.UP,
                new Vector3d(2.0, 64.0, 2.0), new Vector3d(0.0, -1.0, 0.0));

        assertTrue(result.isPresent(), "应识别水平闭合黑曜石门框");
        PortalDoorGeometry door = result.get().door();
        assertEquals(61.0, door.origin().y, 1e-9,
                "地板门平面必须贴齐黑曜石层顶面（nCoord+1），不能停在层中心");
        Vector3d floorNormal = new Vector3d(door.axisW()).cross(door.axisH()).normalize();
        assertEquals(1.0, floorNormal.y, 1e-9);
        assertEquals(0.0, floorNormal.x, 1e-9);
        assertEquals(0.0, floorNormal.z, 1e-9);
    }

    /** 天花板门：玩家从下方接近，平面必须贴齐该层底面（nCoord），法向朝下。 */
    @Test
    void horizontalCeilingFramePlacesPlaneOnTheApproachFaceBelowTheLayer() {
        Set<BlockPos> obsidian = horizontalFrame(1, 2, 1, 3, 60);
        Optional<ObsidianFrameScanner.FrameMatch> result = ObsidianFrameScanner.scan(
                classifier(obsidian, Set.of()), OVERWORLD,
                new BlockPos(0, 60, 1), Direction.DOWN,
                new Vector3d(2.0, 56.0, 2.0), new Vector3d(0.0, 1.0, 0.0));

        assertTrue(result.isPresent(), "应识别水平闭合黑曜石门框（自下方）");
        PortalDoorGeometry door = result.get().door();
        assertEquals(60.0, door.origin().y, 1e-9,
                "天花板门平面必须贴齐该层底面（nCoord）");
        Vector3d ceilingNormal = new Vector3d(door.axisW()).cross(door.axisH()).normalize();
        assertEquals(-1.0, ceilingNormal.y, 1e-9, "天花板门法向必须朝向玩家所在的下方");
        assertEquals(0.0, ceilingNormal.x, 1e-9);
        assertEquals(0.0, ceilingNormal.z, 1e-9);
    }

    @Test
    void scansVerticalFrameCenteredOnBlockThicknessAndAlignedToIntegerHole() {
        // 门框内孔: x ∈ [1..2] (width=2 -> [1.0, 3.0]), y ∈ [65..67] (height=3 -> [65.0, 68.0]), 方块在 z=10
        Set<BlockPos> obsidian = verticalFrameXY(1, 2, 65, 67, 10, false);
        BlockPos clicked = new BlockPos(1, 64, 10); // 下门槛无角黑曜石块
        Vector3d playerPos = new Vector3d(2.0, 66.0, 14.0); // 站在 +Z 侧
        Vector3d lookDir = new Vector3d(0.0, -0.3, -1.0).normalize();

        Optional<ObsidianFrameScanner.FrameMatch> result = ObsidianFrameScanner.scan(
                classifier(obsidian, Set.of()), OVERWORLD, clicked, Direction.UP, playerPos, lookDir);

        assertTrue(result.isPresent(), "应识别无角标准 2x3 闭合黑曜石门框");
        PortalDoorGeometry door = result.get().door();
        assertEquals(2.0, door.width(), 1e-9);
        assertEquals(3.0, door.height(), 1e-9);
        // 平面严格居中在黑曜石中心 z = 10.5
        assertEquals(10.5, door.origin().z, 1e-9);
        assertEquals(1.0, door.origin().x, 1e-9);
        assertEquals(65.0, door.origin().y, 1e-9);
        Vector3d normal = new Vector3d(door.axisW()).cross(door.axisH()).normalize();
        assertEquals(new Vector3d(0, 0, 1), normal);
    }

    @Test
    void scansVerticalFrameInZyPlaneFacingNegativeX() {
        Set<BlockPos> obsidian = new HashSet<>();
        // x=5 平面上 z ∈ [-4..-2] (width=3), y ∈ [70..72] (height=3)
        for (int z = -5; z <= -1; z++) {
            for (int y = 69; y <= 73; y++) {
                if (z == -5 || z == -1 || y == 69 || y == 73) {
                    obsidian.add(new BlockPos(5, y, z));
                }
            }
        }
        BlockPos clicked = new BlockPos(5, 70, -5); // 左侧立柱外表面
        Vector3d playerPos = new Vector3d(2.0, 71.0, -3.0); // 站在 -X 侧
        Vector3d lookDir = new Vector3d(1.0, 0.0, 0.0);

        Optional<ObsidianFrameScanner.FrameMatch> result = ObsidianFrameScanner.scan(
                classifier(obsidian, Set.of()), OVERWORLD, clicked, Direction.WEST, playerPos, lookDir);

        assertTrue(result.isPresent(), "点击 ZY 闭合框外侧面也应能扫出内孔");
        PortalDoorGeometry door = result.get().door();
        assertEquals(3.0, door.width(), 1e-9);
        assertEquals(3.0, door.height(), 1e-9);
        // 平面严格居中在黑曜石中心 x = 5.5
        assertEquals(5.5, door.origin().x, 1e-9);
        assertEquals(70.0, door.origin().y, 1e-9);
        Vector3d normal = new Vector3d(door.axisW()).cross(door.axisH()).normalize();
        assertEquals(-1.0, normal.x, 1e-9);
        assertEquals(0.0, normal.y, 1e-9);
        assertEquals(0.0, normal.z, 1e-9);
    }

    @Test
    void scansHorizontalFloorObsidianFrame() {
        Set<BlockPos> obsidian = new HashSet<>();
        // y=60 水平框，x ∈ [0..1] (w=2), z ∈ [0..1] (h=2)
        for (int x = -1; x <= 2; x++) {
            for (int z = -1; z <= 2; z++) {
                if (x == -1 || x == 2 || z == -1 || z == 2) {
                    obsidian.add(new BlockPos(x, 60, z));
                }
            }
        }
        Optional<ObsidianFrameScanner.FrameMatch> result = ObsidianFrameScanner.scan(
                classifier(obsidian, Set.of()), OVERWORLD,
                new BlockPos(0, 60, -1), Direction.UP,
                new Vector3d(1.0, 64.0, 1.0), new Vector3d(0.0, -0.95, 0.3).normalize());

        assertTrue(result.isPresent(), "应识别水平闭合黑曜石门框");
        PortalDoorGeometry door = result.get().door();
        assertEquals(2.0, door.width(), 1e-9);
        assertEquals(2.0, door.height(), 1e-9);
        // 地板门的可行走面是该层顶面 y = 61.0（层中心 60.5 会把门面埋进方块里半格）
        assertEquals(61.0, door.origin().y, 1e-9);
        Vector3d normal = new Vector3d(door.axisW()).cross(door.axisH()).normalize();
        assertEquals(1.0, normal.y, 1e-9);
    }

    @Test
    void multiSizeFramesStayStrictlyInsideInteriorOpeningOnCenteredPlane() {
        // 验证多尺寸（2x2 / 4x4 / 5x3）黑曜石框居中落面（.500）与双面自适应朝向：
        // 1. 门面四角严格落在门框内腔中心平面 z = nCoord + 0.5 上，绝不偏置到整数边界；
        // 2. frameHalfThickness == 0.5；
        // 3. 无论从正侧还是背侧观察，PortalGeometry#facing(eye) 都给出朝向观察者的法向。
        int[][] sizes = {{2, 2}, {4, 4}, {5, 3}};
        int zPlane = -12;
        for (int[] size : sizes) {
            int w = size[0];
            int h = size[1];
            int minX = -5;
            int maxX = minX + w - 1;
            int minY = -60;
            int maxY = minY + h - 1;
            Set<BlockPos> obsidian = verticalFrameXY(minX, maxX, minY, maxY, zPlane, true);
            BlockPos clicked = new BlockPos(minX, minY - 1, zPlane);

            for (double playerZ : new double[]{zPlane + 4.0, zPlane - 4.0}) {
                Vector3d playerPos = new Vector3d(minX + w * 0.5, minY + h * 0.5, playerZ);
                Vector3d lookDir = new Vector3d(0, 0, playerZ > zPlane ? -1 : 1);
                Optional<ObsidianFrameScanner.FrameMatch> match = ObsidianFrameScanner.scan(
                        classifier(obsidian, Set.of()), OVERWORLD, clicked, Direction.UP, playerPos, lookDir);
                assertTrue(match.isPresent(), w + "x" + h + " 门框应能识别");

                PortalDoorGeometry door = match.get().door();
                PortalGeometry geom = new PortalGeometry(
                        door.origin(), door.axisW(), door.axisH(), door.width(), door.height());
                double expectedPlaneZ = zPlane + 0.5;
                assertEquals(0.5, PortalRenderDebug.frameHalfThickness(geom), 1e-9,
                        "门面必须严格落在 1 格厚黑曜石框体正中心（.500）");

                Vector3d[] corners = PortalSurfaceRenderer.quadCornersWithMarginAndOffset(
                        geom, 0.0, PortalSurfaceRenderer.apertureCapOffset(geom));
                double minCornerX = Double.POSITIVE_INFINITY, maxCornerX = Double.NEGATIVE_INFINITY;
                double minCornerY = Double.POSITIVE_INFINITY, maxCornerY = Double.NEGATIVE_INFINITY;
                for (Vector3d corner : corners) {
                    assertEquals(expectedPlaneZ, corner.z, 1e-9, "门面角点 Z 必须精确落在 .500 中心平面");
                    assertEquals(0.0, geom.signedDistance(corner), 1e-9, "角点必须与门平面共面");
                    minCornerX = Math.min(minCornerX, corner.x);
                    maxCornerX = Math.max(maxCornerX, corner.x);
                    minCornerY = Math.min(minCornerY, corner.y);
                    maxCornerY = Math.max(maxCornerY, corner.y);
                }
                assertEquals((double) minX, minCornerX, 1e-9);
                assertEquals((double) (maxX + 1), maxCornerX, 1e-9);
                assertEquals((double) minY, minCornerY, 1e-9);
                assertEquals((double) (maxY + 1), maxCornerY, 1e-9);

                // 每个黑曜石方块中心都应在中心平面 d = 0.0 上（框体跨 d ∈ [-0.5, +0.5]）
                for (BlockPos block : obsidian) {
                    double d = geom.signedDistance(new Vector3d(block.getX() + 0.5, block.getY() + 0.5, block.getZ() + 0.5));
                    assertEquals(0.0, d, 1e-9, "黑曜石门框方块中心必须落在 .500 门平面上");
                }

                // 双面自适应验证：从另一侧观察时 facing(oppositeEye) 必须自动翻转法向
                Vector3d oppositeEye = new Vector3d(minX + w * 0.5, minY + h * 0.5,
                        playerZ > zPlane ? zPlane - 4.0 : zPlane + 4.0);
                PortalGeometry backFacing = geom.facing(oppositeEye);
                assertTrue(backFacing.signedDistance(oppositeEye) > 0.0,
                        "背面观察时双面自适应几何必须使观察者位于正侧");
                assertEquals(-geom.normal().z, backFacing.normal().z, 1e-9);
            }
        }
    }

    @Test
    void rejectsOpenFrameOrObstructedInterior() {
        Set<BlockPos> unclosed = verticalFrameXY(1, 2, 65, 67, 10, true);
        unclosed.remove(new BlockPos(2, 68, 10)); // 缺一块顶梁
        assertTrue(ObsidianFrameScanner.scan(
                classifier(unclosed, Set.of()), OVERWORLD,
                new BlockPos(1, 64, 10), Direction.UP,
                new Vector3d(2.0, 66.0, 14.0), new Vector3d(0.0, 0.0, -1.0)).isEmpty());

        Set<BlockPos> closed = verticalFrameXY(1, 2, 65, 67, 10, true);
        Set<BlockPos> solidInside = Set.of(new BlockPos(2, 66, 10)); // 门孔内堵着实心方块
        assertTrue(ObsidianFrameScanner.scan(
                classifier(closed, solidInside), OVERWORLD,
                new BlockPos(1, 64, 10), Direction.UP,
                new Vector3d(2.0, 66.0, 14.0), new Vector3d(0.0, 0.0, -1.0)).isEmpty());
    }
}

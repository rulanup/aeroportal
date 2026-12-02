package com.aeroportal.portal;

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
        // 平面落在黑曜石中心 z = 10.5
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
        assertEquals(60.5, door.origin().y, 1e-9);
        Vector3d normal = new Vector3d(door.axisW()).cross(door.axisH()).normalize();
        assertEquals(1.0, normal.y, 1e-9);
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

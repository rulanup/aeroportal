package com.aeroportal.compat.create;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.PortalTransform;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

/**
 * 跨门动能配对的纯几何验证（不加载世界、不装 Create）。
 *
 * <p>两扇门对应的门洞方块格被当作同一块空间，按局部单元做共面反射
 * {@code (u, v) → (w - 1 - u, v)}。反射行列式为 -1，角速度按赝矢量变换 {@code ω' = -M·ω}，
 * 所以倍率公式里有一个额外的负号。
 */
class PortalKineticIndexTest {

    private static final Vector3d W_X = new Vector3d(1, 0, 0);
    private static final Vector3d W_Z = new Vector3d(0, 0, 1);
    private static final Vector3d W_NEG_Z = new Vector3d(0, 0, -1);
    private static final Vector3d H_Y = new Vector3d(0, 1, 0);

    private static PortalGeometry wallDoor(double z) {
        return new PortalGeometry(new Vector3d(0, 0, z), W_X, H_Y, 2, 3);
    }

    /** 朝向 +X 的门（axisW 取 -Z 才能让叉积法向落在 +X）。 */
    private static PortalGeometry eastDoor(double x) {
        return new PortalGeometry(new Vector3d(x, 0, 0), W_NEG_Z, H_Y, 2, 3);
    }

    @Test
    void cavityCellMapsToOppositeCavityCell() {
        Map<BlockPos, PortalKineticIndex.Coupling> index = new HashMap<>();
        PortalKineticIndex.indexOne(index, wallDoor(0), wallDoor(16));

        // d = -0.5 那一层就是内腔（门框层里被掏空的那格）
        assertEquals(new BlockPos(1, 0, 15), index.get(new BlockPos(0, 0, -1)).partner());
        assertEquals(new BlockPos(0, 0, 15), index.get(new BlockPos(1, 0, -1)).partner());
        // 竖直方向不镜像
        assertEquals(new BlockPos(1, 2, 15), index.get(new BlockPos(0, 2, -1)).partner());
    }

    @Test
    void frontCellIsNoLongerCoupled() {
        Map<BlockPos, PortalKineticIndex.Coupling> index = new HashMap<>();
        PortalKineticIndex.indexOne(index, wallDoor(0), wallDoor(16));

        // 门前那格（d = +0.5）不再参与配对——这正是本次改造要腾空的位置
        assertNull(index.get(new BlockPos(0, 0, 0)));
        assertNull(index.get(new BlockPos(1, 0, 0)));
    }

    @Test
    void cavityIndexIsSymmetric() {
        Map<BlockPos, PortalKineticIndex.Coupling> index = new HashMap<>();
        PortalKineticIndex.indexOne(index, wallDoor(0), wallDoor(16));
        PortalKineticIndex.indexOne(index, wallDoor(16), wallDoor(0));

        BlockPos a = new BlockPos(0, 0, -1);
        BlockPos b = index.get(a).partner();
        assertEquals(a, index.get(b).partner());
    }

    @Test
    void centeredCavityCellsMapAcrossOppositeFacingDoors() {
        PortalGeometry facingPositiveZ = new PortalGeometry(
                new Vector3d(0, 0, 10.5), W_X, H_Y, 2, 3);
        PortalGeometry facingNegativeZ = new PortalGeometry(
                new Vector3d(2, 0, 26.5), new Vector3d(-1, 0, 0), H_Y, 2, 3);
        Map<BlockPos, PortalKineticIndex.Coupling> index = new HashMap<>();

        PortalKineticIndex.indexOne(index, facingPositiveZ, facingNegativeZ);
        PortalKineticIndex.indexOne(index, facingNegativeZ, facingPositiveZ);

        BlockPos cavityA = new BlockPos(0, 0, 10);
        BlockPos cavityB = new BlockPos(0, 0, 26);
        assertNotNull(index.get(cavityA), "source aperture block must be indexed");
        assertEquals(cavityB, index.get(cavityA).partner(),
                "opposite-facing centered doors must pair their actual aperture blocks");
        assertNotNull(index.get(cavityB), "destination aperture block must be indexed in reverse");
        assertEquals(cavityA, index.get(cavityB).partner(),
                "the centered aperture mapping must be bidirectional");
        assertNull(index.get(new BlockPos(0, 0, 27)),
                "the block just outside the destination frame must not be treated as cavity");
    }

    @Test
    void centeredCavityCellCenterMapsExactlyOntoPartnerBlockCenter() {
        PortalGeometry source = new PortalGeometry(
                new Vector3d(0, 0, 10.5), W_X, H_Y, 2, 3);
        PortalGeometry destination = new PortalGeometry(
                new Vector3d(2, 0, 26.5), new Vector3d(-1, 0, 0), H_Y, 2, 3);
        BlockPos sourceCell = new BlockPos(0, 1, 10);
        BlockPos destinationCell = new BlockPos(0, 1, 26);
        Vector3d sourceCenter = new Vector3d(0.5, 1.5, 10.5);
        Map<BlockPos, PortalKineticIndex.Coupling> index = new HashMap<>();
        PortalKineticIndex.indexOne(index, source, destination);

        Vector3d mappedCenter = PortalTransform.mapPosition(source, destination, sourceCenter);
        Vector3d destinationLocal = destination.toLocal(mappedCenter);
        PortalKineticIndex.Coupling coupling = index.get(sourceCell);

        assertNotNull(coupling);
        assertEquals(destinationCell, coupling.partner());
        assertEquals(destinationCell, BlockPos.containing(mappedCenter.x, mappedCenter.y, mappedCenter.z));
        assertEquals(1.5, destinationLocal.x, 1.0e-9);
        assertEquals(1.5, destinationLocal.y, 1.0e-9);
        assertEquals(0.0, destinationLocal.z, 1.0e-9,
                "a centered aperture cell must remain on the destination portal plane");
        assertEquals(1.0F, coupling.modifier(Direction.Axis.Z, Direction.Axis.Z), 1.0e-6F,
                "the centered opposite-facing normal shaft must retain its mapped rotation sign");
    }

    @Test
    void centeredEastWestApertureMapsShaftsToTheMatchingLoadedAxis() {
        PortalGeometry source = new PortalGeometry(
                new Vector3d(10.5, 0, 0), W_NEG_Z, H_Y, 2, 3);
        PortalGeometry destination = new PortalGeometry(
                new Vector3d(26.5, 0, 2), W_Z, H_Y, 2, 3);
        BlockPos sourceCell = new BlockPos(10, 1, -1);
        BlockPos expectedPartner = new BlockPos(26, 1, 3);
        Map<BlockPos, PortalKineticIndex.Coupling> index = new HashMap<>();

        PortalKineticIndex.indexOne(index, source, destination);
        PortalKineticIndex.indexOne(index, destination, source);

        PortalKineticIndex.Coupling forward = index.get(sourceCell);
        PortalKineticIndex.Coupling reverse = index.get(expectedPartner);
        assertNotNull(forward, "centered east-west source shaft must be indexed");
        assertEquals(expectedPartner, forward.partner());
        assertNotNull(reverse, "centered east-west partner shaft must also be indexed");
        assertEquals(sourceCell, reverse.partner());
        assertEquals(1.0F, forward.modifier(Direction.Axis.X, Direction.Axis.X), 1.0e-6F,
                "normal-axis shafts across the centered east-west door pair must connect");
        assertEquals(1.0F, reverse.modifier(Direction.Axis.X, Direction.Axis.X), 1.0e-6F,
                "the reverse centered east-west coupling must remain nonzero");
    }

    @Test
    void coaxialShaftThroughTheDoorwayKeepsRigidSign() {
        Map<BlockPos, PortalKineticIndex.Coupling> index = new HashMap<>();
        PortalKineticIndex.indexOne(index, wallDoor(0), wallDoor(16));

        PortalKineticIndex.Coupling coupling = index.get(new BlockPos(0, 0, -1));

        // 穿过门洞的轴（法向 Z）：反射下 ω' = -M·ω，M·Z = Z ⇒ -1。
        // 与 v1 刚体映射的结论一致：这是"同一根刚性轴"的正确符号。
        assertEquals(-1.0F, coupling.modifier(Direction.Axis.Z, Direction.Axis.Z), 1.0e-6F);
        // 平面内的轴（X 是镜像轴的法向、Y 在镜面内）符号不同，这是反射与旋转的本质差别
        assertEquals(1.0F, coupling.modifier(Direction.Axis.X, Direction.Axis.X), 1.0e-6F);
        assertEquals(-1.0F, coupling.modifier(Direction.Axis.Y, Direction.Axis.Y), 1.0e-6F);
    }

    @Test
    void ninetyDegreePairMapsAxisAndKeepsMagnitude() {
        Map<BlockPos, PortalKineticIndex.Coupling> index = new HashMap<>();
        PortalKineticIndex.indexOne(index, wallDoor(0), eastDoor(8));

        PortalKineticIndex.Coupling coupling = index.get(new BlockPos(0, 0, -1));
        assertNotNull(coupling);
        // 墙门 → 90° 转向门：源侧 X 轴映射到目标侧 +Z
        assertEquals(-1.0F, coupling.modifier(Direction.Axis.X, Direction.Axis.Z), 1.0e-6F);
        assertEquals(-1.0F, coupling.modifier(Direction.Axis.Y, Direction.Axis.Y), 1.0e-6F);
        assertEquals(-1.0F, coupling.modifier(Direction.Axis.Z, Direction.Axis.X), 1.0e-6F);
    }

    @Test
    void mismatchedAxisIsRefusedInsteadOfForced() {
        Map<BlockPos, PortalKineticIndex.Coupling> index = new HashMap<>();
        PortalKineticIndex.indexOne(index, wallDoor(0), eastDoor(8));

        PortalKineticIndex.Coupling coupling = index.get(new BlockPos(0, 0, -1));

        assertEquals(0.0F, coupling.modifier(Direction.Axis.X, Direction.Axis.X), 1.0e-6F);
        assertEquals(0.0F, coupling.modifier(Direction.Axis.Z, Direction.Axis.Z), 1.0e-6F);
        assertEquals(0.0F, coupling.modifier(Direction.Axis.Y, Direction.Axis.X), 1.0e-6F);
    }

    @Test
    void modifierIsAlwaysPlusOrMinusOneOrZero() {
        PortalGeometry src = wallDoor(0);
        for (double offset : new double[]{8.0, -8.0}) {
            for (boolean east : new boolean[]{true, false}) {
                PortalGeometry dst = east ? eastDoor(offset) : wallDoor(offset);
                Map<BlockPos, PortalKineticIndex.Coupling> index = new HashMap<>();
                PortalKineticIndex.indexOne(index, src, dst);
                for (PortalKineticIndex.Coupling coupling : index.values()) {
                    for (Direction.Axis from : Direction.Axis.values()) {
                        for (Direction.Axis to : Direction.Axis.values()) {
                            float modifier = coupling.modifier(from, to);
                            assertTrue(modifier == 0.0F || Math.abs(Math.abs(modifier) - 1.0F) < 1.0e-6F,
                                    "modifier must be 0 or ±1, got " + modifier);
                        }
                    }
                }
            }
        }
    }

    @Test
    void crossDimensionLinksAreNotSupported() {
        PortalEndpoint a = PortalEndpoint.world(new Vector3d(0, 0, 0), W_X, H_Y, 2, 3);
        PortalEndpoint b = PortalEndpoint.world(new Vector3d(0, 0, 16), W_X, H_Y, 2, 3);
        PortalLink link = PortalLink.of(UUID.randomUUID(), a, b, overworld(), nether());

        assertFalse(PortalKineticIndex.supported(link));
    }

    @Test
    void subLevelLinksAreNotSupported() {
        PortalEndpoint a = PortalEndpoint.world(new Vector3d(0, 0, 0), W_X, H_Y, 2, 3);
        PortalEndpoint b = PortalEndpoint.onSubLevel(UUID.randomUUID(),
                new Vector3d(0, 0, 0), W_X, H_Y, 2, 3);
        PortalLink link = PortalLink.of(UUID.randomUUID(), a, b, overworld(), overworld());

        assertFalse(PortalKineticIndex.supported(link));
    }

    @Test
    void sameDimensionWorldLinksAreSupported() {
        PortalEndpoint a = PortalEndpoint.world(new Vector3d(0, 0, 0), W_X, H_Y, 2, 3);
        PortalEndpoint b = PortalEndpoint.world(new Vector3d(0, 0, 16), W_X, H_Y, 2, 3);
        PortalLink link = PortalLink.of(UUID.randomUUID(), a, b, overworld(), overworld());

        assertTrue(PortalKineticIndex.supported(link));
    }

    private static ResourceKey<Level> overworld() {
        return ResourceKey.create(Registries.DIMENSION, ResourceLocation.parse("minecraft:overworld"));
    }

    private static ResourceKey<Level> nether() {
        return ResourceKey.create(Registries.DIMENSION, ResourceLocation.parse("minecraft:the_nether"));
    }
}

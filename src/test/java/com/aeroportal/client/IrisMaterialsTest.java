package com.aeroportal.client;

import net.minecraft.client.renderer.RenderType;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class IrisMaterialsTest {
    @Test void packsSignedMaterialAndSectionPositionIndependently() {
        for (int id : new int[] {-1, 0, 5004, 10020, 32767}) {
            for (boolean fluid : new boolean[] {false, true}) {
                int packed = IrisMaterials.pack(id, fluid, 20481033, -59, 20481034);
                assertEquals(id, IrisMaterials.id(packed));
                assertEquals(fluid ? 1 : -1, IrisMaterials.type(packed));
                assertEquals(9, IrisMaterials.x(packed));
                assertEquals(5, IrisMaterials.y(packed));
                assertEquals(10, IrisMaterials.z(packed));
            }
        }
    }

    @Test void mapsAllFiveTerrainLayersToIrisWorldPhases() {
        assertEquals("TERRAIN_SOLID", IrisMaterials.phase(RenderType.solid()));
        assertEquals("TERRAIN_CUTOUT", IrisMaterials.phase(RenderType.cutout()));
        assertEquals("TERRAIN_CUTOUT_MIPPED", IrisMaterials.phase(RenderType.cutoutMipped()));
        assertEquals("TERRAIN_TRANSLUCENT", IrisMaterials.phase(RenderType.translucent()));
        assertEquals("TRIPWIRE", IrisMaterials.phase(RenderType.tripwire()));
    }
}

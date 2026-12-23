package com.aeroportal.compat.sodium;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Set;
import org.junit.jupiter.api.Test;

class SodiumVersionTest {
    @Test
    void rebuildSchedulingHookOnlyAppliesToTheAuditedSectionLifecycles() {
        assertFalse(SodiumVersion.ABSENT.applies("SectionJobsMixin"));
        assertFalse(SodiumVersion.UNKNOWN.applies("SectionJobsMixin"));
        assertTrue(SodiumVersion.LEGACY.applies("SectionJobsMixin"));
        assertTrue(SodiumVersion.MODERN.applies("SectionJobsMixin"));
    }

    @Test
    void optionalGateRejectsOtherGamesAndUnauditedAbis() {
        assertEquals(SodiumVersion.ABSENT, SodiumVersion.detect(null));
        assertFalse(SodiumVersion.ABSENT.applies("WorldRendererAccess"));
        for (String version : Set.of("", "0.8.12-alpha.2+mc1.21.1", "0.8.12+mc1.21.4",
                "0.8.15+mc1.21.1", "0.6.9+mc1.21.1", "0.8.120")) {
            assertEquals(SodiumVersion.UNKNOWN, SodiumVersion.detect(version), version);
            assertFalse(SodiumVersion.detect(version).applies("SodiumWorldRendererMixin"));
        }
    }

    @Test
    void onlyModernBuildHasCachedBatchesAndTwoArgumentListMethods() {
        for (String suffix : Set.of("", "+mc1.21.1")) {
            SodiumVersion legacy = SodiumVersion.detect("0.6.13" + suffix);
            SodiumVersion modern = SodiumVersion.detect("0.8.12" + suffix);
            assertTrue(legacy.applies("SectionManagerAccess"));
            assertTrue(modern.applies("SectionManagerAccess"));
            assertFalse(legacy.applies("ModernListAccess"));
            assertFalse(legacy.applies("ModernRegionMixin"));
            assertTrue(modern.applies("ModernRegionMixin"));
            assertTrue(modern.applies("ModernListAccess"));
        }
    }

    @Test
    void entityCullingRequiresBothAuditedMods() {
        String name = "EntityCullingViewMixin";
        assertFalse(SodiumVersion.ABSENT.applies(name, "1.10.5"));
        assertFalse(SodiumVersion.UNKNOWN.applies(name, "1.10.5"));
        for (var v : Set.of(SodiumVersion.LEGACY, SodiumVersion.MODERN)) {
            assertFalse(v.applies(name));
            assertFalse(v.applies(name, "1.10.4"));
            assertFalse(v.applies(name, "1.10.5-beta"));
            assertTrue(v.applies(name, "1.10.5"));
            assertTrue(v.applies("SodiumWorldRendererMixin", "1.10.4"));
        }
    }

    @Test
    void missingDependencyDoesNotLinkOptionalClasses() {
        assertFalse(SodiumCompat.installed());
        assertNull(SodiumView.open(null, null));
        SodiumView.release();
    }

    @Test
    void testExactSectionOwnershipAcrossNegativeHeightAndChunkBoundaries() {
        var view = new SodiumView() {
            @Override public boolean built(int cx, int sy, int cz) {
                return cx == -2 && cz == 0 && sy >= -4 && sy <= 0;
            }
            @Override public boolean missingSections() { return true; }
            @Override public void close() {}
        };
        assertTrue(view.covers(-2, 0, -64, 16));
        assertFalse(view.covers(-2, 0, -64, 17));
        assertFalse(view.covers(-2, 0, -65, 16));
        assertFalse(view.covers(-1, 0, -64, 16));
    }
}

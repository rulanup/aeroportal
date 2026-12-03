package com.aeroportal.teleport;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/** Tests collection bounds and scope cleanup, not real traversal performance. */
@ResourceLock("aeroportal.traversalDiagnostics")
class PortalPerformanceDiagnosticsTest {
    private static final String PROPERTY = "aeroportal.traversalDiagnostics";
    private String previous;

    @BeforeEach
    void rememberSwitch() {
        previous = System.getProperty(PROPERTY);
    }

    @AfterEach
    void restoreSwitch() {
        if (previous == null) System.clearProperty(PROPERTY);
        else System.setProperty(PROPERTY, previous);
    }

    @Test
    void disabledCallsDoNotRecordOrReturnActiveTimers() {
        assumeFalse("1".equals(System.getenv("AEROPORTAL_TRAVERSAL")));
        System.clearProperty(PROPERTY);
        Map<String, ?> before = PortalPerformanceDiagnostics.snapshot();
        assertEquals(0L, PortalPerformanceDiagnostics.begin());
        try (var ignored = PortalPerformanceDiagnostics.scope(PortalPerformanceDiagnostics.SERVER_SET_POS)) {
            assertFalse(PortalPerformanceDiagnostics.inScope(PortalPerformanceDiagnostics.SERVER_SET_POS));
        }
        PortalPerformanceDiagnostics.end(PortalPerformanceDiagnostics.SERVER_SET_POS, 0L);
        assertEquals(before, PortalPerformanceDiagnostics.snapshot());
    }

    @Test
    void retainedSamplesStayBoundedWhileTotalCountContinuesAndUnknownLabelsDoNotGrowTheMap() {
        System.setProperty(PROPERTY, "true");
        Map<String, ?> before = PortalPerformanceDiagnostics.snapshot();
        long countBefore = metric(before, PortalPerformanceDiagnostics.CLIENT_SET_POS, "count");
        for (int i = 0; i < 600; i++) {
            long started = PortalPerformanceDiagnostics.begin();
            PortalPerformanceDiagnostics.end(PortalPerformanceDiagnostics.CLIENT_SET_POS, started);
            long unknown = PortalPerformanceDiagnostics.begin();
            PortalPerformanceDiagnostics.end("unregistered-" + i, unknown);
        }
        Map<String, ?> after = PortalPerformanceDiagnostics.snapshot();
        assertEquals(before.keySet(), after.keySet());
        assertEquals(countBefore + 600, metric(after, PortalPerformanceDiagnostics.CLIENT_SET_POS, "count"));
        assertEquals(256L, metric(after, PortalPerformanceDiagnostics.CLIENT_SET_POS, "sampleCount"));
        assertTrue(metric(after, PortalPerformanceDiagnostics.CLIENT_SET_POS, "maxNanos")
                >= metric(after, PortalPerformanceDiagnostics.CLIENT_SET_POS, "p95Nanos"));
        assertTrue(metric(after, PortalPerformanceDiagnostics.CLIENT_SET_POS, "p95Nanos")
                >= metric(after, PortalPerformanceDiagnostics.CLIENT_SET_POS, "p50Nanos"));
    }

    @Test
    void boundedNestedScopesRecoverAfterOverflowAndExceptionWithoutLeavingSetPosContext() {
        System.setProperty(PROPERTY, "true");
        long countBefore = metric(PortalPerformanceDiagnostics.snapshot(),
                PortalPerformanceDiagnostics.SERVER_SET_POS, "count");
        IllegalStateException expected = new IllegalStateException("native failure");
        IllegalStateException actual = assertThrows(IllegalStateException.class, () -> {
            try (var ignored = PortalPerformanceDiagnostics.scope(PortalPerformanceDiagnostics.SERVER_SET_POS)) {
                List<Long> nested = new ArrayList<>();
                for (int i = 0; i < 31; i++) nested.add(PortalPerformanceDiagnostics.begin());
                assertEquals(0L, PortalPerformanceDiagnostics.begin(), "depth beyond 32 must be dropped");
                for (int i = nested.size() - 1; i >= 0; i--) {
                    PortalPerformanceDiagnostics.end(PortalPerformanceDiagnostics.VISIBLE_SORT, nested.get(i));
                }
                assertTrue(PortalPerformanceDiagnostics.inScope(PortalPerformanceDiagnostics.SERVER_SET_POS));
                throw expected;
            }
        });
        assertSame(expected, actual);
        assertFalse(PortalPerformanceDiagnostics.inScope(PortalPerformanceDiagnostics.SERVER_SET_POS));
        long next = PortalPerformanceDiagnostics.begin();
        assertNotEquals(0L, next, "exception cleanup must release all timer slots");
        PortalPerformanceDiagnostics.end(PortalPerformanceDiagnostics.VISIBLE_SORT, next);
        assertEquals(countBefore + 1, metric(PortalPerformanceDiagnostics.snapshot(),
                PortalPerformanceDiagnostics.SERVER_SET_POS, "count"));
    }

    private static long metric(Map<String, ?> snapshot, String phase, String metric) {
        return ((Number) ((Map<?, ?>) snapshot.get(phase)).get(metric)).longValue();
    }
}

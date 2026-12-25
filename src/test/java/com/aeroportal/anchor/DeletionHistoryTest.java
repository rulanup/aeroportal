package com.aeroportal.anchor;

import com.aeroportal.anchor.AnchorMath.Issue;
import com.aeroportal.anchor.AnchorPlan.Side;
import com.aeroportal.data.PortalSavedData;
import com.aeroportal.portal.PortalLink;
import java.util.List;
import java.util.UUID;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class DeletionHistoryTest {
    private final PortalSavedData store = new PortalSavedData();
    private final UUID user = UUID.randomUUID();
    private final UUID other = UUID.randomUUID();
    private final UUID pair = UUID.randomUUID();
    private final PortalLink forward;
    private final PortalLink reverse;

    DeletionHistoryTest() {
        var a = Side.start(Level.OVERWORLD, null, Vec3.ZERO).shape(new Vec3(2, 0, 0), new Vec3(0, 3, 0));
        var b = Side.start(Level.NETHER, null, new Vec3(1, 20, 2)).shape(a.width(), a.height());
        forward = new PortalLink(UUID.randomUUID(), pair, a.endpoint(), b.endpoint(), a.dimension(), b.dimension());
        reverse = new PortalLink(UUID.randomUUID(), pair, b.endpoint(), a.endpoint(), b.dimension(), a.dimension());
        store.put(forward);
        store.put(reverse);
        store.setOwner(forward.id(), user);
        store.rename(forward.id(), "矿井");
    }

    @Test
    void onlyOperatorCanRestoreLegacyOrMixedOwnershipGroup() {
        var legacy = List.of(store.snapshot(forward), store.snapshot(reverse));
        store.setOwner(reverse.id(), other);
        var mixed = List.of(store.snapshot(forward), store.snapshot(reverse));
        store.removeByPairId(pair);
        for (var removed : List.of(legacy, mixed)) {
            assertEquals(Issue.DENIED, DeletionHistory.checkRecords(store, user, false, removed, List.of()));
            assertEquals(Issue.OK, DeletionHistory.checkRecords(store, user, true, removed, List.of()));
        }
        store.put(forward);
        assertEquals(Issue.STALE, DeletionHistory.checkRecords(store, user, true, mixed, List.of()));
    }

    @Test
    void undoPreservesRenamedPeerAndRejectsPeerReplacementOrReassignment() {
        store.setOwner(reverse.id(), user);
        var removed = List.of(store.snapshot(forward));
        var kept = List.of(store.snapshot(reverse));
        store.remove(forward.id());
        assertTrue(store.rename(reverse.id(), "Return"));
        assertEquals(Issue.DENIED, DeletionHistory.checkRecords(store, other, false, removed, kept));
        assertEquals(Issue.OK, DeletionHistory.checkRecords(store, user, false, removed, kept));
        assertTrue(store.restore(removed));
        assertEquals("Return", store.name(reverse.id()));
        assertEquals("矿井", store.name(forward.id()));
        store.remove(forward.id());
        store.setOwner(reverse.id(), other);
        assertEquals(Issue.STALE, DeletionHistory.checkRecords(store, user, false, removed, kept));
        store.remove(reverse.id());
        assertEquals(Issue.STALE, DeletionHistory.checkRecords(store, user, false, removed, kept));
        var replacement = new PortalLink(UUID.randomUUID(), pair, reverse.a(), reverse.b(), reverse.dimA(), reverse.dimB());
        store.put(replacement);
        store.setOwner(replacement.id(), user);
        assertEquals(Issue.STALE, DeletionHistory.checkRecords(store, user, false, removed, kept));
    }
}

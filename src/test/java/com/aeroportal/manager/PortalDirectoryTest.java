package com.aeroportal.manager;

import com.aeroportal.data.PortalSavedData;
import com.aeroportal.manager.ManagerProtocol.Cavities;
import com.aeroportal.manager.ManagerProtocol.Filter;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.Pose;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.world.level.Level;
import org.joml.Quaterniond;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PortalDirectoryTest {
    private final PortalSavedData data = new PortalSavedData();
    private final UUID user = UUID.randomUUID(), other = UUID.randomUUID(), frame = UUID.randomUUID();
    private final PortalEndpoint fixed = PortalEndpoint.world(new Vector3d(3, 64, -8),
            new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
    private final PortalEndpoint moving = PortalEndpoint.onSubLevel(frame, new Vector3d(8, 9, 12),
            new Vector3d(0, 0, 1), new Vector3d(0, 1, 0), 4, 2);

    private UUID add(PortalLink link, UUID owner, String name) {
        data.put(link);
        data.setOwner(link.id(), owner);
        if (!name.isEmpty()) assertTrue(data.rename(link.id(), name));
        return link.id();
    }

    private UUID single(UUID owner, String name) {
        return add(new PortalLink(UUID.randomUUID(), fixed, moving, Level.OVERWORLD, Level.OVERWORLD), owner, name);
    }

    private PortalDirectory view() { return new PortalDirectory(data, user, false, ignored -> Optional.empty()); }

    @Test void accessChecksPrecedeSearchTotalsPeerNamesAndFrameResolution() {
        UUID mine = single(user, "码头"), hidden = single(other, "Secret"), legacy = single(null, "Old");
        UUID pair = UUID.randomUUID();
        UUID first = add(new PortalLink(UUID.randomUUID(), pair, fixed, moving, Level.OVERWORLD, Level.NETHER), user, "Mixed");
        UUID last = add(new PortalLink(UUID.randomUUID(), pair, moving, fixed, Level.NETHER, Level.OVERWORLD), other, "Secret");
        var calls = new AtomicInteger();
        var directory = new PortalDirectory(data, user, false, ignored -> { calls.incrementAndGet(); return Optional.empty(); });
        for (var id : java.util.List.of(hidden, legacy, first, last)) assertNull(directory.get(id));
        assertEquals(0, directory.page("secret", Filter.ALL, Level.OVERWORLD, 0, 4).total());
        assertEquals(0, directory.page(pair.toString(), Filter.ALL, Level.OVERWORLD, 0, 4).total());
        var page = directory.page("", Filter.ALL, Level.OVERWORLD, 0, 4);
        assertEquals(1, page.total());
        assertEquals(mine, page.entries().getFirst().id());
        assertEquals(1, calls.get());
        var admin = new PortalDirectory(data, other, true, ignored -> Optional.empty());
        assertEquals(5, admin.page("", Filter.ALL, Level.OVERWORLD, 0, 4).total());
        assertEquals("Secret", admin.describe(admin.get(first)).peerName());
    }

    @Test void pagesClampAfterRemovalAndPreserveServerOrder() {
        for (int i = 0; i < 8; i++) single(user, "Dock " + i);
        UUID last = single(user, "Dock 北");
        var directory = view();
        var page = directory.page("  DOck ", Filter.ALL, Level.OVERWORLD, Integer.MAX_VALUE, 4);
        assertEquals(2, page.index());
        assertEquals(9, page.total());
        assertEquals(1, page.entries().size());
        assertEquals(last, page.entries().getFirst().id());
        assertEquals(1, directory.page("北", Filter.ALL, Level.OVERWORLD, 0, 4).total());
        assertEquals(1, directory.page(last.toString(), Filter.ALL, Level.OVERWORLD, 0, 4).total());
        assertEquals(9, directory.page("overworld", Filter.ONE_WAY, Level.OVERWORLD, 0, 4).total());
        data.remove(last);
        assertEquals(1, view().page("", Filter.ALL, Level.OVERWORLD, 2, 4).index());
        assertEquals(0, view().page("", Filter.HERE, Level.NETHER, 2, 4).index());
    }

    @Test void filtersDistinguishEntrancesAndMovingDestinations() {
        var pair = UUID.randomUUID();
        var id = add(new PortalLink(UUID.randomUUID(), pair, fixed, moving, Level.OVERWORLD, Level.NETHER), user, "A");
        var peer = add(new PortalLink(UUID.randomUUID(), pair, moving, fixed, Level.NETHER, Level.OVERWORLD), user, "B");
        add(new PortalLink(UUID.randomUUID(), fixed, fixed, Level.END, Level.END), user, "");
        var directory = view();
        assertEquals(2, directory.page(pair.toString().substring(0, 8), Filter.PAIRED, Level.OVERWORLD, 0, 4).total());
        for (var filter : java.util.List.of(Filter.PAIRED, Filter.MOVING, Filter.CROSS_DIMENSION))
            assertEquals(2, directory.page("", filter, Level.OVERWORLD, 0, 4).total());
        assertEquals(1, directory.page("", Filter.ONE_WAY, Level.OVERWORLD, 0, 4).total());
        var page = directory.page("", Filter.HERE, Level.OVERWORLD, 0, 4);
        assertEquals(1, page.total());
        var entry = page.entries().getFirst();
        assertEquals(id, entry.id());
        assertEquals(peer, entry.peer());
        assertEquals("B", entry.peerName());
        assertEquals(4, entry.source().x());
        assertEquals(65.5, entry.source().y());
        assertTrue(entry.source().resolved());
        assertEquals(frame, entry.destination().frame());
        assertFalse(entry.destination().resolved());
        assertEquals(14, entry.destination().z());
        var ship = new Pose(new Vector3d(100, 200, 300), new Quaterniond().rotateY(Math.PI / 2));
        var moved = new PortalDirectory(data, user, false, ignored -> Optional.of(ship));
        var end = moved.describe(moved.get(peer)).source();
        assertTrue(end.resolved());
        assertEquals(114, end.x(), 1e-7);
        assertEquals(210, end.y(), 1e-7);
        assertEquals(292, end.z(), 1e-7);
    }

    @Test void previewIsSingleUseAndBoundToTheObservedRecord() {
        var id = single(user, "Original");
        var session = new ManagerServer.Session();
        var row = view().get(id);
        var token = session.preview(1, row, true, Cavities.NONE);
        assertNull(session.consume(601, row, token));
        token = session.preview(602, row, true, Cavities.NONE);
        assertNull(session.consume(603, row, UUID.randomUUID()));
        assertNull(session.consume(604, row, token));
        token = session.preview(605, row, true, Cavities.NONE);
        data.rename(id, "Renamed");
        assertNull(session.consume(606, view().get(id), token));
        var renamed = view().get(id);
        token = session.preview(607, renamed, true, Cavities.NONE);
        assertNotNull(session.consume(608, renamed, token));
        assertNull(session.consume(609, renamed, token));
    }

    @Test void previewWarnsOnlyAboutAtRiskAperturesWithoutDisclosingHiddenLinks() {
        var exit = PortalEndpoint.world(new Vector3d(32, 70, 16), fixed.axisW(), fixed.axisH(), 2, 3);
        var pair = UUID.randomUUID();
        var dim = Level.OVERWORLD;
        var first = add(new PortalLink(UUID.randomUUID(), pair, fixed, exit, dim, dim), user, "");
        var back = add(new PortalLink(UUID.randomUUID(), pair, exit, fixed, dim, dim), user, "");
        var directory = view();
        assertEquals(Cavities.NONE, directory.cavities(directory.get(first), true));
        assertEquals(Cavities.BOTH, directory.cavities(directory.get(first), false));
        var copy = add(new PortalLink(UUID.randomUUID(), moving, exit, dim, dim), other, "private");
        directory = view();
        assertEquals(Cavities.BOTH, directory.cavities(directory.get(first), false));
        data.setOwner(copy, user);
        directory = view();
        assertEquals(Cavities.SOURCE, directory.cavities(directory.get(first), false));
        assertEquals(Cavities.DESTINATION, directory.cavities(directory.get(back), false));
        assertEquals(Cavities.NONE, directory.cavities(directory.get(copy), true));
    }

    @Test void requestsCannotReplayOrScanWithoutBound() {
        var session = new ManagerServer.Session();
        for (int i = 1; i <= 12; i++) assertTrue(session.accept(i, 20));
        assertFalse(session.accept(13, 20));
        assertFalse(session.accept(13, 40));
        assertTrue(session.accept(14, 40));
    }
}

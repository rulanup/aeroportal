package com.aeroportal.manager;

import com.aeroportal.data.PortalSavedData;
import com.aeroportal.data.PortalSavedData.OwnedLink;
import com.aeroportal.manager.ManagerProtocol.Cavities;
import com.aeroportal.manager.ManagerProtocol.End;
import com.aeroportal.manager.ManagerProtocol.Entry;
import com.aeroportal.manager.ManagerProtocol.Filter;
import com.aeroportal.portal.FrameSpace;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalFrameProvider;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.PortalLinkManager;
import com.aeroportal.portal.PortalLinkManager.Aperture;
import com.aeroportal.portal.PortalRemovalService;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import org.joml.Vector3d;

/** A request-local view. Search, totals, peer labels and direct lookups all use the same access check. */
final class PortalDirectory {
    private final Map<UUID, Row> visible = new LinkedHashMap<>();
    private final PortalFrameProvider frames;

    PortalDirectory(PortalSavedData store, UUID user, boolean operator, PortalFrameProvider frames) {
        this.frames = frames;
        var links = store.links().values();
        var groups = links.stream().collect(Collectors.groupingBy(PortalLink::pairId));
        for (var link : links) {
            var group = groups.get(link.pairId());
            // A mixed-owner group must not disclose the other endpoint through the peer or the destination.
            if (group.size() > 2 || !store.editable(link.id(), user, operator)) continue;
            OwnedLink peer = null;
            if (group.size() == 2) {
                var other = group.getFirst() == link ? group.getLast() : group.getFirst();
                if (!store.editable(other.id(), user, operator)) continue;
                peer = store.snapshot(other);
            }
            visible.put(link.id(), new Row(store.snapshot(link), peer));
        }
    }

    record Row(OwnedLink source, OwnedLink peer) {
        PortalLink link() { return source.link(); }

        /** A two-end preview cannot describe a malformed group with unrelated endpoints. */
        boolean hasMatchingReturn() {
            return peer != null && link().dimA().equals(peer.link().dimB()) && link().dimB().equals(peer.link().dimA())
                    && link().a().equals(peer.link().b()) && link().b().equals(peer.link().a());
        }

        private boolean matches(String search, Filter filter, ResourceKey<Level> here) {
            PortalLink l = link();
            boolean include = switch (filter) {
                case ALL -> true;
                case HERE -> here.equals(l.dimA());
                case PAIRED -> peer != null;
                case ONE_WAY -> peer == null;
                case MOVING -> l.a().space() instanceof FrameSpace.SubLevel || l.b().space() instanceof FrameSpace.SubLevel;
                case CROSS_DIMENSION -> !l.dimA().equals(l.dimB());
            };
            return include && (search.isEmpty() || source.name().toLowerCase(Locale.ROOT).contains(search)
                    || l.id().toString().contains(search) || l.pairId().toString().contains(search)
                    || l.dimA().location().toString().contains(search)
                    || l.dimB().location().toString().contains(search));
        }
    }

    Row get(UUID id) { return visible.get(id); }

    Cavities cavities(Row row, boolean single) {
        // Consider only visible links here. A hidden link can protect a shared exit during the actual
        // removal, but must never reveal its existence by changing the preview shown to another owner.
        var links = visible.values().stream().map(Row::link).toList();
        var target = row.link();
        var doomed = PortalRemovalService.recordsToRemove(target, links, !single).stream()
                .map(visible::get).map(Row::link).toList();
        var sites = PortalLinkManager.cavityTargets(doomed, links);
        boolean source = sites.contains(new Aperture(target.dimA(), target.a()));
        boolean destination = sites.contains(new Aperture(target.dimB(), target.b()));
        if (source) return destination ? Cavities.BOTH : Cavities.SOURCE;
        return destination ? Cavities.DESTINATION : Cavities.NONE;
    }

    record Page(int index, int total, List<Entry> entries) {}

    Page page(String search, Filter filter, ResourceKey<Level> here, int requested, int size) {
        String query = search.strip().toLowerCase(Locale.ROOT);
        var rows = visible.values().stream().filter(row -> row.matches(query, filter, here)).toList();
        int last = Math.max(0, rows.size() - 1) / size;
        int index = Math.clamp(requested, 0, last);
        // Only resolve Sable poses for the requested page, never for unrelated or hidden links.
        var entries = rows.stream().skip((long) index * size).limit(size).map(this::describe).toList();
        return new Page(index, rows.size(), entries);
    }

    Entry describe(Row row) {
        PortalLink link = row.link();
        var peer = row.peer();
        return new Entry(link.id(), row.source().name(), end(link.dimA(), link.a()), end(link.dimB(), link.b()),
                peer == null ? null : peer.link().id(), peer == null ? "" : peer.name());
    }

    private End end(ResourceKey<Level> dimension, PortalEndpoint endpoint) {
        UUID frame = endpoint.space() instanceof FrameSpace.SubLevel sl ? sl.id() : null;
        var center = new Vector3d(endpoint.localOrigin()).fma(endpoint.width() * .5, endpoint.axisW())
                .fma(endpoint.height() * .5, endpoint.axisH());
        boolean resolved = frame == null;
        if (frame != null) {
            var pose = frames.poseOf(endpoint.space());
            if (pose.isPresent()) {
                center = pose.get().transform(center);
                resolved = true;
            }
        }
        return new End(dimension.location().toString(), center.x, center.y, center.z, endpoint.width(),
                endpoint.height(), frame, resolved && center.isFinite());
    }
}

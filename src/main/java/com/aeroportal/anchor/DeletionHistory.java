package com.aeroportal.anchor;

import com.aeroportal.AeroPortals;
import com.aeroportal.anchor.AnchorMath.Issue;
import com.aeroportal.anchor.AnchorPlan.Side;
import com.aeroportal.data.PortalSavedData.OwnedLink;
import com.aeroportal.net.FrameGlow;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.PortalLinkManager;
import com.aeroportal.portal.PortalRemovalService;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

/** Server-only undo. Never reconstruct a link from an item, a client packet or spatial proximity. */
@EventBusSubscriber(modid = AeroPortals.MODID)
public final class DeletionHistory {
    static final long TTL = 5 * 60 * 20;
    private record Entry(long until, List<OwnedLink> removed, List<OwnedLink> survivors,
                         List<PortalFootprint> sites) {}
    private static final Map<UUID, Entry> history = new HashMap<>();

    private DeletionHistory() {}

    private static long now(ServerPlayer player) { return player.server.overworld().getGameTime(); }

    @SubscribeEvent
    public static void stop(ServerStoppingEvent event) { history.clear(); }

    @SubscribeEvent
    public static void tick(ServerTickEvent.Post event) {
        if (!history.isEmpty() && event.getServer().getTickCount() % 20 == 0)
            expire(event.getServer().overworld().getGameTime());
    }

    static void expire(long time) { history.values().removeIf(e -> time >= e.until); }

    static void message(ServerPlayer player, String key) {
        if (player.connection != null)
            player.displayClientMessage(Component.translatable("anchor.aeroportal.delete." + key), true);
    }

    static Issue remove(ServerPlayer player, PortalLinkManager links, PortalLink target, boolean single) {
        var store = links.data();
        UUID user = player.getUUID();
        boolean op = player.hasPermissions(2);
        var group = PortalRemovalService.samePair(target, links.all());
        if (group.size() > 2) return Issue.INVALID;
        var removed = new ArrayList<OwnedLink>();
        var survivors = new ArrayList<OwnedLink>();
        for (UUID id : group) {
            var link = links.get(id).orElseThrow();
            if (single && !id.equals(target.id())) {
                survivors.add(store.snapshot(link));
            } else {
                if (!store.editable(id, user, op)) return Issue.DENIED;
                removed.add(store.snapshot(link));
            }
        }
        var ends = new LinkedHashSet<Side>();
        for (var record : removed) {
            var l = record.link();
            ends.add(Side.of(l.dimA(), l.a()));
            ends.add(Side.of(l.dimB(), l.b()));
        }
        var sites = new ArrayList<PortalFootprint>();
        for (Side side : ends) {
            var site = PortalFootprint.capture(player, links, side, target.pairId());
            if (site == null) return Issue.UNAVAILABLE;
            if (!site.permitted(player)) return Issue.DENIED;
            sites.add(site);
        }
        var outcome = PortalRemovalService.remove(player.server, links, target.id(), !single);
        if (outcome.removedCount() != removed.size()) return Issue.STALE;
        // Clear any prior allowance for cavity blocks that removal just erased.
        sites.forEach(s -> s.afterRemoval(player));
        history.put(user, new Entry(now(player) + TTL, List.copyOf(removed), List.copyOf(survivors), List.copyOf(sites)));
        message(player, removed.size() == 2 ? "both" : survivors.isEmpty() ? "last" : "one");
        for (var r : removed) FrameGlow.transition(player.server, r.link(), false);
        return Issue.OK;
    }

    static Issue restore(ServerPlayer player, PortalLinkManager links) {
        UUID user = player.getUUID();
        Entry entry = history.get(user);
        if (entry == null || now(player) >= entry.until) {
            history.remove(user);
            return Issue.NO_DELETION;
        }
        if (!player.mayBuild() || player.isSpectator()) return Issue.DENIED;
        boolean op = player.hasPermissions(2);
        var store = links.data();
        var pair = entry.removed.getFirst().link().pairId();
        for (var r : entry.removed) {
            if (!op && !user.equals(r.owner())) return Issue.DENIED;
            if (links.get(r.link().id()).isPresent()) return Issue.STALE;
        }
        // In particular, never resurrect a deleted half if its peer was removed, moved,
        // reassigned, rebound, or replaced in the meantime.
        var live = links.all().stream().filter(l -> pair.equals(l.pairId())).map(store::snapshot).toList();
        if (!live.equals(entry.survivors)) return Issue.STALE;
        for (var site : entry.sites) {
            Issue issue = site.validate(player, links, pair);
            if (issue != Issue.OK) return issue;
        }
        for (int i = 0; i < entry.sites.size(); i++) {
            for (int j = 0; j < i; j++) {
                var a = entry.sites.get(i).side();
                var b = entry.sites.get(j).side();
                if (!Objects.equals(a.frame(), b.frame()) && IgnitionFrame.conflicts(a,b,0)) return Issue.OVERLAP;
            }
        }
        if (!links.restore(entry.removed)) return Issue.STALE;
        history.remove(user);
        message(player, entry.removed.size() == 2 ? "restored_pair" : "restored");
        for (var r : entry.removed) FrameGlow.transition(player.server, r.link(), true);
        return Issue.OK;
    }
}

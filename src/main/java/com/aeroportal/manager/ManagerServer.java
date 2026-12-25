package com.aeroportal.manager;

import com.aeroportal.AeroPortals;
import com.aeroportal.AeroPortalsNetwork;
import com.aeroportal.anchor.AnchorMath.Issue;
import com.aeroportal.anchor.DeletionHistory;
import com.aeroportal.compat.IpCompat;
import com.aeroportal.manager.ManagerProtocol.Action;
import com.aeroportal.manager.ManagerProtocol.Cavities;
import com.aeroportal.manager.ManagerProtocol.Entry;
import com.aeroportal.manager.ManagerProtocol.Reply;
import com.aeroportal.manager.ManagerProtocol.Request;
import com.aeroportal.manager.PortalDirectory.Row;
import com.aeroportal.portal.PortalLinkManager;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.PacketDistributor;

/** Handled on the logical server's main thread. A preview belongs to this player entity and connection. */
public final class ManagerServer {
    private static final Map<ServerPlayer, Session> SESSIONS = new WeakHashMap<>();
    private static final String RESULT = "manager.aeroportal.result.";
    private static final String ERROR = "manager.aeroportal.error.";

    private ManagerServer() {}

    public static void handle(ServerPlayer player, Request request) {
        // Do not mutate the directory if the client cannot receive the result.
        if (!AeroPortalsNetwork.accepts(player, Request.TYPE) || !AeroPortalsNetwork.accepts(player, Reply.TYPE)) return;
        PacketDistributor.sendToPlayer(player, apply(player, request));
    }

    /** A short-lived snapshot of the local geometry, ownership, labels and both link IDs. Ship motion is allowed. */
    private record Preview(UUID token, long until, Row row, boolean single, Cavities cavities) {}

    static final class Session {
        private int serial, count;
        private long window;
        private Preview preview;

        boolean accept(int number, long now) {
            if (number <= serial) return false;
            serial = number;
            if (now >= window) {
                window = now + 20;
                count = 0;
            }
            return ++count <= 12;
        }

        UUID preview(long now, Row row, boolean single, Cavities cavities) {
            preview = new Preview(UUID.randomUUID(), now + 30 * 20, row, single, cavities);
            return preview.token();
        }

        Preview consume(long now, Row current, UUID token) {
            Preview saved = preview;
            preview = null;
            return saved != null && saved.token().equals(token) && now < saved.until() && saved.row().equals(current)
                    ? saved : null;
        }
    }

    private static Reply empty(Request r, Issue issue) {
        return new Reply(r.serial(), r.action(), issue.key(), 0, 0, false, List.of(), null, null, Cavities.NONE);
    }

    public static Reply apply(ServerPlayer player, Request r) {
        var links = AeroPortals.links();
        if (links == null || IpCompat.pipelineDelegated()) return empty(r, Issue.UNAVAILABLE);
        if (!player.isAlive() || player.isSpectator() || player.isRemoved()) return empty(r, Issue.DENIED);
        if (r.page() < 0 || r.size() < 1 || r.size() > ManagerProtocol.MAX_ROWS
                || r.search().length() > ManagerProtocol.MAX_SEARCH) return empty(r, Issue.INVALID);
        var session = SESSIONS.computeIfAbsent(player, ignored -> new Session());
        long now = player.server.overworld().getGameTime();
        if (!session.accept(r.serial(), now)) return empty(r, Issue.BUSY);
        if (r.action() != Action.CONFIRM) session.preview = null;
        var directory = directory(player, links);
        var row = directory.get(r.id());
        String message = "";
        Entry target = null;
        UUID token = null;
        Cavities cavities = Cavities.NONE;
        boolean changed = false;
        if (r.action() != Action.LIST && r.action() != Action.LOCATE && !player.mayBuild()) {
            message = Issue.DENIED.key();
        } else if (row == null && r.action() != Action.LIST && r.action() != Action.UNDO && r.action() != Action.CONFIRM) {
            // Identical responses for an unknown UUID and a private UUID.
            message = Issue.DENIED.key();
        } else switch (r.action()) {
            case LIST -> { }
            case UNDO -> {
                Issue issue = DeletionHistory.restore(player, links);
                changed = issue == Issue.OK;
                message = changed ? RESULT + "restored" : issue.key();
            }
            case CONFIRM -> {
                var preview = session.consume(now, row, r.token());
                if (preview == null || preview.cavities() != directory.cavities(row, preview.single())) {
                    message = Issue.STALE.key();
                } else {
                    Issue issue = DeletionHistory.remove(player, links, row.link(), preview.single());
                    changed = issue == Issue.OK;
                    message = changed ? RESULT + "deleted" : issue.key();
                }
            }
            case RENAME -> {
                changed = links.data().rename(r.id(), r.name());
                message = changed ? RESULT + "renamed" : ERROR + "name";
            }
            case LOCATE -> {
                if (!row.link().dimA().equals(player.level().dimension())) message = ERROR + "dimension";
                else {
                    var entry = directory.describe(row);
                    if (!entry.source().resolved()) message = Issue.UNAVAILABLE.key();
                    else target = entry;
                }
            }
            case PREVIEW_ONE, PREVIEW_PAIR -> {
                boolean single = r.action() == Action.PREVIEW_ONE;
                if (!single && !row.hasMatchingReturn()) message = Issue.STALE.key();
                else {
                    target = directory.describe(row);
                    cavities = directory.cavities(row, single);
                    token = session.preview(now, row, single, cavities);
                }
            }
        }
        if (changed) directory = directory(player, links);
        var page = directory.page(r.search(), r.filter(), player.level().dimension(), r.page(), r.size());
        return new Reply(r.serial(), r.action(), message, page.index(), page.total(), DeletionHistory.canUndo(player),
                page.entries(), token, target, cavities);
    }

    private static PortalDirectory directory(ServerPlayer player, PortalLinkManager links) {
        return new PortalDirectory(links.data(), player.getUUID(), player.hasPermissions(2), links.frameProvider());
    }
}

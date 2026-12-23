package com.aeroportal.anchor;

import com.aeroportal.anchor.AnchorMath.Issue;
import com.aeroportal.anchor.AnchorPlan.Side;
import com.aeroportal.block.PortalFrameBlock;
import com.aeroportal.portal.PortalApertureCells;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.PortalLinkManager;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/** Local cells only. No chunk tickets, block entities, inventories or recreated equipment. */
record PortalFootprint(Side side, Map<BlockPos, BlockState> cells, Map<BlockPos, Block> rim,
                       Set<PortalLink> shared) {
    static PortalFootprint capture(ServerPlayer player, PortalLinkManager links, Side side, UUID pair) {
        var level = player.server.getLevel(side.dimension());
        if (level == null || !AnchorMath.valid(side) || AnchorFrame.resolve(side.frame()) == null) return null;
        var e = side.endpoint();
        var g = new PortalGeometry(e.localOrigin(), e.axisW(), e.axisH(), e.width(), e.height());
        var cells = new HashMap<BlockPos, BlockState>();
        var rim = new HashMap<BlockPos, Block>();
        int w = (int)Math.ceil(g.width()), h = (int)Math.ceil(g.height());
        var n = side.facing();
        boolean aligned = Math.abs(AnchorMath.cardinal(n).dot(n)) > 1 - 1e-8;
        double d = side.origin().dot(n);
        boolean boundary = aligned && Math.abs(d - Math.rint(d)) < 1e-6;
        // Only on integer planes is the aperture in the layer behind the face.
        Vec3 center = boundary ? side.center().subtract(n.scale(.5)) : side.center();
        Vec3 u = side.width().scale(.5), v = side.height().scale(.5);
        Vec3 extent = abs(u).add(abs(v)).add(1e-6,1e-6,1e-6);
        var axes = new ArrayList<Vec3>();
        axes.add(n);
        for (Vec3 axis : List.of(new Vec3(1,0,0),new Vec3(0,1,0),new Vec3(0,0,1))) {
            axes.add(axis);
            axes.add(axis.cross(u));
            axes.add(axis.cross(v));
        }
        // Separating axes for a rectangle and a unit cube. Include slanted and fractional
        // openings without assuming a single sample at the centre of each portal tile.
        for (var p : BlockPos.betweenClosed(BlockPos.containing(center.subtract(extent)),
                BlockPos.containing(center.add(extent)))) {
            Vec3 delta = Vec3.atCenterOf(p).subtract(center);
            if (!intersects(delta, axes, u, v)) continue;
            if (!available(level, p, side)) return null;
            cells.put(p.immutable(), level.getBlockState(p));
        }
        if ((boundary || PortalApertureCells.isCenteredOnBlockLayer(g)) && w == g.width() && h == g.height()) {
            for (int x = -1; x <= w; x++) for (int y = -1; y <= h; y += x == -1 || x == w ? 1 : h+1) {
                BlockPos p = PortalApertureCells.blockAt(g, x, y);
                if (!available(level, p, side)) return null;
                var block = level.getBlockState(p).getBlock();
                if (block instanceof PortalFrameBlock || block == Blocks.OBSIDIAN) rim.put(p, block);
            }
        }
        var shared = new HashSet<PortalLink>();
        for (var l : links.all()) {
            if (!pair.equals(l.pairId()) && (side.equals(Side.of(l.dimB(), l.b()))
                    || side.equals(Side.of(l.dimA(), l.a())))) shared.add(l);
        }
        return new PortalFootprint(side, cells, rim, shared);
    }

    private static Vec3 abs(Vec3 p) { return new Vec3(Math.abs(p.x), Math.abs(p.y), Math.abs(p.z)); }

    private static boolean intersects(Vec3 delta, List<Vec3> axes, Vec3 u, Vec3 v) {
        for (Vec3 axis : axes) {
            if (axis.lengthSqr() < 1e-12) continue;
            double extent = (Math.abs(axis.x)+Math.abs(axis.y)+Math.abs(axis.z))*.5
                    + Math.abs(axis.dot(u)) + Math.abs(axis.dot(v));
            if (Math.abs(delta.dot(axis)) >= extent - 1e-7) return false;
        }
        return true;
    }

    private static boolean available(ServerLevel level, BlockPos p, Side side) {
        if (level.isOutsideBuildHeight(p)) return false;
        if (!level.isLoaded(p) && side.frame() == null) {
            // Only revisit an existing portal's bounded footprint, never force-load a ship plot.
            level.getChunkAt(p);
        }
        return level.isLoaded(p);
    }

    void afterRemoval(ServerPlayer player) {
        var level = player.server.getLevel(side.dimension());
        cells.replaceAll((p, old) -> !old.isAir() && level.isLoaded(p) && level.getBlockState(p).isAir()
                ? Blocks.AIR.defaultBlockState() : old);
    }

    boolean permitted(ServerPlayer player) {
        var level = player.server.getLevel(side.dimension());
        var support = AnchorFrame.resolve(side.frame());
        if (level == null || support == null || !player.mayBuild() || !AnchorServer.legal(level, support.world(side)))
            return false;
        for (var pos : cells.keySet()) {
            var world = BlockPos.containing(support.world(Vec3.atCenterOf(pos)));
            if (!level.mayInteract(player, world)) return false;
        }
        return true;
    }

    Issue validate(ServerPlayer player, PortalLinkManager links, UUID pair) {
        var level = player.server.getLevel(side.dimension());
        if (level == null) return Issue.MISSING_SUPPORT;
        var support = AnchorFrame.support(level, side.center());
        if (support == null || !Objects.equals(support.id(), side.frame())) return Issue.MISSING_SUPPORT;
        if (!permitted(player)) return Issue.DENIED;
        for (var entry : cells.entrySet()) {
            var p = entry.getKey();
            if (!available(level, p, side)) return Issue.UNAVAILABLE;
            var state = level.getBlockState(p);
            if (!state.isAir() && state != entry.getValue()) return Issue.OCCUPIED;
        }
        for (var entry : rim.entrySet()) {
            var p = entry.getKey();
            if (!available(level, p, side) || !level.getBlockState(p).is(entry.getValue())) return Issue.MISSING_SUPPORT;
        }
        if (FrameIgnition.reserved(side)) return Issue.OVERLAP;
        for (var l : links.all()) {
            if (l.pairId().equals(pair)) continue;
            if (conflict(l, Side.of(l.dimA(), l.a())) || conflict(l, Side.of(l.dimB(), l.b()))) return Issue.OVERLAP;
        }
        return Issue.OK;
    }

    private boolean conflict(PortalLink link, Side other) {
        if (!side.dimension().equals(other.dimension())) return false;
        if (side.equals(other) && shared.contains(link)) return false;
        return IgnitionFrame.conflicts(side, other, rim.isEmpty() ? 0 : 1);
    }
}

package com.aeroportal.compat.pipe;

import com.aeroportal.portal.FrameSpace;
import com.aeroportal.portal.PortalApertureCells;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.PortalPlaneMath;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import org.joml.Vector3d;

/** One physical aperture cell has two independent entry faces. */
public final class PipeLayout {
    public record Mouth(ResourceKey<Level> level, BlockPos cell, Direction normal) {}
    public record Pair(Mouth first, Mouth second) {}

    private PipeLayout() {}

    public static List<Pair> build(Collection<PortalLink> links, boolean crossDimension) {
        var result = new ArrayList<Pair>();
        var seen = new HashSet<UUID>();
        for (var link : links) {
            if (!seen.add(link.pairId()) || !crossDimension && !link.dimA().equals(link.dimB())
                    || !(link.a().space() instanceof FrameSpace.World)
                    || !(link.b().space() instanceof FrameSpace.World)) continue;
            var a = link.a().resolveOrEmpty(null).orElseThrow();
            var b = link.b().resolveOrEmpty(null).orElseThrow();
            if (!aligned(a) || !aligned(b) || !same(a.width(), b.width()) || !same(a.height(), b.height())) continue;
            int width = (int) Math.round(a.width()), height = (int) Math.round(a.height());
            for (int u = 0; u < width; u++) {
                for (int v = 0; v < height; v++) {
                    var left = PortalApertureCells.blockAt(a, u, v);
                    var right = PortalApertureCells.blockAt(b, width - 1 - u, v);
                    if (!link.dimA().equals(link.dimB()) || !left.equals(right)) {
                        result.add(new Pair(new Mouth(link.dimA(), left, normal(a)), new Mouth(link.dimB(), right, normal(b))));
                    }
                }
            }
        }
        return result;
    }

    private static Direction normal(PortalGeometry gate) {
        var n = gate.normal();
        return Direction.getNearest(n.x, n.y, n.z);
    }

    private static boolean aligned(PortalGeometry g) {
        if (g.width() > PortalPlaneMath.MAX_SPAN || g.height() > PortalPlaneMath.MAX_SPAN
                || !axis(g.axisW()) || !axis(g.axisH()) || !same(g.width(), Math.rint(g.width()))
                || !same(g.height(), Math.rint(g.height()))) return false;
        var p = g.fromLocal(new Vector3d(.5, .5, PortalApertureCells.isCenteredOnBlockLayer(g) ? 0 : -.5));
        return half(p.x) && half(p.y) && half(p.z);
    }

    private static boolean half(double coordinate) {
        return same(coordinate, Math.floor(coordinate) + .5);
    }

    private static boolean axis(Vector3d v) {
        return same(Math.max(Math.max(Math.abs(v.x), Math.abs(v.y)), Math.abs(v.z)), 1);
    }

    private static boolean same(double a, double b) {
        return Math.abs(a - b) < 1e-6;
    }
}

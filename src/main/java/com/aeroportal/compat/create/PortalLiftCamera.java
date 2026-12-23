package com.aeroportal.compat.create;

import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.PortalTransform;
import java.util.UUID;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;
import org.joml.Quaternionf;
import org.joml.Vector3d;

/** Camera geometry for a rider and a boom on opposite sides of one same-level lift opening. */
public record PortalLiftCamera(UUID pair, PortalEndpoint aperture, Vec3 position, Quaternionf rotation,
                               double plane, boolean above) {

    /** The drive transfers a car at the centre of its anchor block. Eyes can cross earlier. */
    @Nullable
    public static PortalLiftCamera map(PortalLiftRoute route, int rise, Vec3 car, Vec3 focus, Vec3 camera) {
        boolean up = camera.y > car.y + .5;
        for (int i = 0; i < route.shafts().size(); i++) {
            var shaft = route.shafts().get(i);
            if (shaft.rise() != rise || Math.abs(shaft.top().getX() - car.x) > 1.e-5
                    || Math.abs(shaft.top().getZ() - car.z) > 1.e-5) continue;
            int index = up ? i - 1 : i;
            if (index < 0 || index >= route.hops().size()) continue;
            var hop = route.hops().get(index);
            if (hop.crossDimension()) continue;
            double plane = up ? hop.plane() + hop.rise() : hop.plane();
            if (up ? camera.y <= plane || car.y + .5 > plane
                    : camera.y >= plane || car.y + .5 < plane) continue;

            // Use the upright orientation selected by the pulley. In particular, a return
            // trip is not always represented by the face normal chosen during placement.
            var link = hop.directed(up);
            var source = link.a().resolveOrEmpty(null).orElseThrow();
            var target = link.b().resolveOrEmpty(null).orElseThrow();
            var eye = new Vector3d(camera.x, camera.y, camera.z);
            var start = new Vector3d(focus.x, focus.y, focus.z);
            double depth = source.signedDistance(start);
            if (depth > 0) start.lerp(eye, depth / (depth - source.signedDistance(eye)));
            var hit = source.toLocal(start);
            if (!source.containsLocal(hit.x, hit.y)) continue;
            var next = PortalTransform.mapPosition(source, target, eye);
            if (!next.isFinite()) continue;
            var aperture = up != hop.sourceB() ? hop.link().a() : hop.link().b();
            return new PortalLiftCamera(link.pairId(), aperture, new Vec3(next.x, next.y, next.z),
                    new Quaternionf(PortalTransform.rotationBetween(source, target)), plane, up);
        }
        return null;
    }

    public boolean looksThrough(PortalLink candidate) {
        return pair.equals(candidate.pairId()) && aperture.equals(candidate.a());
    }

    /** Only project objects which can have visible geometry in front of the destination surface. */
    public boolean protrudes(double minY, double maxY) {
        return above ? maxY > plane : minY < plane;
    }
}

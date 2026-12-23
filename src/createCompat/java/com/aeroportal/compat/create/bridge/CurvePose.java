package com.aeroportal.compat.create.bridge;

import com.simibubi.create.content.trains.entity.Carriage;
import com.simibubi.create.content.trains.entity.CarriageBogey;
import com.simibubi.create.content.trains.entity.TravellingPoint;
import com.simibubi.create.content.trains.graph.TrackEdge;
import com.simibubi.create.content.trains.graph.TrackGraph;
import com.simibubi.create.content.trains.graph.TrackNode;
import com.simibubi.create.content.trains.graph.TrackNodeLocation;
import net.minecraft.world.phys.Vec3;

/** Unfold the wheel positions into a common portal frame before averaging the bogeys.
 * The two tangents at the precise cut encode the rigid horizontal portal rotation. */
record CurvePose(Vec3 center, Vec3 first, Vec3 last) {
    record Frames(Vec3 back, Vec3 front, Vec3 inward, double cos, double sin) {
        Vec3 toFront(Vec3 p) {
            Vec3 v = p.subtract(back);
            return front.add(cos * v.x - sin * v.z, v.y, sin * v.x + cos * v.z);
        }

        CurvePose transform(CurvePose pose) {
            return new CurvePose(toFront(pose.center), toFront(pose.first), toFront(pose.last));
        }

        Frames inverse() {
            Vec3 reverse = new Vec3(-cos * inward.x + sin * inward.z, 0, -sin * inward.x - cos * inward.z);
            return new Frames(front, back, reverse, cos, -sin);
        }
    }

    static Frames frames(TrackGraph graph, TrackEdge gate) {
        TrackEdge left = local(graph, gate.node1);
        TrackEdge right = local(graph, gate.node2);
        // A straight portal edge can still have a bogey on a bend or grade. Derive
        // the rotation at the two mouths, never from the wheels farthest apart.
        if (left == null || right == null || !PortalEdge.virtual(gate)) {
            return null;
        }
        Vec3 a = outward(left).scale(-1);
        Vec3 b = outward(right);
        return new Frames(gate.node1.getLocation().getLocation(), gate.node2.getLocation().getLocation(),
                a, a.dot(b), a.x * b.z - a.z * b.x);
    }

    static boolean sliced(TrackEdge edge) {
        return edge.isTurn() && edge.getTurn().axes.getFirst() instanceof CurveHandle;
    }

    private static TrackEdge local(TrackGraph graph, TrackNode node) {
        for (var edge : graph.getConnectionsFrom(node).values()) {
            if (!edge.isInterDimensional()) {
                return edge;
            }
        }
        return null;
    }

    private static Vec3 outward(TrackEdge edge) {
        Vec3 v = edge.isTurn() ? edge.getTurn().axes.getFirst() : edge.getDirection(true);
        return new Vec3(v.x, 0, v.z).normalize();
    }

    private static Vec3 wheel(Carriage car, TravellingPoint wheel, Frames frames) {
        var graph = car.train.graph;
        var back = car.getTrailingPoint();
        Vec3 point = wheel.getPosition(graph);
        boolean past = wheel == car.getLeadingPoint()
                || (wheel != back && CarriageSlots.between(graph, back, wheel, car.bogeySpacing + 10) != null);
        return past ? frames.inverse().toFront(point) : point;
    }

    static CurvePose atBack(Carriage car, Frames frames) {
        CarriageBogey front = car.leadingBogey();
        Vec3 a = wheel(car, front.leading(), frames);
        Vec3 b = wheel(car, front.trailing(), frames);
        Vec3 center = a.lerp(b, .5);
        if (!car.isOnTwoBogeys()) {
            return new CurvePose(center, a, b);
        }
        CarriageBogey rear = car.trailingBogey();
        Vec3 tail = wheel(car, rear.leading(), frames).lerp(wheel(car, rear.trailing(), frames), .5);
        return new CurvePose(center, center, tail);
    }

    // The rigid body cuts the actual plane at a different point than its curved track.
    // Convert that intersection to Create's local cutoff. Both halves use the same value.
    double cutFraction(TrackNodeLocation pivot, Frames frames, int spacing) {
        Vec3 normal = pivot instanceof CurveNode node ? node.planeNormal : frames.inward;
        Vec3 forward = first.subtract(last).normalize();
        double slope = forward.dot(normal);
        if (Math.abs(slope) < 1e-7) {
            return Double.NaN; // Tangential endpoint: use Create's native wheel progress.
        }
        double local = pivot.getLocation().subtract(center).dot(normal) / slope;
        return Math.clamp((local + spacing + 1) / (spacing + 2), 0, 1);
    }

    void apply(Carriage.DimensionalCarriageEntity side) {
        side.positionAnchor = center;
        side.rotationAnchors.setFirst(first);
        side.rotationAnchors.setSecond(last);
    }
}

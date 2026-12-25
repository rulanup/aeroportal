package com.aeroportal.compat.create.bridge;

import com.simibubi.create.content.trains.entity.Carriage;
import com.simibubi.create.content.trains.entity.Carriage.DimensionalCarriageEntity;
import com.simibubi.create.content.trains.entity.CarriageContraptionEntity;
import com.simibubi.create.content.trains.entity.TravellingPoint;
import com.simibubi.create.content.trains.graph.TrackEdge;
import com.simibubi.create.content.trains.graph.TrackGraph;
import com.simibubi.create.content.trains.graph.TrackNodeLocation;
import java.util.Map;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/**
 * Only Carriage.entities needs a second key. No level is registered, and track nodes, chunks and
 * passenger transfers keep their real dimension. The normal entry follows the leading wheel,
 * the auxiliary slot follows the trailing wheel, including when travelling in reverse.
 */
public final class CarriageSlots {
    public static final ResourceKey<Level> REAR = ResourceKey.create(Registries.DIMENSION,
            ResourceLocation.fromNamespaceAndPath("aeroportal", "carriage_rear_slot"));

    private CarriageSlots() {
    }

    public static boolean localCoupling(Carriage first, Carriage second, Vec3 anchor, Vec3 other) {
        var train = first.train;
        if (train == null || train.graph == null || train != second.train) {
            return true;
        }
        int index = train.carriages.indexOf(first);
        if (index < 0 || index >= train.carriageSpacing.size()) {
            return true;
        }
        double limit = train.carriageSpacing.get(index) + 2;
        if (CreateRailPortals.INSTANCE.hasCrossings()
                && between(train.graph, second.getLeadingPoint(), first.getTrailingPoint(), limit) != null) {
            return false;
        }
        // A hidden bogey can still write its sibling's anchor in the previous render pass.
        return first.getDimensionalIfPresent(REAR) == null && second.getDimensionalIfPresent(REAR) == null
                || anchor.distanceToSqr(other) <= limit * limit;
    }

    public static boolean split(Carriage carriage) {
        var rear = carriage.getDimensionalIfPresent(REAR);
        return rear != null && rear.pivot != null && rear.pivot.dimension != null
                && active(carriage.getDimensionalIfPresent(rear.pivot.dimension));
    }

    private static boolean active(@Nullable DimensionalCarriageEntity side) {
        return side != null && side.pivot != null;
    }

    public static DimensionalCarriageEntity forEntity(Carriage carriage, CarriageContraptionEntity entity) {
        var primary = carriage.getDimensional(entity.level());
        if (primary.entity.get() == entity) {
            return primary;
        }
        var rear = carriage.getDimensionalIfPresent(REAR);
        if (rear != null && rear.entity.get() == entity) {
            return rear;
        }
        if (entity.level().isClientSide()) {
            // A late removal for a replaced entity must not reset the new owner's wheel data.
            return entity.isRemoved() ? carriage.new DimensionalCarriageEntity() : clientSlot(carriage, entity);
        }
        return primary;
    }

    /** Create keeps the train across level changes, even when its old entity is still alive.
     * The actual tracking entry in this level determines whether a second slot is needed. */
    public static DimensionalCarriageEntity clientSlot(Carriage carriage, CarriageContraptionEntity entity) {
        Level level = entity.level();
        var primary = carriage.getDimensional(level);
        var rear = carriage.getDimensionalIfPresent(REAR);
        if (primary.entity.get() == entity) {
            return primary;
        }
        if (rear != null && rear.entity.get() == entity) {
            return rear;
        }
        boolean frontTracked = tracked(level, primary.entity.get());
        if (!frontTracked && rear != null && !tracked(level, rear.entity.get())) {
            clearClientSide(rear);
        }
        // Do not choose by distance to the previous world's anchors. The first wheel packet
        // establishes which end of a real split the newly tracked entity occupies.
        var slot = frontTracked ? carriage.getDimensional(REAR) : primary;
        clearClientSide(slot);
        return slot;
    }

    public static boolean tracked(Level level, @Nullable CarriageContraptionEntity entity) {
        return entity != null && entity.level() == level && entity.isAlive()
                && level.getEntity(entity.getId()) == entity;
    }

    public static void unloadClientLevel(Carriage car, Level departing) {
        clearIfOwned(car.getDimensionalIfPresent(departing.dimension()), departing);
        clearIfOwned(car.getDimensionalIfPresent(REAR), departing);
    }

    private static void clearIfOwned(@Nullable DimensionalCarriageEntity side, Level departing) {
        if (side != null) {
            var owner = side.entity.get();
            if (owner != null && owner.level() == departing) {
                clearClientSide(side);
            }
        }
    }

    private static void clearClientSide(DimensionalCarriageEntity side) {
        side.entity.clear();
        side.pointsInitialised = false;
        side.positionAnchor = null;
        side.rotationAnchors.setFirst(null);
        side.rotationAnchors.setSecond(null);
        side.pivot = null;
        side.cutoff = 0;
    }

    @Nullable
    public static DimensionalCarriageEntity opposite(Carriage carriage, DimensionalCarriageEntity source,
                                                     ResourceKey<Level> destination) {
        var target = carriage.getDimensionalIfPresent(destination);
        return target == source ? carriage.getDimensionalIfPresent(REAR) : target;
    }

    /** Follow the directed track chain, never a distance threshold between world positions. */
    @Nullable
    public static TrackEdge between(TrackGraph graph, TravellingPoint back, TravellingPoint front, double limit) {
        if (graph == null || back.edge == null || front.edge == null || back.edge == front.edge
                || back.node2 == null || front.node1 == null) {
            return null;
        }
        TrackEdge edge = back.edge;
        TrackEdge gate = null;
        double length = edge.getLength() - back.position;
        for (int step = 0; step < 256 && length <= limit; step++) {
            TrackEdge next = null;
            for (TrackEdge candidate : graph.getConnectionsFrom(edge.node2).values()) {
                if (candidate.node2 == edge.node1 || !edge.canTravelTo(candidate)) {
                    continue;
                }
                if (candidate == front.edge || candidate.node1 == front.node1 && candidate.node2 == front.node2) {
                    return gate;
                }
                // The wheels can span the entire approach curve before the last axle
                // reaches the portal. A regular Create turn is part of that track too.
                if (next != null) {
                    return null; // Do not guess a route at a junction.
                }
                next = candidate;
            }
            if (next == null || next.isInterDimensional() && (!PortalEdge.virtual(next) || gate != null)) {
                return null;
            }
            if (next.isInterDimensional()) {
                gate = next;
            }
            edge = next;
            length += edge.getLength();
        }
        return null;
    }

    public static boolean update(Carriage carriage, Map<ResourceKey<Level>, DimensionalCarriageEntity> sides) {
        TravellingPoint front = carriage.getLeadingPoint();
        TravellingPoint back = carriage.getTrailingPoint();
        if (carriage.train == null || carriage.train.graph == null || front.edge == null || back.edge == null) {
            return false;
        }
        TrackGraph graph = carriage.train.graph;
        ResourceKey<Level> world = front.node1.getLocation().dimension;
        // 没有任何门轨/弯轨 crossing 时不可能存在虚拟门边，跳过最多 256 步的图遍历；
        // gate == null 分支的退休侧清理逻辑保持原样执行。
        TrackEdge gate = CreateRailPortals.INSTANCE.hasCrossings()
                ? between(graph, back, front, carriage.bogeySpacing + 10) : null;
        var rear = sides.get(REAR);
        if (gate == null) {
            // The two wheels now share a continuous segment. Promote the side that the train
            // actually occupies. Create retires the other one after its native grace period.
            if (rear != null && active(sides.get(world)) && rear.positionAnchor != null
                    && back.node1.getLocation().dimension.equals(world)) {
                var primary = sides.get(world);
                Vec3 anchor = carriage.leadingBogey().getAnchorPosition();
                if (primary.positionAnchor != null && anchor != null
                        && rear.positionAnchor.distanceToSqr(anchor) < primary.positionAnchor.distanceToSqr(anchor)) {
                    sides.put(world, rear);
                    sides.put(REAR, primary);
                }
            }
            if (rear != null && rear.entity.get() != null && rear.entity.get().level().isClientSide()
                    && !rear.entity.get().isAlive() && !active(sides.get(world))) {
                sides.remove(REAR);
            }
            if (active(sides.get(world)) && back.node1.getLocation().dimension.equals(world)) {
                finishRetiringSide(sides, world);
            }
            return false;
        }

        var frames = CurvePose.frames(graph, gate);
        if (frames != null) {
            var entry = CurvePose.atBack(carriage, frames);
            var exit = frames.transform(entry);
            boolean same = world.equals(back.node1.getLocation().dimension);
            var leading = carriage.getDimensional(world);
            var trailing = carriage.getDimensional(same ? REAR : back.node1.getLocation().dimension);
            if (same && needsSwap(leading, gate, entry.center(), exit.center())) {
                sides.put(REAR, leading);
                sides.put(world, trailing);
                trailing = leading;
                leading = sides.get(world);
            }
            leading.pivot = gate.node2.getLocation();
            trailing.pivot = gate.node1.getLocation();
            exit.apply(leading);
            entry.apply(trailing);
            double fraction = entry.cutFraction(trailing.pivot, frames, carriage.bogeySpacing);
            updateCutoff(leading, true, fraction);
            updateCutoff(trailing, false, fraction);
            return true;
        }

        Vec3 frontDir = front.edge.getDirection(true);
        Vec3 rearDir = back.edge.getDirection(false);
        double frontRadius = ((PortalBogey) carriage.leadingBogey()).aeroportal$wheelSpacing() / 2;
        double rearRadius = ((PortalBogey) carriage.trailingBogey()).aeroportal$wheelSpacing() / 2;
        Vec3 frontAnchor = front.getPosition(graph).subtract(frontDir.scale(frontRadius));
        Vec3 rearAnchor = back.getPosition(graph).add(rearDir.scale(carriage.bogeySpacing + rearRadius));
        var primary = carriage.getDimensional(world);
        if (rear == null) {
            rear = carriage.getDimensional(REAR);
        }
        // Reuse the existing entity and its passengers on their original side. The spawn
        // order on a remote client need not match the server's map iteration order.
        if (needsSwap(primary, gate, rearAnchor, frontAnchor)) {
            sides.put(REAR, primary);
            sides.put(world, rear);
            rear = primary;
            primary = sides.get(world);
        }
        project(carriage, primary, gate.node2.getLocation(), frontAnchor, frontDir, true, frontRadius);
        project(carriage, rear, gate.node1.getLocation(), rearAnchor, rearDir, false, rearRadius);
        return true;
    }

    private static boolean needsSwap(DimensionalCarriageEntity primary, TrackEdge gate,
                                     Vec3 rearAnchor, Vec3 frontAnchor) {
        Vec3 previous = primary.positionAnchor;
        var entity = primary.entity.get();
        if (previous == null && entity != null) {
            previous = entity.position();
        }
        if (gate.node2.getLocation().equals(primary.pivot)) {
            return false;
        }
        return gate.node1.getLocation().equals(primary.pivot)
                || previous != null && previous.distanceToSqr(rearAnchor) < previous.distanceToSqr(frontAnchor);
    }

    // On the last half-step Create can clear the active pivot before the stale side's
    // integer cutoff excludes the last seat. Keep the pivot for the deck handoff, but
    // finish the outgoing slice before Create's delayed entity removal.
    private static void finishRetiringSide(Map<ResourceKey<Level>, DimensionalCarriageEntity> sides,
                                            ResourceKey<Level> world) {
        for (var entry : sides.entrySet()) {
            var old = entry.getValue();
            if (entry.getKey() == world || old.pivot == null || old.entity.get() == null
                    || Math.abs(old.cutoff) == 1) {
                continue;
            }
            if (entry.getKey() != REAR && CreateRailPortals.INSTANCE.pivotDirection(old) == null) {
                continue;
            }
            old.cutoff = Math.copySign(1.0f, old.cutoff);
            old.updateRenderedCutoff();
            old.updatePassengerLoadout();
        }
    }

    private static void project(Carriage carriage, DimensionalCarriageEntity side, TrackNodeLocation pivot,
                                Vec3 anchor, Vec3 forward, boolean leading, double radius) {
        side.pivot = pivot;
        side.positionAnchor = anchor;
        side.rotationAnchors.setFirst(carriage.isOnTwoBogeys() ? anchor : anchor.add(forward.scale(radius)));
        side.rotationAnchors.setSecond(anchor.subtract(forward.scale(carriage.isOnTwoBogeys()
                ? carriage.bogeySpacing : radius)));
        updateCutoff(side, leading, Double.NaN);
    }

    private static void updateCutoff(DimensionalCarriageEntity side, boolean leading, double fraction) {
        int min = side.minAllowedLocalCoord();
        int max = side.maxAllowedLocalCoord();
        if (Double.isFinite(fraction)) {
            side.cutoff = (float) (leading ? fraction : fraction - 1);
        } else {
            side.updateCutoff(leading);
        }
        if (side.minAllowedLocalCoord() != min || side.maxAllowedLocalCoord() != max) {
            side.updateRenderedCutoff();
            side.updatePassengerLoadout();
        }
    }
}

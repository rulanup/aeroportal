package com.aeroportal.compat.create.bridge;

import com.aeroportal.compat.create.PortalLiftRoute;
import com.simibubi.create.content.contraptions.elevator.ElevatorContactBlock;
import com.simibubi.create.content.contraptions.elevator.ElevatorContactBlockEntity;
import com.simibubi.create.content.contraptions.elevator.ElevatorContraption;
import com.simibubi.create.infrastructure.config.AllConfigs;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;

/** A remote floor may be the only loaded part of an elevator after a restart. */
final class LiftCalls {
    private static final String KEY = "aeroportal:lift_controller";
    private static final Map<UUID, Call> WAITING = new HashMap<>();
    private static final int TIMEOUT = 20 * 30;

    private LiftCalls() {}

    // Store a routing hint, never an authoritative target. Validate both the portal
    // prefix and the projected contact column before issuing the first chunk ticket.
    static void remember(ElevatorContactBlockEntity contact, PortalLiftRoute route, int index, ElevatorContraption cab) {
        var tag = new CompoundTag();
        var first = route.hops().getFirst();
        tag.putUUID("Link", first.link().id());
        tag.putUUID("Car", cab.entity.getUUID());
        tag.putLong("Motor", route.motor().asLong());
        tag.putLong("Floor", contact.getBlockPos().asLong());
        tag.putBoolean("FromB", first.sourceB());
        tag.putInt("Shaft", index);
        for (int i = 1; i < index; i++) tag.putUUID("Hop" + i, route.hops().get(i).link().id());
        var origin = cab.getGlobalColumn();
        tag.putLong("Column", new BlockPos(origin.x(), 0, origin.z()).asLong());
        tag.putString("Side", origin.side().getName());
        tag.putInt("Top", cab.maxContactY);
        var data = contact.getPersistentData();
        if (!tag.equals(data.get(KEY))) {
            data.put(KEY, tag);
            contact.setChanged();
        }
    }

    static void request(ServerLevel level, BlockPos pos) {
        if (!(level.getBlockEntity(pos) instanceof ElevatorContactBlockEntity contact)) return;
        var tag = contact.getPersistentData().getCompound(KEY);
        if (!tag.hasUUID("Link") || !tag.hasUUID("Car") || !tag.contains("Motor")
                || !tag.contains("Floor") || tag.getLong("Floor") != pos.asLong()) return;
        var links = LiftDrive.links(level);
        var id = tag.getUUID("Link");
        var first = links.stream().filter(link -> link.id().equals(id)).findFirst().orElse(null);
        if (first == null) return;
        // Old hints only existed for a single cross-dimensional hop.
        boolean legacy = !tag.contains("Shaft");
        if (legacy && first.dimA().equals(first.dimB())) return;
        boolean fromB = legacy ? level.dimension().equals(first.dimA()) : tag.getBoolean("FromB");
        var source = fromB ? first.dimB() : first.dimA();
        int maxLength = AllConfigs.server().kinetics.maxRopeLength.get();
        var route = PortalLiftRoute.find(links, source, BlockPos.of(tag.getLong("Motor")), maxLength).orElse(null);
        int index = legacy ? 1 : tag.getInt("Shaft");
        if (route == null || index <= 0 || index >= route.shafts().size()
                || !route.hops().getFirst().link().id().equals(id)) return;
        var shaft = route.shafts().get(index);
        if (!shaft.dimension().equals(level.dimension())) return;
        if (!legacy) {
            for (int i = 1; i < index; i++) {
                String key = "Hop" + i;
                if (!tag.hasUUID(key) || !route.hops().get(i).link().id().equals(tag.getUUID(key))) return;
            }
            var face = Direction.byName(tag.getString("Side"));
            if (face == null || !face.getAxis().isHorizontal() || !tag.contains("Column") || !tag.contains("Top")) return;
            var mapped = shaft.mapBlock(BlockPos.of(tag.getLong("Column")));
            int offset = tag.getInt("Top") - (pos.getY() - shaft.rise());
            if (offset < 0 || offset > maxLength || route.index(offset) != index
                    || !mapped.atY(pos.getY()).equals(pos)
                    || shaft.rotate(face) != contact.getBlockState().getValue(ElevatorContactBlock.FACING)) return;
        }
        var car = tag.getUUID("Car");
        var call = new Call(route, index, pos.immutable(), car, level.getServer().getTickCount());
        if (call.keepAlive(level.getServer())) WAITING.put(car, call);
    }

    record Call(PortalLiftRoute route, int index, BlockPos floor, UUID car, int start) {
        boolean matches(PortalLiftRoute current) {
            return current != null && route.motor().equals(current.motor()) && current.hops().size() >= index
                    && route.hops().subList(0, index).equals(current.hops().subList(0, index));
        }

        boolean keepAlive(MinecraftServer server) {
            if (server.getTickCount() - start >= TIMEOUT) return false;
            var target = server.getLevel(route.shafts().get(index).dimension());
            var source = server.getLevel(route.sourceDimension());
            if (target == null || source == null || !target.hasChunkAt(floor)
                    || !(target.getBlockEntity(floor) instanceof ElevatorContactBlockEntity contact)
                    || !contact.getBlockState().getValue(ElevatorContactBlock.CALLING)) return false;
            var tag = contact.getPersistentData().getCompound(KEY);
            if (!tag.hasUUID("Car") || !car.equals(tag.getUUID("Car"))) return false;
            var current = PortalLiftRoute.find(LiftDrive.links(source), source.dimension(), route.motor(),
                    AllConfigs.server().kinetics.maxRopeLength.get()).orElse(null);
            if (!matches(current)) return false;
            LiftPortalChunks.warm(source, route.motor());
            return true;
        }
    }

    static void tick(MinecraftServer server) {
        WAITING.values().removeIf(call -> !call.keepAlive(server));
    }

    static Call pending(UUID car, PortalLiftRoute route) {
        var call = WAITING.get(car);
        return call != null && call.matches(route) ? call : null;
    }

    static void cancel(UUID car) {
        WAITING.remove(car);
    }

    static void clear() {
        WAITING.clear();
    }
}

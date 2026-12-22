package com.aeroportal.compat.create.bridge;

import com.aeroportal.compat.create.PortalLiftRoute;
import com.simibubi.create.AllBlocks;
import com.simibubi.create.content.contraptions.elevator.ElevatorColumn;
import com.simibubi.create.content.contraptions.elevator.ElevatorContactBlock;
import com.simibubi.create.content.contraptions.elevator.ElevatorContactBlockEntity;
import com.simibubi.create.content.contraptions.elevator.ElevatorContraption;
import com.simibubi.create.content.contraptions.elevator.ElevatorPulleyBlockEntity;
import com.simibubi.create.foundation.utility.BlockHelper;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;
import net.createmod.catnip.data.Couple;
import net.createmod.catnip.data.IntAttached;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;

/** Columns stay in their own levels. Only the pulley and Create's controls see logical heights. */
public final class LiftFloors {
    private static final Map<ElevatorColumn, LiftFloors> ACTIVE = new IdentityHashMap<>();
    private static final Map<ElevatorContraption, LiftFloors> CARS = new IdentityHashMap<>();

    private record Key(ServerLevel level, ElevatorColumn.ColumnCoords coords) {}
    private record Shaft(int index, Key key, ElevatorColumn column, int rise) {
        ServerLevel level() { return key.level; }
    }
    private record Landing(Shaft shaft, BlockPos pos, ElevatorContactBlockEntity contact, int logical) {}

    private final PortalLiftRoute route;
    private final List<Shaft> shafts = new ArrayList<>();
    // A route can return to the same physical column at a different height.
    private final Map<ElevatorColumn, Integer> versions = new IdentityHashMap<>();
    private ElevatorContraption cab;
    private boolean firstMotorTick = true;

    private LiftFloors(ServerLevel source, ElevatorContraption cab, PortalLiftRoute route) {
        this.route = route;
        var original = cab.getGlobalColumn();
        var keys = new ArrayList<Key>();
        // Preflight the entire route before creating an empty column or converting a block.
        // Create already activated the controller's own column during assembly.
        for (var part : route.shafts()) {
            var level = source.getServer().getLevel(part.dimension());
            if (level == null) return;
            var p = part.mapBlock(new BlockPos(original.x(), 0, original.z()));
            var coords = new ElevatorColumn.ColumnCoords(p.getX(), p.getZ(), part.rotate(original.side()));
            var key = new Key(level, coords);
            var existing = ElevatorColumn.get(level, coords);
            if (existing != null && (ACTIVE.containsKey(existing)
                    || !keys.isEmpty() && !keys.getFirst().equals(key) && existing.isActive())) return;
            // A wide car can put its contact in a neighbouring chunk that is still loading.
            if (!level.hasChunkAt(p)) {
                LiftPortalChunks.warm(level, p);
                return;
            }
            keys.add(key);
        }
        for (int i = 0; i < keys.size(); i++) {
            var key = keys.get(i);
            var column = ElevatorColumn.getOrCreate(key.level, key.coords);
            shafts.add(new Shaft(i, key, column, route.shafts().get(i).rise()));
            versions.put(column, column.namesListVersion);
        }
        this.cab = cab;
        for (var column : versions.keySet()) {
            if (!column.isActive()) column.setActive(true);
            ACTIVE.put(column, this);
        }
        for (var shaft : shafts) {
            if (shaft.index != 0) gather(shaft);
        }
        attach(cab);
        rememberController();
    }

    static LiftFloors bind(ServerLevel source, ElevatorContraption cab, PortalLiftRoute route) {
        return new LiftFloors(source, cab, route);
    }

    // Create's gatherAll scans the full build height. A middle shaft ends at its next portal.
    private void gather(Shaft shaft) {
        var level = shaft.level();
        int first = Math.max(level.getMinBuildHeight(), cab.minContactY + shaft.rise);
        int last = Math.min(level.getMaxBuildHeight() - 1, cab.maxContactY + shaft.rise);
        for (int y = first; y <= last; y++) {
            if (route.index(cab.maxContactY - (y - shaft.rise)) != shaft.index) continue;
            var pos = shaft.column.contactAt(y);
            var state = level.getBlockState(pos);
            if (AllBlocks.REDSTONE_CONTACT.has(state)
                    && state.getValue(ElevatorContactBlock.FACING) == shaft.key.coords.side()) {
                level.setBlockAndUpdate(pos, BlockHelper.copyProperties(state, AllBlocks.ELEVATOR_CONTACT.getDefaultState()));
            }
        }
    }

    // Vanilla rebuilds the physical contraption from NBT on each dimension change.
    void attach(ElevatorContraption replacement) {
        if (conflict()) return;
        CARS.remove(cab, this);
        cab = replacement;
        CARS.put(cab, this);
        var controller = shafts.getFirst().column;
        controller.namesChanged();
        versions.put(controller, controller.namesListVersion);
        cab.namesList = controller.compileNamesList();
    }

    public static void clear() {
        ACTIVE.clear();
        CARS.clear();
    }

    static void prune() {
        for (var lift : List.copyOf(CARS.values())) {
            var motor = lift.route.motor();
            var source = lift.shafts.getFirst().level();
            var chunk = source.getChunkSource().getChunkNow(motor.getX() >> 4, motor.getZ() >> 4);
            if (chunk == null || !(chunk.getBlockEntity(motor) instanceof ElevatorPulleyBlockEntity pulley)
                    || pulley.isRemoved() || !pulley.running || pulley.movedContraption != lift.cab.entity
                    || !lift.cab.entity.isAlive()) {
                lift.close();
            } else if (lift.playerAtRemoteShaft()) {
                LiftPortalChunks.warm(source, motor);
            }
        }
    }

    private boolean playerAtRemoteShaft() {
        for (var shaft : shafts) {
            if (shaft.index == 0) continue;
            var column = shaft.column.contactAt(0);
            for (var player : shaft.level().players()) {
                if (!player.isAlive() || player.isSpectator()) continue;
                double dx = player.getX() - (column.getX() + .5);
                double dz = player.getZ() - (column.getZ() + .5);
                if (dx * dx + dz * dz > 16 * 16) continue;
                int y = player.getBlockY() - shaft.rise;
                if (y >= cab.minContactY - 6 && y <= cab.maxContactY + 6
                        && route.index(cab.maxContactY - y + 6) >= shaft.index
                        && route.index(Math.max(0, cab.maxContactY - y - 6)) <= shaft.index) return true;
            }
        }
        return false;
    }

    boolean closed() {
        return !conflict() && ACTIVE.get(shafts.getFirst().column) != this;
    }

    void close() {
        if (conflict() || closed()) return;
        CARS.remove(cab, this);
        var controller = shafts.getFirst().column;
        for (var column : versions.keySet()) {
            if (ACTIVE.remove(column, this) && column != controller) column.setActive(false);
        }
        controller.namesChanged();
    }

    boolean conflict() {
        return shafts.isEmpty();
    }

    private void rememberController() {
        forEachLanding(landing -> {
            if (landing.shaft.index != 0) {
                LiftCalls.remember(landing.contact, route, landing.shaft.index, cab);
            }
        });
    }

    void refresh() {
        if (conflict() || closed()) return;
        var controller = shafts.getFirst().column;
        boolean remoteChanged = false;
        for (var entry : versions.entrySet()) {
            var column = entry.getKey();
            if (column == controller || entry.getValue() == column.namesListVersion) continue;
            entry.setValue(column.namesListVersion);
            remoteChanged = true;
        }
        if (remoteChanged) controller.namesChanged();
        if (versions.get(controller) != controller.namesListVersion) {
            versions.put(controller, controller.namesListVersion);
            rememberController();
        }
        // Let source contacts restore their target before replaying a pulse received while unloaded.
        if (firstMotorTick) {
            firstMotorTick = false;
            return;
        }
        var call = LiftCalls.pending(cab.entity.getUUID(), route);
        if (call == null) return;
        var shaft = shafts.get(call.index());
        var landing = landing(shaft.column, call.floor());
        if (landing != null && landing.shaft == shaft
                && landing.contact.getBlockState().getValue(ElevatorContactBlock.CALLING)) {
            AllBlocks.ELEVATOR_CONTACT.get().callToContactAndUpdate(
                    shaft.column, landing.contact.getBlockState(), shaft.level(), landing.pos, false);
        }
    }

    // Use both the physical column and its bounded interval. A continuation below the next
    // entrance, or above the previous exit, must never become a selectable floor.
    @Nullable
    private Landing landing(ElevatorColumn column, BlockPos pos) {
        if (!column.contactAt(pos.getY()).equals(pos)) return null;
        for (var shaft : shafts) {
            if (shaft.column != column) continue;
            int logical = pos.getY() - shaft.rise;
            if (cab.isTargetUnreachable(logical) || route.index(cab.maxContactY - logical) != shaft.index) continue;
            var level = shaft.level();
            if (!level.hasChunkAt(pos) || !(level.getBlockEntity(pos) instanceof ElevatorContactBlockEntity be)
                    || !AllBlocks.ELEVATOR_CONTACT.has(be.getBlockState())
                    || be.getBlockState().getValue(ElevatorContactBlock.FACING) != shaft.key.coords.side()) return null;
            return new Landing(shaft, pos, be, logical);
        }
        return null;
    }

    @Nullable
    private Landing resolve(int logical) {
        if (cab.isTargetUnreachable(logical)) return null;
        var shaft = shafts.get(route.index(cab.maxContactY - logical));
        var pos = shaft.column.contactAt(logical + shaft.rise);
        if (!shaft.column.getContacts().contains(pos)) return null;
        var landing = landing(shaft.column, pos);
        return landing != null && landing.shaft == shaft ? landing : null;
    }

    private void forEachLanding(Consumer<Landing> action) {
        for (var column : versions.keySet()) {
            for (var pos : column.getContacts()) {
                var landing = landing(column, pos);
                if (landing != null) action.accept(landing);
            }
        }
    }

    @Nullable
    public static ElevatorColumn controller(ElevatorContraption cab) {
        var binding = CARS.get(cab);
        return binding == null ? null : binding.shafts.getFirst().column;
    }

    @Nullable
    public static List<IntAttached<Couple<String>>> floors(ElevatorColumn column) {
        var binding = ACTIVE.get(column);
        if (binding == null || column != binding.shafts.getFirst().column) return null;
        var names = new TreeMap<Integer, IntAttached<Couple<String>>>();
        binding.forEachLanding(f -> names.put(f.logical, IntAttached.with(f.logical, f.contact.getNames())));
        return List.copyOf(names.values());
    }

    public static boolean accepts(ElevatorColumn column, BlockPos pos) {
        var binding = ACTIVE.get(column);
        // A redstone update can precede the new contact's first block entity tick.
        return binding == null || binding.landing(column, pos) != null;
    }

    public static void called(ServerLevel level, ElevatorColumn column, BlockPos pos) {
        var binding = ACTIVE.get(column);
        if (binding == null || !binding.shafts.getFirst().level().hasChunkAt(binding.route.motor())) {
            if (binding != null || !column.isActive()) LiftCalls.request(level, pos);
            return;
        }
        var landing = binding.landing(column, pos);
        if (landing == null || landing.shaft.level() != level) return;
        var upper = binding.shafts.getFirst();
        if (landing.shaft.index != 0) LiftPortalChunks.warm(upper.level(), binding.route.motor());
        LiftCalls.cancel(binding.cab.entity.getUUID());
        upper.column.target(landing.logical);
        upper.column.markDirty();
        // Create already reset all the contacts in the calling column.
        binding.forEachLanding(other -> {
            if (other.shaft.column == column) return;
            var world = other.shaft.level();
            var state = other.contact.getBlockState();
            world.setBlock(other.pos, state.setValue(ElevatorContactBlock.CALLING, false), 18);
            AllBlocks.ELEVATOR_CONTACT.get().scheduleActivation(world, other.pos);
        });
    }

    public static boolean select(ElevatorContraption cab, int logical) {
        var binding = CARS.get(cab);
        if (binding == null) return false;
        var landing = binding.resolve(logical);
        if (landing != null) {
            AllBlocks.ELEVATOR_CONTACT.get().callToContactAndUpdate(landing.shaft.column,
                    landing.contact.getBlockState(), landing.shaft.level(), landing.pos, false);
        }
        return true;
    }

    public static boolean signal(ElevatorContraption cab, int logical) {
        var binding = CARS.get(cab);
        if (binding == null) return false;
        var landing = binding.resolve(logical);
        if (landing != null && !landing.contact.getBlockState().getValue(ElevatorContactBlock.POWERING)) {
            landing.contact.activateBlock = true;
            AllBlocks.ELEVATOR_CONTACT.get().scheduleActivation(landing.shaft.level(), landing.pos);
            binding.report(landing.contact.shortName);
        }
        return true;
    }

    public static boolean broadcast(ElevatorContraption cab, Level level, BlockPos pos) {
        var binding = CARS.get(cab);
        if (binding == null) return false;
        if (level.getBlockEntity(pos) instanceof ElevatorContactBlockEntity contact && contact.columnCoords != null) {
            var column = ElevatorColumn.get(level, contact.columnCoords);
            if (column != null && binding.landing(column, pos) != null) binding.report(contact.shortName);
        }
        return true;
    }

    private void report(String name) {
        forEachLanding(f -> f.contact.updateDisplayedFloor(name));
    }
}

package com.aeroportal.compat.create.bridge;

import com.aeroportal.AeroPortals;
import com.aeroportal.compat.IpCompat;
import com.aeroportal.compat.create.PortalLiftRoute;
import com.aeroportal.portal.PortalLink;
import com.simibubi.create.content.contraptions.ControlledContraptionEntity;
import com.simibubi.create.content.contraptions.elevator.ElevatorContraption;
import com.simibubi.create.content.contraptions.pulley.PulleyBlockEntity;
import com.simibubi.create.content.contraptions.pulley.PulleyContraption;
import com.simibubi.create.infrastructure.config.AllConfigs;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/** Per pulley. Keep Create's one controller, cabin UUID, storage and offset across both shafts. */
public final class LiftDrive {
    static final String ACTIVE = "AeroPortalLift";
    private static int generation;
    private int revision = -1;
    private int retry;
    // 客户端 PortalLiftRoute.find 是纯函数（只依赖 links 快照引用、维度、motor 与 maxLength）。
    // ClientPortalCache.links() 内容不变时返回同一 volatile 引用，因此稳态 --retry 到期只复用已算结果，
    // 不再每 10 tick 重搜；links 快照引用一旦变化立即重新计算（比原 10 tick 轮询发现新门更快）。
    private List<PortalLink> cachedLookupLinks;
    private int cachedLookupLimit = Integer.MIN_VALUE;
    private BlockPos cachedLookupMotor;
    private PortalLiftRoute cachedLookupFound;
    private boolean cachedLookupValid;
    private PortalLiftRoute path;
    private ControlledContraptionEntity body;
    private LiftFloors floors;
    private int section;
    private boolean handled;
    private boolean fits;
    private int sync;
    private boolean wasMoving;
    private List<PortalLink> saved;
    private UUID savedCab;
    private final LiftRiders riders = new LiftRiders();

    public static void changed() {
        generation++;
    }

    public PortalLiftRoute path() {
        return path;
    }

    public PortalLiftRoute.Shaft shaft() {
        return path.shafts().get(section);
    }

    public boolean remote() {
        return path != null && section > 0;
    }

    static Collection<PortalLink> links(Level level) {
        if (IpCompat.pipelineDelegated()) return List.of();
        if (level.isClientSide()) return com.aeroportal.client.ClientPortalCache.links();
        return AeroPortals.links() == null ? List.of() : AeroPortals.links().all();
    }

    public void begin(PulleyBlockEntity pulley) {
        handled = false;
        Level level = pulley.getLevel();
        if (level == null || pulley.isVirtual() || pulley.getMirrorParent() != null) return;
        if (!pulley.running) {
            if (body != null || path != null) release();
            return;
        }
        if (saved != null && (pulley.movedContraption == null || !pulley.movedContraption.isAlive())) {
            recover(pulley, level);
        }
        if (!(pulley.movedContraption instanceof ControlledContraptionEntity entity) || !entity.isAlive()
                || !(entity.getContraption() instanceof PulleyContraption)) return;
        if (body != entity || revision != generation || level.isClientSide() && --retry <= 0) {
            if (body != entity) {
                if (floors != null) floors.close();
                floors = null;
                body = entity;
                if (saved != null) {
                    path = PortalLiftRoute.find(saved, level.dimension(), pulley.getBlockPos()).orElse(null);
                    section = path == null ? 0 : path.index(pulley.offset);
                }
            }
            revision = generation;
            retry = 10;
            int limit = AllConfigs.server().kinetics.maxRopeLength.get();
            Collection<PortalLink> linkView = links(level);
            List<PortalLink> currentLinks = linkView instanceof List<PortalLink> list ? list : List.copyOf(linkView);
            PortalLiftRoute found;
            if (level.isClientSide() && cachedLookupValid && cachedLookupLinks == currentLinks
                    && cachedLookupLimit == limit && pulley.getBlockPos().equals(cachedLookupMotor)) {
                found = cachedLookupFound;
            } else {
                found = PortalLiftRoute.find(currentLinks, level.dimension(), pulley.getBlockPos(), limit).orElse(null);
                if (level.isClientSide()) {
                    cachedLookupLinks = currentLinks;
                    cachedLookupLimit = limit;
                    cachedLookupMotor = pulley.getBlockPos().immutable();
                    cachedLookupFound = found;
                    cachedLookupValid = true;
                }
            }
            var blocks = body.getContraption().getBlocks().keySet();
            if (found != null) {
                if (entity.getContraption() instanceof ElevatorContraption) found = found.fitting(blocks);
                else found = found.hops().getFirst().crossDimension() ? null : found.prefix(1);
            }
            if (remote() && (found == null || found.index(pulley.offset) != section
                    || !path.hops().subList(0, section).equals(found.hops().subList(0, section)))) {
                // Editing the route below a parked car is safe. Never relocate it if
                // the already traversed prefix disappears or changes direction.
                if (!level.isClientSide()) pulley.disassemble();
                return;
            }
            if (path != null && !path.equals(found)) {
                if (floors != null) floors.close();
                floors = null;
                if (found == null) {
                    release();
                    return;
                }
            }
            if (found != null && !remote() && found.remote(pulley.offset)
                    && (!entity.level().dimension().equals(found.shafts().get(found.index(pulley.offset)).dimension())
                        || entity.position().distanceToSqr(found.anchor(pulley.offset)) > 1)) {
                revision = -1;
                return;
            }
            path = found;
            if (path == null) return;
            fits = path.hops().getFirst().fits(blocks);
            section = path.index(pulley.offset);
            if (fits) mark(body, path, section);
        }
        if (path == null || !fits || !(level instanceof ServerLevel source)) return;
        boolean loaded = true;
        for (int i = 1; i < path.shafts().size(); i++) {
            var shaft = path.shafts().get(i);
            var target = source.getServer().getLevel(shaft.dimension());
            if (target == null) return;
            if (sync % 20 == 0) LiftPortalChunks.warm(target, shaft.top());
            loaded &= target.hasChunkAt(shaft.top());
        }
        if (loaded && (floors == null || floors.closed() || floors.conflict() && sync % 20 == 0)
                && body.getContraption() instanceof ElevatorContraption ec) {
            floors = LiftFloors.bind(source, ec, path);
        }
        if (floors != null) floors.refresh();
        if (controlsElevator()) riders.reconnect(body);
    }

    private void recover(PulleyBlockEntity pulley, Level level) {
        path = PortalLiftRoute.find(saved, level.dimension(), pulley.getBlockPos()).orElse(null);
        if (path == null) return;
        section = path.index(pulley.offset);
        if (!(level instanceof ServerLevel server) || retry-- > 0) return;
        retry = 10;
        var shaft = path.shafts().get(section);
        var target = server.getServer().getLevel(shaft.dimension());
        if (target == null) return;
        LiftPortalChunks.warm(target, shaft.top());
        if (savedCab != null && target.getEntity(savedCab) instanceof ControlledContraptionEntity car
                && car.getContraption() instanceof PulleyContraption
                && pulley.getBlockPos().equals(((LiftAngles) car).aeroportal$controller())) {
            pulley.movedContraption = car;
            revision = -1;
        }
    }

    public int range(PulleyBlockEntity pulley, int vanilla) {
        if (path == null || pulley.getLevel() == null) return vanilla;
        var level = pulley.getLevel();
        var last = path.hops().getLast();
        if (level instanceof ServerLevel source) level = source.getServer().getLevel(last.targetDimension());
        return level == null ? vanilla : last.range(level.getMinBuildHeight(), AllConfigs.server().kinetics.maxRopeLength.get());
    }

    public boolean handlesMovement() {
        return handled;
    }

    public boolean controlsElevator() {
        return path != null && fits && body != null && body.getContraption() instanceof ElevatorContraption;
    }

    // LinearActuator computes its next offset from this return value. Decide the transfer
    // before it commits the offset, including when a collision or a travel event vetoes it.
    public float plan(PulleyBlockEntity pulley, float speed) {
        if (path == null || body == null || pulley.movedContraption != body) return speed;
        boolean elevator = controlsElevator();
        if (elevator && body.getContraption() instanceof ElevatorContraption cab && !body.level().isClientSide()) {
            Integer target = cab.getCurrentTargetY(pulley.getLevel());
            if (target != null) {
                float distance = cab.maxContactY - target - pulley.offset;
                if (Math.abs(speed) > Math.abs(distance) && speed * distance >= 0) speed = distance;
            }
        }
        float next = Math.clamp(pulley.offset + speed, 0f, (float) range(pulley, 0));
        int nextSection = path.index(next);
        if (section == 0 && nextSection == 0 && !elevator) return speed;
        handled = true;
        if (pulley.getLevel().isClientSide()) {
            if (elevator || !fits) return 0;
            shift(next, nextSection);
            section = nextSection;
            return next - pulley.offset;
        }
        var source = (ServerLevel) pulley.getLevel();
        boolean jump = section != nextSection;
        // Do not skip a narrow intermediate shaft at high speed. Hand off at
        // most one physical gate per tick and retain the remaining distance.
        if (Math.abs(nextSection - section) > 1) {
            nextSection = section + Integer.signum(nextSection - section);
            double from = path.hops().get(nextSection - 1).ropeCut() - .5;
            double to = path.hops().get(nextSection).ropeCut() - .5;
            next = (float) ((from + to) / 2);
        }
        var shaft = path.shafts().get(nextSection);
        var destination = source.getServer().getLevel(shaft.dimension());
        if (!fits || body.isStalled() || destination == null || riders.waiting(body)
                || (remote() || nextSection != 0) && elevator && (floors == null || floors.conflict())
                || next == pulley.offset || !clear(source, next)) return hold();
        boolean changingLevel = body.level() != destination;
        if (changingLevel && (!jump || !destination.isPositionEntityTicking(BlockPos.containing(path.anchor(next))))) {
            return hold();
        }
        var passengers = riders.capture(body);
        if (changingLevel) {
            var arrived = riders.cross(body, passengers, destination, path, next, section, nextSection);
            if (arrived == null) return hold();
            body = arrived;
            pulley.movedContraption = arrived;
            floors.attach((ElevatorContraption) arrived.getContraption());
        } else {
            Vec3 previous = body.position();
            int oldAngle = path.shafts().get(section).angle();
            shift(next, nextSection);
            if (!riders.transfer(body, passengers, oldAngle - shaft.angle(), jump)) {
                place(body, previous, oldAngle, true);
                return hold();
            }
        }
        if (jump) {
            section = nextSection;
            mark(body, path, section);
            saved = remote() ? path.hops().subList(0, section).stream().map(h -> h.link()).toList() : null;
            savedCab = remote() ? body.getUUID() : null;
            pulley.setChanged();
        }
        return next - pulley.offset;
    }

    static void syncOffset(ControlledContraptionEntity car, int rise) {
        var controller = ((LiftAngles) car).aeroportal$controller();
        if (controller == null || !car.level().hasChunkAt(controller) || foreign(car)) return;
        if (car.level().getBlockEntity(controller) instanceof PulleyBlockEntity pulley
                && pulley.movedContraption == car) {
            pulley.offset = (float) (controller.getY() - 1 - car.getY() + rise);
            var drive = LiftHost.of(pulley);
            if (drive.path != null) drive.section = drive.path.index(pulley.offset);
        }
    }

    static boolean arriving(ControlledContraptionEntity car, ServerPlayer player) {
        var motor = controller(car, ((LiftAngles) car).aeroportal$controller());
        return motor != null && LiftHost.of(motor).riders.arriving(car, player);
    }

    void confirm(ServerPlayer sender, UUID transfer) {
        riders.confirm(sender, transfer);
    }

    private float hold() {
        body.setContraptionMotion(Vec3.ZERO);
        return 0;
    }

    private void shift(float next, int nextSection) {
        var target = path.anchor(next);
        if (section != nextSection) {
            place(body, target, path.shafts().get(nextSection).angle(), true);
        } else {
            body.setContraptionMotion(target.subtract(body.position()));
            body.setPos(target);
        }
    }

    static void mark(ControlledContraptionEntity car, PortalLiftRoute path, int section) {
        var data = car.getPersistentData();
        data.putBoolean(ACTIVE, true);
        data.putString(ACTIVE + "Source", path.sourceDimension().location().toString());
        data.putInt(ACTIVE + "Rise", path.shafts().get(section).rise());
    }

    public static boolean active(ControlledContraptionEntity car) {
        return car.getPersistentData().getBoolean(ACTIVE);
    }

    public static int rise(ControlledContraptionEntity car) {
        return car.getPersistentData().getInt(ACTIVE + "Rise");
    }

    public static boolean foreign(ControlledContraptionEntity car) {
        var data = car.getPersistentData();
        return data.getBoolean(ACTIVE) && data.contains(ACTIVE + "Source")
                && !car.level().dimension().location().toString().equals(data.getString(ACTIVE + "Source"));
    }

    public static void waitForMotor(ControlledContraptionEntity car, BlockPos pos) {
        if (controller(car, pos) == null) LiftRiders.supportLogin(car);
    }

    /** ControlledContraptionEntity's default controller lookup has no dimension argument. */
    public static PulleyBlockEntity controller(ControlledContraptionEntity car, BlockPos pos) {
        if (pos == null || !(car.level() instanceof ServerLevel world)) return null;
        var id = net.minecraft.resources.ResourceLocation.tryParse(car.getPersistentData().getString(ACTIVE + "Source"));
        if (id == null) return null;
        var source = world.getServer().getLevel(net.minecraft.resources.ResourceKey.create(
                net.minecraft.core.registries.Registries.DIMENSION, id));
        if (source == null) return null;
        // A player arriving at a parked remote floor can wake up a saved motor. Avoid
        // mutually perpetual tickets when neither shaft has a player nearby.
        if (world != source && (car.tickCount == 1 || car.tickCount % 20 == 0)
                && world.hasNearbyAlivePlayer(car.getX(), car.getY(), car.getZ(), 96)) {
            LiftPortalChunks.warm(source, pos);
        }
        // This lookup runs every tick on a remote car. Level.getBlockEntity would
        // refresh an UNKNOWN ticket even for a parked car with nobody nearby.
        var chunk = source.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
        return chunk != null && chunk.getBlockEntity(pos) instanceof PulleyBlockEntity p
                && p.movedContraption == car ? p : null;
    }

    public static void writeSpawn(ControlledContraptionEntity car, CompoundTag tag) {
        var data = car.getPersistentData();
        if (!data.getBoolean(ACTIVE)) return;
        tag.putString(ACTIVE + "Source", data.getString(ACTIVE + "Source"));
        tag.putInt(ACTIVE + "Rise", rise(car));
    }

    public static void readSpawn(ControlledContraptionEntity car, CompoundTag tag) {
        if (!tag.contains(ACTIVE + "Source")) return;
        var data = car.getPersistentData();
        data.putBoolean(ACTIVE, true);
        data.putString(ACTIVE + "Source", tag.getString(ACTIVE + "Source"));
        data.putInt(ACTIVE + "Rise", tag.getInt(ACTIVE + "Rise"));
    }

    // The rope's anchor decides when to transfer the entity. A lower deck can already
    // protrude through the gate, and a roof can still be in the upper shaft on return.
    private boolean clear(ServerLevel source, double offset) {
        double anchorY = path.motor().getY() - 1.0 - offset;
        for (var shaft : path.shafts()) {
            var level = source.getServer().getLevel(shaft.dimension());
            if (level == null) return false;
            for (BlockPos local : body.getContraption().getBlocks().keySet()) {
                double bottom = anchorY + local.getY();
                double from = Math.max(bottom, shaft.bottomY());
                double to = Math.min(bottom + 1, shaft.ceilingY());
                if (from < to && !clearSlice(level, shaft.mapBlock(path.motor().offset(local)),
                        from + shaft.rise(), to + shaft.rise())) return false;
            }
        }
        return true;
    }

    private static boolean clearSlice(ServerLevel level, BlockPos column, double bottom, double top) {
        int first = (int) Math.floor(bottom + 1e-6);
        int last = (int) Math.floor(top - 1e-6);
        if (first < level.getMinBuildHeight() || last >= level.getMaxBuildHeight()) return false;
        for (int y = first; y <= last; y++) {
            var pos = column.atY(y);
            if (!level.hasChunkAt(pos)) return false;
            var state = level.getBlockState(pos);
            if (!state.canBeReplaced() && !state.getCollisionShape(level, pos).isEmpty()) return false;
        }
        return true;
    }

    public static void place(ControlledContraptionEntity body, Vec3 anchor, float angle, boolean jump) {
        body.setRotationAxis(Direction.Axis.Y);
        body.setAngle(angle);
        body.setPos(anchor);
        if (jump) {
            body.setContraptionMotion(Vec3.ZERO);
            body.setOldPosAndRot();
            ((LiftAngles) body).aeroportal$snapAngle(angle);
            body.collidingEntities.clear();
        }
        if (angle != 0 && body.getContraption().bounds != null) {
            AABB box = body.getContraption().bounds;
            Vec3 a = body.toGlobalVector(new Vec3(box.minX, box.minY, box.minZ), 1);
            Vec3 b = body.toGlobalVector(new Vec3(box.maxX, box.maxY, box.maxZ), 1);
            body.setBoundingBox(new AABB(a, b));
        }
    }

    public void finish(PulleyBlockEntity pulley) {
        if (path == null || body == null || !fits || pulley.movedContraption != body || !body.isAlive()) return;
        if (remote()) place(body, body.position(), path.shafts().get(section).angle(), false);
        if (body.level() instanceof ServerLevel) {
            boolean moving = body.getDeltaMovement().lengthSqr() > 0
                    || body.getPrevPositionVec().distanceToSqr(body.position()) > 0;
            if (++sync % 10 == 0 || moving || wasMoving || riders.inTransit()) LiftPose.send(body, path.shafts().get(section));
            // An unattended cross-dimension call must finish even after the wake ticket expires.
            if (path.crossDimension() && moving && sync % 20 == 0
                    && pulley.getLevel() instanceof ServerLevel source) LiftPortalChunks.warm(source, path.motor());
            wasMoving = moving;
        }
    }

    public void release() {
        if (floors != null) floors.close();
        if (body != null) {
            body.getPersistentData().remove(ACTIVE);
            body.getPersistentData().remove(ACTIVE + "Source");
            body.getPersistentData().remove(ACTIVE + "Rise");
        }
        riders.clear();
        wasMoving = false;
        sync = 0;
        floors = null;
        path = null;
        body = null;
        saved = null;
        section = 0;
        savedCab = null;
        handled = false;
        revision = -1;
    }

    public void write(CompoundTag tag) {
        if (saved != null) {
            var route = new net.minecraft.nbt.ListTag();
            for (var hop : saved) route.add(hop.toTag());
            tag.put(ACTIVE, route);
        }
        if (savedCab != null) tag.putUUID(ACTIVE + "Cab", savedCab);
    }

    public void read(CompoundTag tag) {
        savedCab = tag.hasUUID(ACTIVE + "Cab") ? tag.getUUID(ACTIVE + "Cab") : null;
        saved = null;
        if (tag.get(ACTIVE) instanceof CompoundTag single) saved = List.of(PortalLink.fromTag(single));
        else if (tag.get(ACTIVE) instanceof net.minecraft.nbt.ListTag route && !route.isEmpty()) {
            var links = new java.util.ArrayList<PortalLink>();
            for (int i = 0; i < route.size(); i++) links.add(PortalLink.fromTag(route.getCompound(i)));
            saved = List.copyOf(links);
        }
        revision = -1;
    }
}

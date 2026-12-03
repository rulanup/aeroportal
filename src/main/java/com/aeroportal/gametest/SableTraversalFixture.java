package com.aeroportal.gametest;

import com.aeroportal.compat.SableCompat;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.Pose;
import dev.ryanhcode.sable.companion.math.BoundingBox3i;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.server.level.ServerLevel;
import org.joml.Quaterniond;
import org.joml.Vector3d;
import org.joml.Vector3dc;

/**
 * Opt-in, owned-only Sable traversal fixture for a dedicated-server GameTest harness.
 *
 * <p>Sable classes are resolved only after ModList confirms the runtime mod is exactly 1.2.2.
 * The only compile-time Sable-adjacent type is the Companion geometry type already bundled by
 * AeroPortals. This class registers no listeners and starts no processes; the harness must call
 * {@link #create} and then {@link #tick(long)} on the server game thread.
 *
 * <p>Movement mode: dynamic Sable rigid-body velocity setpoint control through the real
 * {@code RigidBodyHandle}; it is not a pose provider, a fake UUID, or a kinematic/teleport mover.
 * Sable's own server tick advances the body and emits its ordinary sublevel tracking/pose packets.
 *
 * <p>Cleanup owns only the temporary platform in the supplied initially-air, already-loaded
 * world region and the exact SubLevel allocated by this fixture. Never point it at a populated
 * build area. Content subsequently added to the temporary sublevel belongs to that temporary
 * plot and is removed with it.
 */
public final class SableTraversalFixture implements AutoCloseable {
    private static final String SABLE_VERSION = "1.2.2";
    private static final int HALF_WIDTH = 6;
    private static final int HALF_DEPTH = 4;
    private static final double PORTAL_WIDTH = 3.2;
    private static final double PORTAL_HEIGHT = 3.6;
    private static final long WARMUP_TICKS = 8L;
    private static final long ACCEL_TICKS = 18L;
    private static final long CRUISE_END_TICK = 150L;
    private static final long STOP_TICKS = 18L;
    private static final double MAX_FORWARD_METERS_PER_SECOND = 1.35;
    private static final double MAX_YAW_RADIANS_PER_SECOND = 0.34;

    private final ServerLevel level;
    private final Object container;
    private final Object subLevel;
    private final Object rigidBody;
    private final UUID id;
    private final long createdAtTick;
    private final PortalEndpoint sourceEndpoint;
    private long lastTick = Long.MIN_VALUE;
    private Pose previousObservedPose;
    private boolean translationObserved;
    private boolean rotationObserved;
    private boolean closed;

    private SableTraversalFixture(ServerLevel level, Object container, Object subLevel, Object rigidBody,
                                  UUID id, long createdAtTick, PortalEndpoint sourceEndpoint) {
        this.level = level;
        this.container = container;
        this.subLevel = subLevel;
        this.rigidBody = rigidBody;
        this.id = id;
        this.createdAtTick = createdAtTick;
        this.sourceEndpoint = sourceEndpoint;
        this.previousObservedPose = currentPose();
    }

    /**
     * Create a real Sable assembly from a 13x9 stone deck centered on {@code worldAnchor}.
     *
     * <p>{@code worldAnchor} is the deck's center block at its floor level. Every block in the
     * footprint must already be loaded and air; entities may not intersect it. If Sable is not
     * loaded, this returns empty. Any other unsupported or failed state throws with a cause.
     */
    public static Optional<SableTraversalFixture> create(ServerLevel level, BlockPos worldAnchor) {
        if (level == null || worldAnchor == null) throw new IllegalArgumentException("level and worldAnchor are required");
        if (!SableCompat.isAvailable()) return Optional.empty();

        String loadedVersion = loadedSableVersion();
        if (!SABLE_VERSION.equals(loadedVersion)) {
            throw new IllegalStateException("Sable fixture requires ModList sable=" + SABLE_VERSION + ", found " + loadedVersion);
        }
        String companionProbe = SableCompat.companionProbe();
        if (!"ok".equals(companionProbe)) {
            throw new IllegalStateException("Sable 1.2.2 Companion integration is unavailable: " + companionProbe);
        }

        Object container = callStatic("dev.ryanhcode.sable.api.sublevel.SubLevelContainer",
                "getContainer", new Class<?>[]{ServerLevel.class}, level);
        if (container == null) throw new IllegalStateException("Sable 1.2.2 has no ServerSubLevelContainer for this ServerLevel");

        List<BlockPos> platform = platformPositions(worldAnchor);
        BoundingBox3i bounds = BoundingBox3i.from(platform);
        preflight(level, worldAnchor, platform, bounds);

        Set<UUID> idsBefore = existingIds(container);
        BlockState stone = Blocks.STONE.defaultBlockState();
        List<BlockPos> written = new ArrayList<>(platform.size());
        Object assembled = null;
        try {
            for (BlockPos pos : platform) {
                if (!level.setBlock(pos, stone, 3)) throw new IllegalStateException("Could not place fixture deck block at " + pos);
                written.add(pos);
            }

            assembled = callStatic("dev.ryanhcode.sable.api.SubLevelAssemblyHelper", "assembleBlocks",
                    new Class<?>[]{ServerLevel.class, BlockPos.class, Iterable.class,
                            dev.ryanhcode.sable.companion.math.BoundingBox3ic.class},
                    level, worldAnchor.immutable(), platform, bounds);
            if (assembled == null) throw new IllegalStateException("Sable 1.2.2 assembleBlocks returned null");

            UUID id = (UUID) call(assembled, "getUniqueId", new Class<?>[0]);
            if (id == null || idsBefore.contains(id)) throw new IllegalStateException("Sable returned a missing or already-present SubLevel UUID");
            Object registered = call(container, "getSubLevel", new Class<?>[]{UUID.class}, id);
            if (registered != assembled) throw new IllegalStateException("Allocated SubLevel UUID is not registered in its real Sable container");

            Object rigidBody = callStatic("dev.ryanhcode.sable.api.physics.handle.RigidBodyHandle", "of",
                    new Class<?>[]{assembled.getClass()}, assembled);
            if (rigidBody == null || !Boolean.TRUE.equals(call(rigidBody, "isValid", new Class<?>[0]))) {
                throw new IllegalStateException("Sable allocated the SubLevel but its real RigidBodyHandle is not valid");
            }

            long gameTick = level.getGameTime();
            SableCompat.refresh(level, gameTick);
            Optional<Pose> indexedPose = SableCompat.poseOfSubLevel(id);
            if (indexedPose.isEmpty()) {
                throw new IllegalStateException("SableCompat.poseOfSubLevel(" + id + ") is empty after a real assembly and refresh");
            }

            Vector3d worldDoorCenter = new Vector3d(worldAnchor.getX() + 0.5, worldAnchor.getY() + 2.75, worldAnchor.getZ() + 0.5);
            Pose pose = indexedPose.get();
            Quaterniond inverseRotation = new Quaterniond(pose.rotation()).conjugate().normalize();
            Vector3d localOrigin = inverseRotation.transform(new Vector3d(worldDoorCenter).sub(pose.position()));
            Vector3d localWidth = inverseRotation.transform(new Vector3d(1.0, 0.0, 0.0)).normalize();
            Vector3d localHeight = inverseRotation.transform(new Vector3d(0.0, 1.0, 0.0)).normalize();
            PortalEndpoint endpoint = PortalEndpoint.onSubLevel(id, localOrigin, localWidth, localHeight,
                    PORTAL_WIDTH, PORTAL_HEIGHT);

            return Optional.of(new SableTraversalFixture(level, container, assembled, rigidBody, id,
                    gameTick, endpoint));
        } catch (Throwable failure) {
            Throwable cleanupFailure = null;
            try {
                removeNewSubLevels(container, idsBefore);
            } catch (Throwable cleanup) {
                cleanupFailure = cleanup;
            }
            restoreOnlyFixtureBlocks(level, written, stone);
            if (cleanupFailure != null) failure.addSuppressed(cleanupFailure);
            if (failure instanceof RuntimeException runtime) throw runtime;
            throw new IllegalStateException("Could not create real Sable 1.2.2 traversal fixture", failure);
        }
    }

    /** The actual UUID returned by Sable's allocated ServerSubLevel. */
    public UUID id() { return id; }

    /** A portal endpoint in the real sublevel's plot-local coordinates. */
    public PortalEndpoint sourceEndpoint() { return sourceEndpoint; }

    /** Read the current logical pose through AeroPortals' real SableCompat index. */
    public Pose currentPose() {
        ensureOpen();
        SableCompat.refresh(level, level.getGameTime());
        return SableCompat.poseOfSubLevel(id).orElseThrow(() ->
                new IllegalStateException("SableCompat.poseOfSubLevel(" + id + ") became empty"));
    }

    /**
     * Drive the true dynamic Sable body once for a monotonically increasing server game tick.
     * Sable's normal server tick performs integration and networking; this method does not tick
     * the game or start a process.
     */
    public void tick(long gameTick) {
        ensureOpen();
        if (lastTick != Long.MIN_VALUE && gameTick <= lastTick) {
            throw new IllegalArgumentException("fixture tick must increase: previous=" + lastTick + ", now=" + gameTick);
        }
        lastTick = gameTick;
        SableCompat.refresh(level, gameTick);

        Pose pose = SableCompat.poseOfSubLevel(id).orElseThrow(() ->
                new IllegalStateException("SableCompat lost the real SubLevel pose for " + id));
        if (pose.position().distanceSquared(previousObservedPose.position()) > 1.0e-5) translationObserved = true;
        double orientationDot = Math.abs(new Quaterniond(pose.rotation()).normalize()
                .dot(new Quaterniond(previousObservedPose.rotation()).normalize()));
        if (1.0 - orientationDot > 1.0e-7) rotationObserved = true;
        previousObservedPose = pose;

        long elapsed = Math.max(0L, gameTick - createdAtTick);
        double ramp = Math.min(1.0, Math.max(0.0, (elapsed - WARMUP_TICKS) / (double) ACCEL_TICKS));
        if (elapsed >= CRUISE_END_TICK) {
            ramp *= Math.max(0.0, 1.0 - (elapsed - CRUISE_END_TICK) / (double) STOP_TICKS);
        }
        Vector3d desiredLinear = new Vector3d(0.0, 0.0, MAX_FORWARD_METERS_PER_SECOND * ramp);
        Vector3d desiredAngular = new Vector3d(0.0, MAX_YAW_RADIANS_PER_SECOND * ramp, 0.0);
        Vector3d currentLinear = (Vector3d) call(rigidBody, "getLinearVelocity",
                new Class<?>[]{Vector3d.class}, new Vector3d());
        Vector3d currentAngular = (Vector3d) call(rigidBody, "getAngularVelocity",
                new Class<?>[]{Vector3d.class}, new Vector3d());
        if (!Boolean.TRUE.equals(call(rigidBody, "isValid", new Class<?>[0]))) {
            throw new IllegalStateException("Sable RigidBodyHandle became invalid for " + id);
        }
        invoke(rigidBody, "addLinearAndAngularVelocity",
                new Class<?>[]{Vector3dc.class, Vector3dc.class},
                desiredLinear.sub(currentLinear), desiredAngular.sub(currentAngular));
    }

    /** Whether Sable's own tracking system currently lists this real server player. */
    public boolean isTrackedBy(UUID playerId) {
        ensureOpen();
        if (playerId == null) return false;
        Object tracking = call(subLevel, "getTrackingPlayers", new Class<?>[0]);
        return tracking instanceof Collection<?> players && players.contains(playerId);
    }

    /** True only after a later Sable tick exposed actual logical translation from the physics body. */
    public boolean observedTranslation() { return translationObserved; }

    /** True only after a later Sable tick exposed actual logical rotation from the physics body. */
    public boolean observedRotation() { return rotationObserved; }

    /** Explicitly identifies the control path used by this fixture. */
    public String motionMode() { return "dynamic-rigid-body-velocity-setpoint"; }

    @Override
    public void close() {
        if (closed) return;
        try {
            if (Boolean.TRUE.equals(call(rigidBody, "isValid", new Class<?>[0]))) {
                Vector3d currentLinear = (Vector3d) call(rigidBody, "getLinearVelocity",
                        new Class<?>[]{Vector3d.class}, new Vector3d());
                Vector3d currentAngular = (Vector3d) call(rigidBody, "getAngularVelocity",
                        new Class<?>[]{Vector3d.class}, new Vector3d());
                invoke(rigidBody, "addLinearAndAngularVelocity",
                        new Class<?>[]{Vector3dc.class, Vector3dc.class},
                        new Vector3d(currentLinear).negate(), new Vector3d(currentAngular).negate());
            }
            Class<?> subLevelType = Class.forName("dev.ryanhcode.sable.sublevel.SubLevel");
            Class<?> removalReasonType = Class.forName("dev.ryanhcode.sable.sublevel.storage.SubLevelRemovalReason");
            @SuppressWarnings({"unchecked", "rawtypes"})
            Object removedReason = Enum.valueOf((Class<? extends Enum>) removalReasonType.asSubclass(Enum.class), "REMOVED");
            invoke(container, "removeSubLevel", new Class<?>[]{subLevelType, removalReasonType}, subLevel, removedReason);
            call(container, "processSubLevelRemovals", new Class<?>[0]);
            Object stillRegistered = call(container, "getSubLevel", new Class<?>[]{UUID.class}, id);
            if (stillRegistered != null) throw new IllegalStateException("Sable did not remove fixture SubLevel " + id);
            closed = true;
        } catch (Throwable failure) {
            if (failure instanceof RuntimeException runtime) throw runtime;
            throw new IllegalStateException("Could not clean up only fixture-owned Sable SubLevel " + id, failure);
        }
    }

    private void ensureOpen() {
        if (closed) throw new IllegalStateException("Sable traversal fixture is closed");
    }

    private static List<BlockPos> platformPositions(BlockPos anchor) {
        List<BlockPos> result = new ArrayList<>((HALF_WIDTH * 2 + 1) * (HALF_DEPTH * 2 + 1));
        for (int dx = -HALF_WIDTH; dx <= HALF_WIDTH; dx++) {
            for (int dz = -HALF_DEPTH; dz <= HALF_DEPTH; dz++) {
                result.add(anchor.offset(dx, 0, dz).immutable());
            }
        }
        return result;
    }

    private static void preflight(ServerLevel level, BlockPos anchor, List<BlockPos> platform, BoundingBox3i bounds) {
        if (level.isClientSide()) throw new IllegalArgumentException("fixture requires ServerLevel");
        if (!level.getWorldBorder().isWithinBounds(anchor)) throw new IllegalStateException("fixture anchor is outside world border");
        if (SableCompat.subLevelAt(level, new Vector3d(anchor.getX() + 0.5, anchor.getY() + 0.5, anchor.getZ() + 0.5)).isPresent()) {
            throw new IllegalStateException("fixture anchor is already inside a Sable SubLevel; refusing nested assembly");
        }
        for (BlockPos pos : platform) {
            if (pos.getY() < level.getMinBuildHeight() || pos.getY() >= level.getMaxBuildHeight()) {
                throw new IllegalStateException("fixture footprint exceeds build height at " + pos);
            }
            if (!level.getWorldBorder().isWithinBounds(pos) || !level.hasChunkAt(pos)) {
                throw new IllegalStateException("fixture footprint must be inside the border and already loaded: " + pos);
            }
            if (!level.getBlockState(pos).isAir()) {
                throw new IllegalStateException("fixture footprint is not empty; refusing to replace world block at " + pos);
            }
            if (SableCompat.subLevelAt(level, new Vector3d(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5)).isPresent()) {
                throw new IllegalStateException("fixture footprint overlaps an existing Sable SubLevel at " + pos);
            }
        }
        AABB box = bounds.toAABB();
        List<Entity> intersecting = level.getEntities((Entity) null, box);
        if (!intersecting.isEmpty()) {
            throw new IllegalStateException("fixture footprint intersects " + intersecting.size() + " existing entity/entities; refusing assembly");
        }
    }

    private static Set<UUID> existingIds(Object container) {
        Set<UUID> ids = new HashSet<>();
        Object levels = call(container, "getAllSubLevels", new Class<?>[0]);
        if (!(levels instanceof Iterable<?> iterable)) throw new IllegalStateException("Sable container did not expose its SubLevels");
        for (Object item : iterable) {
            Object value = call(item, "getUniqueId", new Class<?>[0]);
            if (value instanceof UUID uuid) ids.add(uuid);
        }
        return ids;
    }

    private static void removeNewSubLevels(Object container, Set<UUID> idsBefore) {
        Object levels = call(container, "getAllSubLevels", new Class<?>[0]);
        if (!(levels instanceof Iterable<?> iterable)) return;
        List<Object> added = new ArrayList<>();
        for (Object item : iterable) {
            Object id = call(item, "getUniqueId", new Class<?>[0]);
            if (id instanceof UUID uuid && !idsBefore.contains(uuid)) added.add(item);
        }
        for (Object item : added) {
            Class<?> subLevelType = loadClass("dev.ryanhcode.sable.sublevel.SubLevel");
            Class<?> reasonType = loadClass("dev.ryanhcode.sable.sublevel.storage.SubLevelRemovalReason");
            @SuppressWarnings({"unchecked", "rawtypes"})
            Object reason = Enum.valueOf((Class<? extends Enum>) reasonType.asSubclass(Enum.class), "REMOVED");
            invoke(container, "removeSubLevel", new Class<?>[]{subLevelType, reasonType}, item, reason);
        }
        call(container, "processSubLevelRemovals", new Class<?>[0]);
    }

    private static void restoreOnlyFixtureBlocks(ServerLevel level, Iterable<BlockPos> positions, BlockState fixtureState) {
        BlockState air = Blocks.AIR.defaultBlockState();
        for (BlockPos pos : positions) {
            // Only clear the exact block state placed by this fixture. Never erase a later user edit.
            if (level.getBlockState(pos).equals(fixtureState)) level.setBlock(pos, air, 3);
        }
    }

    private static String loadedSableVersion() {
        Object optional = callStatic("net.neoforged.fml.ModList", "getModContainerById",
                new Class<?>[]{String.class}, "sable");
        if (!(optional instanceof Optional<?> modContainer) || modContainer.isEmpty()) {
            throw new IllegalStateException("ModList reports sable loaded but exposes no mod container");
        }
        Object info = call(modContainer.get(), "getModInfo", new Class<?>[0]);
        Object version = call(info, "getVersion", new Class<?>[0]);
        return String.valueOf(version);
    }

    private static Class<?> loadClass(String className) {
        try {
            return Class.forName(className);
        } catch (ClassNotFoundException failure) {
            throw new IllegalStateException("Required runtime class is absent: " + className, failure);
        }
    }

    private static Object callStatic(String className, String method, Class<?>[] parameterTypes, Object... args) {
        try {
            Class<?> type = Class.forName(className);
            return invoke(type, method, parameterTypes, args);
        } catch (ClassNotFoundException failure) {
            throw new IllegalStateException("Required runtime class is absent: " + className, failure);
        }
    }

    private static Object call(Object receiver, String method, Class<?>[] parameterTypes, Object... args) {
        return invoke(receiver, method, parameterTypes, args);
    }

    private static Object invoke(Object receiver, String method, Class<?>[] parameterTypes, Object... args) {
        if (receiver == null) throw new IllegalStateException("Cannot call " + method + " on null");
        Class<?> type = receiver instanceof Class<?> staticType ? staticType : receiver.getClass();
        try {
            Method target = type.getMethod(method, parameterTypes);
            return target.invoke(receiver instanceof Class<?> ? null : receiver, args);
        } catch (InvocationTargetException failure) {
            Throwable cause = failure.getCause() == null ? failure : failure.getCause();
            if (cause instanceof RuntimeException runtime) throw runtime;
            throw new IllegalStateException("Sable call " + type.getName() + "." + method + " failed", cause);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Sable 1.2.2 API method missing or inaccessible: " + type.getName() + "." + method, failure);
        }
    }
}

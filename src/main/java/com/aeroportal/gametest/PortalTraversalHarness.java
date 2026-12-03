package com.aeroportal.gametest;

import com.aeroportal.AeroPortals;
import com.aeroportal.mixin.ServerGamePacketListenerAccessor;
import com.aeroportal.net.PortalTraversalAdvancePayload;
import com.aeroportal.net.PortalTraversalSetupPayload;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalLinkManager;
import com.aeroportal.teleport.PortalTraversalDiagnostics;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.GameType;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import net.neoforged.neoforge.network.PacketDistributor;
import org.joml.Vector3d;

/** Dedicated-server, one-player controller for real LocalPlayer traversal runs. */
@EventBusSubscriber(modid = AeroPortals.MODID, bus = EventBusSubscriber.Bus.GAME)
public final class PortalTraversalHarness {
    private static final Path MARKER = Path.of("aeroportal-traversal-server.txt");
    private static final long STAGE_TIMEOUT_TICKS = 600L;
    private static final Vector3d AXIS_W = new Vector3d(1, 0, 0);
    private static final Vector3d AXIS_H = new Vector3d(0, 1, 0);
    private static final Map<UUID, Session> SESSIONS = new HashMap<>();

    private enum State { WAIT_INITIAL_VANILLA_ACK, WAIT_RESULT, WAIT_ADVANCE, COMPLETE, FAILED }

    private static final class Session {
        final ServerPlayer player;
        final PortalLinkManager links;
        PortalLinkManager.PortalPair pair;
        int stage;
        int leg;
        long acceptedBaseline;
        long rejectedBaseline;
        long deferredBaseline;
        long fallbackBaseline;
        long duplicateBaseline;
        long stageStarted;
        long acceptedAt;
        long acceptedSequence;
        double acceptedX;
        double acceptedY;
        double acceptedZ;
        State state;

        Session(ServerPlayer player, PortalLinkManager links) {
            this.player = player;
            this.links = links;
        }
    }

    private PortalTraversalHarness() { }

    public static boolean enabled() {
        return PortalTraversalDiagnostics.enabled() && Boolean.getBoolean("aeroportal.traversalHarness");
    }

    @SubscribeEvent
    public static void onPlayerLogin(PlayerEvent.PlayerLoggedInEvent event) {
        if (!enabled() || !(event.getEntity() instanceof ServerPlayer player)) return;
        if (!player.server.isDedicatedServer()) {
            writeMarker("status=FAILED\nreason=traversal harness requires a dedicated server, not integrated singleplayer\n");
            return;
        }
        if (!SESSIONS.isEmpty()) {
            writeMarker("status=FAILED\nreason=traversal harness permits exactly one connected client\n");
            return;
        }
        PortalLinkManager links = AeroPortals.links();
        if (links == null) {
            writeMarker("status=FAILED\nreason=portal link manager is unavailable at player login\n");
            return;
        }

        Session session = new Session(player, links);
        SESSIONS.put(player.getUUID(), session);
        session.stage = 0;
        session.leg = 0;
        configureFlight(session, PortalTraversalSetupPayload.STRAIGHT);
        Vector3d start = new Vector3d(player.getX(), player.getY() + 40.0, player.getZ() + 5.0);
        player.teleportTo(player.serverLevel(), start.x, start.y, start.z, stageYaw(0, 0), 0.0f);
        session.pair = createPairAhead(session, PortalTraversalSetupPayload.STRAIGHT);
        if (session.pair == null) {
            fail(session, "could not create the initial same-dimension portal pair");
            return;
        }
        // This is the only vanilla teleport used by the static sweep sequence. It initializes the client;
        // the remaining stages keep the same live LocalPlayer and advance through ordinary movement.
        session.state = State.WAIT_INITIAL_VANILLA_ACK;
        session.stageStarted = player.serverLevel().getGameTime();
        baseline(session);
        writeMarker("status=RUNNING\nstage=0 straight\ninitialTeleport=awaiting-vanilla-position-ack\n"
                + "pairId=" + session.pair.pairId() + "\nsable=NOT_RUN\n");
        AeroPortals.LOGGER.info("[portal-traversal-harness] initialized dedicated traversal for {} pair={}",
                player.getGameProfile().getName(), session.pair.pairId());
    }

    @SubscribeEvent
    public static void onServerTick(ServerTickEvent.Post event) {
        if (!enabled() || SESSIONS.isEmpty()) return;
        long now = event.getServer().overworld().getGameTime();
        for (Session session : SESSIONS.values()) {
            if (session.state == State.COMPLETE || session.state == State.FAILED) continue;
            if (session.state == State.WAIT_INITIAL_VANILLA_ACK) {
                if (now - session.stageStarted > 200L) {
                    fail(session, "vanilla initialization teleport was not acknowledged within 200 ticks");
                    continue;
                }
                if (((ServerGamePacketListenerAccessor) session.player.connection)
                        .aeroportal$getAwaitingPositionFromClient() == null) {
                    if (!session.player.connection.hasChannel(PortalTraversalSetupPayload.TYPE)) {
                        fail(session, "client did not negotiate traversal setup payload");
                        continue;
                    }
                    if (!session.player.connection.hasChannel(com.aeroportal.net.PortalPredictSweepPayload.TYPE)
                            || !session.player.connection.hasChannel(com.aeroportal.net.PortalPredictionResultPayload.TYPE)) {
                        fail(session, "client did not negotiate the production v3 sweep and result payloads");
                        continue;
                    }
                    sendSetup(session, false);
                    session.state = State.WAIT_RESULT;
                    session.stageStarted = now;
                    baseline(session);
                    writeMarker("status=RUNNING\nstage=0 straight\ninitialTeleport=ACKED\nclientSetup=SENT\n"
                            + "pairId=" + session.pair.pairId() + "\nsable=NOT_RUN\n");
                }
                continue;
            }

            long accepted = PortalTraversalDiagnostics.count("server.accepted");
            long rejected = PortalTraversalDiagnostics.count("server.rejected");
            long deferred = PortalTraversalDiagnostics.count("server.deferred");
            long fallback = PortalTraversalDiagnostics.count("server.fallback");
            long duplicate = PortalTraversalDiagnostics.count("server.duplicate");
            if (fallback > session.fallbackBaseline) {
                fail(session, "server used prediction fallback during a client-predicted traversal");
                continue;
            }
            if (duplicate > session.duplicateBaseline) {
                fail(session, "server observed a duplicate traversal result; latestSeq="
                        + PortalTraversalDiagnostics.latest("server.duplicate"));
                continue;
            }
            if (rejected > session.rejectedBaseline) {
                fail(session, "production server rejected a traversal sweep; latestSeq="
                        + PortalTraversalDiagnostics.latest("server.rejected"));
                continue;
            }
            if (deferred > session.deferredBaseline) {
                fail(session, "production server deferred a sweep; latestSeq="
                        + PortalTraversalDiagnostics.latest("server.deferred"));
                continue;
            }
            if (session.state == State.WAIT_RESULT && accepted > session.acceptedBaseline) {
                session.acceptedSequence = PortalTraversalDiagnostics.latest("server.accepted");
                session.acceptedAt = now;
                session.acceptedX = session.player.getX();
                session.acceptedY = session.player.getY();
                session.acceptedZ = session.player.getZ();
                session.state = State.WAIT_ADVANCE;
                writeMarker("status=RUNNING\nstage=" + stageName(session.stage) + "\nleg=" + session.leg
                        + "\nserverAcceptedSequence=" + session.acceptedSequence
                        + "\nclientMovingPostPrediction=true\nsable=NOT_RUN\n");
                continue;
            }
            if (session.state == State.WAIT_RESULT && now - session.stageStarted > STAGE_TIMEOUT_TICKS) {
                fail(session, "no production server.accepted event before stage timeout; stage="
                        + stageName(session.stage) + " rejected=" + rejected + " deferred=" + deferred);
            } else if (session.state == State.WAIT_ADVANCE && now - session.acceptedAt > 200L) {
                fail(session, "client did not finish 12 post-accept movement ticks and request the next stage");
            }
        }
    }

    /** Called by the dedicated server packet handler on the server main thread. */
    public static void advance(ServerPlayer player, PortalTraversalAdvancePayload payload) {
        if (!enabled()) return;
        Session session = SESSIONS.get(player.getUUID());
        if (session == null || session.player != player || session.state != State.WAIT_ADVANCE) return;
        if (payload.stage() != session.stage || payload.leg() != session.leg
                || payload.acceptedSequence() != session.acceptedSequence
                || PortalTraversalDiagnostics.latest("server.accepted") != session.acceptedSequence) {
            fail(session, "stale or mismatched controller advance; received stage=" + payload.stage()
                    + " leg=" + payload.leg() + " seq=" + payload.acceptedSequence()
                    + " expected seq=" + session.acceptedSequence);
            return;
        }
        double settledDistance = Math.sqrt(square(player.getX() - session.acceptedX)
                + square(player.getY() - session.acceptedY) + square(player.getZ() - session.acceptedZ));
        if (settledDistance < 0.15) {
            fail(session, "the live server player did not continue moving after v3 acceptance; distance="
                    + settledDistance);
            return;
        }

        if (session.stage == PortalTraversalSetupPayload.ROUND_TRIP && session.leg == 1) {
            completeStaticRun(session);
            return;
        }
        if (session.stage == PortalTraversalSetupPayload.ROUND_TRIP && session.leg == 0) {
            session.leg = 1;
            configureFlight(session, PortalTraversalSetupPayload.ROUND_TRIP);
            baseline(session);
            sendSetup(session, true);
            session.state = State.WAIT_RESULT;
            session.stageStarted = player.serverLevel().getGameTime();
            writeMarker("status=RUNNING\nstage=round-trip\nleg=1 reverse-through-live-exit=true\n"
                    + "pairId=" + session.pair.pairId() + "\nsable=NOT_RUN\n");
            return;
        }

        if (session.pair != null) session.links.removePair(session.pair.pairId());
        session.stage++;
        session.leg = 0;
        configureFlight(session, session.stage);
        session.pair = createPairAhead(session, session.stage);
        if (session.pair == null) {
            fail(session, "could not create the next dynamic portal pair at the live player position");
            return;
        }
        baseline(session);
        sendSetup(session, true);
        session.state = State.WAIT_RESULT;
        session.stageStarted = player.serverLevel().getGameTime();
        writeMarker("status=RUNNING\nstage=" + stageName(session.stage) + "\nreusePosition=true\n"
                + "priorAcceptedSequence=" + payload.acceptedSequence()
                + "\npairId=" + session.pair.pairId() + "\nsable=NOT_RUN\n");
    }

    private static PortalLinkManager.PortalPair createPairAhead(Session session, int stage) {
        float yaw = stageYaw(stage, stage == PortalTraversalSetupPayload.ROUND_TRIP ? session.leg : 0);
        Vector3d position = new Vector3d(session.player.getX(), session.player.getY(), session.player.getZ());
        double yawRadians = Math.toRadians(yaw);
        Vector3d forward = new Vector3d(-Math.sin(yawRadians), 0.0, Math.cos(yawRadians)).normalize();
        // Five forward units leave a full approach lead; the diagonal flight track uses a wide aperture
        // so the actual swept intersection remains legal even when the tick endpoint overshoots.
        double travelToPlane = 5.0;
        double hitX = position.x + forward.x * travelToPlane;
        double planeZ = position.z + forward.z * travelToPlane;
        Vector3d aOrigin = new Vector3d(hitX - 1.0, position.y - 1.0, planeZ);
        Vector3d bOrigin = new Vector3d(aOrigin).add(32.0, 0.0, 0.0);
        PortalEndpoint a = PortalEndpoint.world(aOrigin, AXIS_W, AXIS_H, 2.0, 3.0);
        PortalEndpoint b = PortalEndpoint.world(bOrigin, AXIS_W, AXIS_H, 2.0, 3.0);
        return session.links.createPair(a, b, session.player.serverLevel().dimension(),
                session.player.serverLevel().dimension());
    }

    private static void configureFlight(Session session, int stage) {
        if (!session.player.gameMode.isCreative()) {
            session.player.gameMode.changeGameModeForPlayer(GameType.CREATIVE);
        }
        var abilities = session.player.getAbilities();
        abilities.mayfly = true;
        abilities.flying = true;
        abilities.setFlyingSpeed(stageSpeed(stage));
        session.player.onUpdateAbilities();
    }

    private static float stageSpeed(int stage) {
        return stage == PortalTraversalSetupPayload.DIAGONAL_HIGH_SPEED ? 0.20f : 0.05f;
    }

    private static int stageTicksPerRender(int stage) {
        return switch (stage) {
            case PortalTraversalSetupPayload.LOW_FPS_TWO_TICKS -> 2;
            case PortalTraversalSetupPayload.LOW_FPS_FIVE_TICKS -> 5;
            case PortalTraversalSetupPayload.LOW_FPS_TEN_TICKS -> 10;
            default -> 1;
        };
    }

    private static float stageYaw(int stage, int leg) {
        if (stage == PortalTraversalSetupPayload.ROUND_TRIP && leg == 1) return 180.0f;
        return switch (stage) {
            case PortalTraversalSetupPayload.STRAIGHT,
                 PortalTraversalSetupPayload.LOW_FPS_ONE_TICK,
                 PortalTraversalSetupPayload.LOW_FPS_FIVE_TICKS,
                 PortalTraversalSetupPayload.ROUND_TRIP -> 180.0f;
            case PortalTraversalSetupPayload.DIAGONAL_HIGH_SPEED -> -100.0f;
            default -> 0.0f;
        };
    }

    private static void sendSetup(Session session, boolean reusePosition) {
        if (!session.player.connection.hasChannel(PortalTraversalSetupPayload.TYPE)) {
            fail(session, "client traversal setup channel is unavailable");
            return;
        }
        net.neoforged.neoforge.network.PacketDistributor.sendToPlayer(session.player,
                new PortalTraversalSetupPayload(session.stage, session.leg, reusePosition,
                        session.pair.pairId(), session.player.getX(), session.player.getY(), session.player.getZ(),
                        stageYaw(session.stage, session.leg), stageSpeed(session.stage),
                        stageTicksPerRender(session.stage)));
    }

    private static void baseline(Session session) {
        session.acceptedBaseline = PortalTraversalDiagnostics.count("server.accepted");
        session.rejectedBaseline = PortalTraversalDiagnostics.count("server.rejected");
        session.deferredBaseline = PortalTraversalDiagnostics.count("server.deferred");
        session.fallbackBaseline = PortalTraversalDiagnostics.count("server.fallback");
        session.duplicateBaseline = PortalTraversalDiagnostics.count("server.duplicate");
    }

    private static String stageName(int stage) {
        return switch (stage) {
            case PortalTraversalSetupPayload.STRAIGHT -> "straight";
            case PortalTraversalSetupPayload.DIAGONAL_HIGH_SPEED -> "high-speed-diagonal-sweep";
            case PortalTraversalSetupPayload.LOW_FPS_ONE_TICK -> "low-fps-1-tick-per-render";
            case PortalTraversalSetupPayload.LOW_FPS_TWO_TICKS -> "low-fps-2-ticks-per-render";
            case PortalTraversalSetupPayload.LOW_FPS_FIVE_TICKS -> "low-fps-5-ticks-per-render";
            case PortalTraversalSetupPayload.LOW_FPS_TEN_TICKS -> "low-fps-10-ticks-per-render";
            default -> "quick-round-trip";
        };
    }

    private static void completeStaticRun(Session session) {
        session.state = State.COMPLETE;
        String reason = "real Sable 1.2.2 assembly/physics stage is intentionally uncovered: this harness "
                + "does not create a fake sublevel; a version-pinned Create/Aeronautics physical-ship fixture "
                + "must be added and verified in the matching integration runtime";
        writeMarker("status=INCOMPLETE\nstaticStages=7\nlastAcceptedSequence=" + session.acceptedSequence
                + "\nsableStage=NOT_IMPLEMENTED\nsableReason=" + reason + "\n"
                + "diagnostics=" + PortalTraversalDiagnostics.snapshot() + "\n");
        AeroPortals.LOGGER.warn("[portal-traversal-harness] static traversal phases finished; Sable remains uncovered: {}", reason);
    }

    private static void fail(Session session, String reason) {
        session.state = State.FAILED;
        writeMarker("status=FAILED\nstage=" + stageName(session.stage) + "\nleg=" + session.leg
                + "\nreason=" + reason + "\nserverDiagnostics=" + PortalTraversalDiagnostics.snapshot() + "\n");
        AeroPortals.LOGGER.error("[portal-traversal-harness] {}", reason);
    }

    private static void writeMarker(String text) {
        try {
            Files.writeString(MARKER, text);
        } catch (IOException exception) {
            AeroPortals.LOGGER.error("[portal-traversal-harness] cannot write {}", MARKER, exception);
        }
    }

    private static double square(double value) { return value * value; }
}

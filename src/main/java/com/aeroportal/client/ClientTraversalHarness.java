package com.aeroportal.client;

import com.aeroportal.AeroPortals;
import com.aeroportal.net.PortalTraversalAdvancePayload;
import com.aeroportal.net.PortalTraversalSetupPayload;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.teleport.PortalTraversalDiagnostics;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.locks.LockSupport;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.player.LocalPlayer;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RenderFrameEvent;
import net.neoforged.neoforge.network.PacketDistributor;
import org.joml.Vector3d;

/** Opt-in real LocalPlayer driver. Movement, codec, prediction and result handling remain production-owned. */
@EventBusSubscriber(modid = AeroPortals.MODID, value = Dist.CLIENT)
public final class ClientTraversalHarness {
    private static final Path MARKER = Path.of("aeroportal-traversal-client.txt");
    private static final Path EVIDENCE = Path.of("aeroportal-traversal-evidence");
    private static final int SETTLE_TICKS = 12;
    private static final int VERIFY_TICKS = 12;
    private static final int TIMEOUT_TICKS = 1200;
    private enum Phase { IDLE, SETTLING, MOVING, WAIT_RESULT, VERIFYING, FAILED, COMPLETE }
    private static Phase phase = Phase.IDLE;
    private static PortalTraversalSetupPayload setup;
    private static PortalGeometry source;
    private static Vector3d previousTickFeet;
    private static Vector3d acceptedFeet;
    private static Vector3d intersectionLocal;
    private static Vector3d crossingEndpointLocal;
    private static long predictedBaseline, acceptedBaseline, rejectedBaseline, deferredBaseline, correctionBaseline;
    private static long sequence;
    private static int stageTicks, settleTicks, verificationTicks, totalTicks, previousRenderTick;
    private static int motionTicks, frames, maxTicksPerFrame;
    private static double maxTickStep;
    private static boolean kicked;

    private ClientTraversalHarness() { }

    public static boolean enabled() {
        return "1".equals(System.getenv("AEROPORTAL_TRAVERSAL"))
                && Boolean.getBoolean("aeroportal.traversalHarness");
    }

    /** Test-controller setup only; this method never changes player position or interpolation endpoints. */
    public static void acceptSetup(PortalTraversalSetupPayload value) {
        if (!enabled()) return;
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer player = mc.player;
        if (player == null || mc.level == null || mc.getConnection() == null) {
            fail("setup arrived before LocalPlayer/ClientLevel/network were ready");
            return;
        }
        if (!mc.getConnection().hasChannel(com.aeroportal.net.PortalPredictSweepPayload.TYPE)
                || !mc.getConnection().hasChannel(com.aeroportal.net.PortalPredictionResultPayload.TYPE)) {
            fail("production v3 sweep and S2C result channels were not negotiated");
            return;
        }
        stopInput();
        double distance = feet(player).distance(new Vector3d(value.x(), value.y(), value.z()));
        if (distance > (value.reusePosition() ? 24.0 : 1.5)) {
            fail("setup did not match the live acknowledged position; distance=" + distance);
            return;
        }
        if (!value.reusePosition() && setup != null) {
            fail("refusing repeated initialization; the harness permits one vanilla setup teleport only");
            return;
        }
        setup = value;
        source = null;
        double nearest = Double.MAX_VALUE;
        for (PortalLink link : ClientPortalCache.links()) {
            if (!link.pairId().equals(value.pairId())) continue;
            PortalGeometry candidate = link.a().resolve(PortalRenderHook.frameProvider());
            double candidateDistance = candidate.origin().distance(feet(player));
            if (candidateDistance < nearest) {
                nearest = candidateDistance;
                source = candidate;
            }
        }
        if (source == null) {
            fail("server setup pair was not present in the real ClientPortalCache sync");
            return;
        }
        if (!player.getAbilities().mayfly) {
            fail("server creative flight abilities had not arrived before setup");
            return;
        }
        player.getAbilities().flying = true;
        player.getAbilities().setFlyingSpeed(value.flyingSpeed());
        player.setYRot(value.yaw());
        player.setXRot(0.0f);
        phase = Phase.SETTLING;
        stageTicks = settleTicks = verificationTicks = motionTicks = frames = maxTicksPerFrame = 0;
        previousRenderTick = totalTicks;
        maxTickStep = 0.0;
        kicked = false;
        sequence = 0L;
        acceptedFeet = intersectionLocal = crossingEndpointLocal = null;
        previousTickFeet = feet(player);
        predictedBaseline = PortalTraversalDiagnostics.count("client.predicted");
        acceptedBaseline = PortalTraversalDiagnostics.count("client.accepted");
        rejectedBaseline = PortalTraversalDiagnostics.count("client.rejected");
        deferredBaseline = PortalTraversalDiagnostics.count("client.deferred");
        correctionBaseline = PortalTraversalDiagnostics.count("client.vanillaPosition");
        marker("status=RUNNING", "phase=SETTLING", "setupPositionDistance=" + distance,
                "initialVanillaTeleport=" + (value.reusePosition() ? "NOT_REPEATED" : "ACKED"));
    }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void onTickPre(ClientTickEvent.Pre event) {
        if (!active()) return;
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer player = mc.player;
        if (player == null || mc.level == null) {
            fail("world/player disappeared during the traversal run");
            return;
        }
        observePrediction(player);
        if (!active()) return;
        if (phase == Phase.SETTLING || phase == Phase.MOVING) {
            player.setYRot(setup.yaw());
            player.setXRot(0.0f);
        }
        boolean moving = phase == Phase.MOVING || phase == Phase.WAIT_RESULT || phase == Phase.VERIFYING;
        mc.options.keyUp.setDown(moving);
        if (moving && phase == Phase.MOVING && !kicked) {
            kicked = true;
            // One explicit initial velocity goes through LocalPlayer.tick and its vanilla sendPosition.
            // No position packet, prediction method, service or fabricated payload is invoked here.
            double speed = setup.stage() == PortalTraversalSetupPayload.DIAGONAL_HIGH_SPEED ? 3.6 : 0.35;
            double yaw = Math.toRadians(setup.yaw());
            player.setDeltaMovement(-Math.sin(yaw) * speed, 0.0, Math.cos(yaw) * speed);
        }
        if (!moving) previousTickFeet = feet(player);
    }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void onTickPost(ClientTickEvent.Post event) {
        totalTicks++;
        if (!active()) return;
        LocalPlayer player = Minecraft.getInstance().player;
        if (player == null) {
            fail("LocalPlayer vanished during the traversal tick");
            return;
        }
        stageTicks++;
        if (phase == Phase.SETTLING) {
            if (++settleTicks == 2) capture("pre-crossing");
            if (settleTicks >= SETTLE_TICKS) {
                phase = Phase.MOVING;
                previousTickFeet = feet(player);
                previousRenderTick = totalTicks;
                marker("status=RUNNING", "phase=MOVING", "feet=" + previousTickFeet,
                        "sourceOrigin=" + source.origin(), "sourceNormal=" + source.normal());
            }
            return;
        }
        boolean alreadyMapped = PortalTraversalDiagnostics.count("client.predicted") > predictedBaseline;
        if (phase == Phase.MOVING && !alreadyMapped) {
            Vector3d current = feet(player);
            if (previousTickFeet != null) {
                double step = current.distance(previousTickFeet);
                maxTickStep = Math.max(maxTickStep, step);
                observeSourceSweep(previousTickFeet, current);
            }
            previousTickFeet = current;
        }
        motionTicks++;
        observePrediction(player);
        if (!active()) return;
        if (PortalTraversalDiagnostics.count("client.rejected") > rejectedBaseline
                || PortalTraversalDiagnostics.count("client.deferred") > deferredBaseline) {
            fail("production v3 result was not ACCEPTED; diagnostics=" + PortalTraversalDiagnostics.snapshot());
            return;
        }
        if (PortalTraversalDiagnostics.count("client.vanillaPosition") > correctionBaseline) {
            fail("vanilla ClientboundPlayerPosition correction occurred after the initial setup ACK");
            return;
        }
        if (phase == Phase.WAIT_RESULT && PortalTraversalDiagnostics.count("client.accepted") > acceptedBaseline
                && PortalTraversalDiagnostics.latest("client.accepted") == sequence) {
            phase = Phase.VERIFYING;
            verificationTicks = 0;
            acceptedFeet = feet(player);
            marker("status=RUNNING", "phase=VERIFYING", "result=S2C_ACCEPTED", "sequence=" + sequence,
                    "acceptedFeet=" + acceptedFeet, "camera=" + PortalRenderHook.lastCamera);
            capture("post-accepted");
        }
        if (phase == Phase.VERIFYING && ++verificationTicks > VERIFY_TICKS) {
            double moved = feet(player).distance(acceptedFeet);
            if (moved < 0.15) {
                fail("real LocalPlayer did not keep moving after S2C ACCEPTED; distance=" + moved);
                return;
            }
            if (setup.ticksPerRender() > 1 && maxTicksPerFrame < setup.ticksPerRender()) {
                fail("render delay never produced the requested actual ticks/frame; target="
                        + setup.ticksPerRender() + " observedMax=" + maxTicksPerFrame);
                return;
            }
            marker("status=PHASE_PASSED", "result=S2C_ACCEPTED", "sequence=" + sequence,
                    "postAcceptTicks=" + verificationTicks, "postAcceptMovement=" + moved,
                    "actualMaxTickStep=" + maxTickStep, "actualMaxTicksPerFrame=" + maxTicksPerFrame,
                    "actualMeanTicksPerFrame=" + (frames == 0 ? 0.0 : (double) motionTicks / frames),
                    "intersectionLocal=" + intersectionLocal, "crossingEndpointLocal=" + crossingEndpointLocal,
                    "camera=" + PortalRenderHook.lastCamera, "poseExact=" + PortalRenderHook.lastPoseExact,
                    "oblique=" + PortalRenderHook.lastObliqueApplied);
            // The next independent course is constructed at the live acknowledged position.
            // After checking continued motion, stop residual creative-flight drift during setup:
            // 12 settling ticks otherwise move the eye several blocks past the diagonal aim line.
            // Keep both legs of the live round trip continuous. Never relocate the player.
            if (setup.stage() != PortalTraversalSetupPayload.ROUND_TRIP) {
                player.setDeltaMovement(0.0, 0.0, 0.0);
            }
            PacketDistributor.sendToServer(new PortalTraversalAdvancePayload(setup.stage(), setup.leg(), sequence));
            stopInput();
            if (setup.stage() == PortalTraversalSetupPayload.ROUND_TRIP && setup.leg() == 1) {
                phase = Phase.COMPLETE;
                marker("status=INCOMPLETE", "staticStages=7", "staticTraversals=8",
                        "reason=real Sable 1.2.2 ship stage remains NOT_RUN", "lastAcceptedSequence=" + sequence);
            } else {
                phase = Phase.IDLE;
            }
        }
        if (stageTicks > TIMEOUT_TICKS) fail("stage did not complete before 1200 real client ticks");
    }

    private static void observePrediction(LocalPlayer player) {
        if (phase != Phase.MOVING || PortalTraversalDiagnostics.count("client.predicted") == predictedBaseline) return;
        if (PortalTraversalDiagnostics.count("client.predicted") - predictedBaseline != 1L) {
            fail("a stage emitted multiple production predictions");
            return;
        }
        sequence = PortalTraversalDiagnostics.latest("client.predicted");
        if (setup.stage() == PortalTraversalSetupPayload.DIAGONAL_HIGH_SPEED) {
            if (maxTickStep < 3.0 || intersectionLocal == null || crossingEndpointLocal == null) {
                fail("high-speed phase did not observe a >=3 block/tick real step with a swept crossing; max=" + maxTickStep);
                return;
            }
            double margin = player.getBbWidth() * 0.5 + 0.02;
            if (crossingEndpointLocal.x >= margin && crossingEndpointLocal.x <= source.width() - margin) {
                fail("diagonal phase did not exercise an endpoint outside the strict aperture: local=" + crossingEndpointLocal);
                return;
            }
        }
        phase = Phase.WAIT_RESULT;
        // Never set yaw after this transition: production already mapped yaw and velocity to the exit frame.
        player.getAbilities().setFlyingSpeed(0.05f);
        marker("status=RUNNING", "phase=WAIT_RESULT", "sequence=" + sequence,
                "productionPrediction=OBSERVED", "actualMaxTickStep=" + maxTickStep,
                "intersectionLocal=" + intersectionLocal, "endpointLocal=" + crossingEndpointLocal);
    }

    /** Independent static-plane sweep oracle. This does not call the production crossing detector. */
    private static void observeSourceSweep(Vector3d previous, Vector3d current) {
        if (intersectionLocal != null) return;
        Vector3d p = source.toLocal(previous), q = source.toLocal(current);
        if (p.z * q.z >= 0.0 || Math.abs(p.z - q.z) < 1.0e-9) return;
        double t = p.z / (p.z - q.z);
        Vector3d hit = new Vector3d(p).lerp(q, t);
        double margin = Minecraft.getInstance().player.getBbWidth() * 0.5 + 0.02;
        if (hit.x < margin || hit.x > source.width() - margin || hit.y < 0.0 || hit.y > source.height()) return;
        intersectionLocal = hit;
        crossingEndpointLocal = q;
    }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void onRenderFrame(RenderFrameEvent.Pre event) {
        if (!active() || phase == Phase.SETTLING) return;
        int ticksSinceLastFrame = totalTicks - previousRenderTick;
        previousRenderTick = totalTicks;
        maxTicksPerFrame = Math.max(maxTicksPerFrame, ticksSinceLastFrame);
        frames++;
        if (setup.stage() >= PortalTraversalSetupPayload.LOW_FPS_ONE_TICK
                && setup.stage() <= PortalTraversalSetupPayload.LOW_FPS_TEN_TICKS) {
            // Delay the real render loop; vanilla must accumulate actual LocalPlayer ticks. The gate checks
            // observed ticks/frame above, so setting a tag or sleeping by itself can never pass the stage.
            LockSupport.parkNanos((long) setup.ticksPerRender() * 50_000_000L);
        }
    }

    @SubscribeEvent
    public static void onLogout(ClientPlayerNetworkEvent.LoggingOut event) {
        if (enabled() && active()) fail("network disconnected before the traversal run finished");
        stopInput();
    }

    private static boolean active() {
        return enabled() && setup != null && phase != Phase.IDLE && phase != Phase.FAILED && phase != Phase.COMPLETE;
    }
    private static Vector3d feet(LocalPlayer player) { return new Vector3d(player.getX(), player.getY(), player.getZ()); }
    private static void stopInput() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.options != null) mc.options.keyUp.setDown(false);
    }
    private static void capture(String label) {
        try {
            Path directory = EVIDENCE.resolve("stage-" + setup.stage() + "-leg-" + setup.leg()).resolve(label);
            Files.createDirectories(directory);
            Screenshot.grab(directory.toFile(), Minecraft.getInstance().getMainRenderTarget(),
                    result -> AeroPortals.LOGGER.info("[portal-traversal-harness] {}: {}", label, result.getString()));
        } catch (Throwable failure) {
            fail("required traversal screenshot failed: " + label + " " + failure);
        }
    }
    private static void fail(String reason) {
        phase = Phase.FAILED;
        stopInput();
        marker("status=FAILED", "reason=" + reason, "diagnostics=" + PortalTraversalDiagnostics.snapshot(),
                "camera=" + PortalRenderHook.lastCamera);
        AeroPortals.LOGGER.error("[portal-traversal-harness] {}", reason);
    }
    private static void marker(String... fields) {
        try {
            String base = "stage=" + (setup == null ? -1 : setup.stage()) + System.lineSeparator()
                    + "leg=" + (setup == null ? -1 : setup.leg()) + System.lineSeparator()
                    + "sableStage=NOT_RUN" + System.lineSeparator();
            String content = base + String.join(System.lineSeparator(), fields) + System.lineSeparator();
            Files.writeString(MARKER, content);
            if (setup != null) {
                Files.createDirectories(EVIDENCE);
                Files.writeString(EVIDENCE.resolve("stage-" + setup.stage() + "-leg-" + setup.leg() + ".txt"), content);
            }
            AeroPortals.LOGGER.info("[portal-traversal-harness] stage={} leg={} {}", setup == null ? -1 : setup.stage(),
                    setup == null ? -1 : setup.leg(), String.join(" ", fields));
        } catch (IOException failure) {
            AeroPortals.LOGGER.error("[portal-traversal-harness] could not write evidence", failure);
        }
    }
}

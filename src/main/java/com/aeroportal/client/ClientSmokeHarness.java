package com.aeroportal.client;

import com.aeroportal.AeroPortals;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.Pose;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.io.File;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.AccessibilityOnboardingScreen;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.ScreenEvent;
import org.joml.Quaterniond;
import org.joml.Vector3d;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 无头客户端冒烟：环境变量 {@code AEROPORTAL_SMOKE=1} 打开。
 *
 * <p>职责：清掉阻塞式界面、注入一对测试门、断言相机数学与渲染挂载点真的被执行到，
 * 然后写标记并主动退出——CI 不能靠超时结束进程。
 */
@EventBusSubscriber(modid = AeroPortals.MODID, value = Dist.CLIENT)
public final class ClientSmokeHarness {

    private static final Logger LOGGER = LoggerFactory.getLogger("aeroportal-smoke");
    private static final Path MARKER = Path.of("aeroportal-smoke-success.txt");
    private static final Path FAILURE = Path.of("aeroportal-smoke-failure.txt");
    private static final int SETUP_AT_TICK = 20;
    private static final int ASSERT_AT_TICK = 60;
    private static final int GIVE_UP_AT_TICK = 2400;

    private static int ticks;
    private static int idleTicks;
    private static boolean finished;
    private static PortalLink link;

    private ClientSmokeHarness() {
    }

    private static boolean enabled() {
        return "1".equals(System.getenv("AEROPORTAL_SMOKE"));
    }

    /** 阻塞式界面一律处理掉，否则 quickPlay 永远停在加载画面。 */
    @SubscribeEvent
    public static void onScreenInit(ScreenEvent.Init.Post event) {
        if (!enabled()) {
            return;
        }
        if (event.getScreen() instanceof AccessibilityOnboardingScreen onboarding) {
            LOGGER.info("closing accessibility onboarding screen");
            onboarding.onClose();
            return;
        }
        if (!(event.getScreen() instanceof ConfirmScreen)) {
            return;
        }
        LOGGER.info("auto-confirming screen: {}", event.getScreen().getTitle().getString());
        for (GuiEventListener listener : event.getListenersList()) {
            if (listener instanceof Button button) {
                button.onPress();
                return;
            }
        }
    }

    @SubscribeEvent
    public static void onClientTick(ClientTickEvent.Post event) {
        if (!enabled() || finished) {
            return;
        }
        Minecraft minecraft = Minecraft.getInstance();

        if (minecraft.level == null || minecraft.player == null) {
            idleTicks++;
            if (idleTicks % 200 == 0) {
                LOGGER.info("waiting for world, screen={}",
                        minecraft.screen == null ? "<none>" : minecraft.screen.getClass().getSimpleName());
            }
            if (idleTicks >= GIVE_UP_AT_TICK) {
                finish(minecraft, new IllegalStateException("never entered a world, screen="
                        + (minecraft.screen == null ? "<none>" : minecraft.screen.getClass().getName())));
            }
            return;
        }

        ticks++;
        if (ticks == SETUP_AT_TICK) {
            setupPortal(minecraft);
        }
        if (ticks < ASSERT_AT_TICK) {
            return;
        }
        try {
            runAssertions(minecraft);
            Files.writeString(MARKER, "ok level=" + minecraft.level.dimension().location()
                    + " ticks=" + ticks
                    + " renderedFrames=" + PortalRenderHook.framesWithPortals
                    + " reentrantRenders=" + PortalRenderHook.reentrantRenders
                    + " lastFailure=" + PortalRenderHook.lastFailure);
            finish(minecraft, null);
        } catch (Throwable t) {
            finish(minecraft, t);
        }
    }

    private static void setupPortal(Minecraft minecraft) {
        BlockPos base = minecraft.player.blockPosition();
        Vector3d origin = new Vector3d(base.getX() + 2, base.getY() + 1, base.getZ());
        // JOML 的 add 是原地修改，必须复制后再偏移
        Vector3d bOrigin = new Vector3d(origin).add(8, 0, 0);

        PortalEndpoint a = PortalEndpoint.world(origin, new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        PortalEndpoint b = PortalEndpoint.world(bOrigin, new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);

        link = new PortalLink(UUID.randomUUID(), a, b, minecraft.level.dimension(), minecraft.level.dimension());
        ClientPortalCache.add(link);
        LOGGER.info("registered test portal at {}", origin);
    }

    private static void finish(Minecraft minecraft, Throwable failure) {
        finished = true;
        if (failure == null) {
            LOGGER.info("smoke passed");
        } else {
            try {
                Files.writeString(FAILURE, String.valueOf(failure));
            } catch (Exception ignored) {
                // 标记写不出去时，异常本身仍会进日志
            }
            LOGGER.error("smoke failed", failure);
        }
        minecraft.stop();
    }

    private static void runAssertions(Minecraft minecraft) {
        if (link == null) {
            throw new IllegalStateException("portal was not registered");
        }
        PortalGeometry ga = link.a().resolve(space -> java.util.Optional.of(Pose.IDENTITY));
        PortalGeometry gb = link.b().resolve(space -> java.util.Optional.of(Pose.IDENTITY));

        Pose cam = new Pose(new Vector3d(ga.origin().x + 1, ga.origin().y + 1, ga.origin().z + 2), new Quaterniond());
        Pose virtual = PortalCameraMath.virtualCamera(ga, gb, cam);
        if (virtual == null) {
            throw new IllegalStateException("virtual camera was rejected");
        }
        if (Math.abs(virtual.position().x - (ga.origin().x + 8 + 1)) > 1e-6) {
            throw new IllegalStateException("virtual camera x mismatch: " + virtual.position());
        }

        PortalScreenBounds.compute(new org.joml.Matrix4f(), ga, 1280, 720);

        // 渲染挂载点必须真的在客户端里被调用过
        if (PortalRenderHook.framesWithPortals <= 0) {
            throw new IllegalStateException("render hook never drew a portal frame");
        }
        // 探针 A：二次世界渲染必须成功过，且没有抛异常
        if (PortalRenderHook.lastFailure != null) {
            throw new IllegalStateException("reentrant render failed: " + PortalRenderHook.lastFailure);
        }
        if (PortalRenderHook.reentrantRenders <= 0) {
            throw new IllegalStateException("reentrant renderLevel never succeeded");
        }
        LOGGER.info("camera ok at {}, frames={}, reentrant={}",
                virtual.position(), PortalRenderHook.framesWithPortals, PortalRenderHook.reentrantRenders);

        try {
            Screenshot.grab(new File("."), minecraft.getMainRenderTarget(), message -> { });
            LOGGER.info("screenshot written");
        } catch (Throwable t) {
            LOGGER.warn("screenshot failed", t);
        }
    }
}
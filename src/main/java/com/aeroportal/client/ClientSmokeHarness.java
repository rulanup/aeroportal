package com.aeroportal.client;

import com.aeroportal.AeroPortals;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.Pose;
import java.nio.file.Files;
import java.nio.file.Path;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.AccessibilityOnboardingScreen;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.core.BlockPos;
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
 * <p>两个职责：
 * <ul>
 *   <li>自动点掉阻塞式 ConfirmScreen（GameTest 世界带实验性标志，quickPlay 会被警告弹窗卡住）；</li>
 *   <li>进入世界后跑固定步数的断言，写标记并主动退出——CI 不能靠超时结束进程。</li>
 * </ul>
 */
@EventBusSubscriber(modid = AeroPortals.MODID, value = Dist.CLIENT)
public final class ClientSmokeHarness {

    private static final Logger LOGGER = LoggerFactory.getLogger("aeroportal-smoke");
    private static final Path MARKER = Path.of("aeroportal-smoke-success.txt");
    private static final Path FAILURE = Path.of("aeroportal-smoke-failure.txt");
    private static final int ASSERT_AT_TICK = 60;
    private static final int GIVE_UP_AT_TICK = 2400;

    private static int ticks;
    private static int idleTicks;
    private static boolean finished;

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
            // 首次启动的无障碍引导页会拦住 --quickPlaySingleplayer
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
        if (ticks < ASSERT_AT_TICK) {
            return;
        }
        try {
            runAssertions(minecraft);
            Files.writeString(MARKER, "ok level=" + minecraft.level.dimension().location() + " ticks=" + ticks);
            finish(minecraft, null);
        } catch (Throwable t) {
            finish(minecraft, t);
        }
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
        BlockPos base = minecraft.player.blockPosition();
        Vector3d origin = new Vector3d(base.getX(), base.getY(), base.getZ());

        PortalEndpoint a = PortalEndpoint.world(origin, new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        // JOML 的 add 是原地修改，必须复制后再偏移，否则 origin 自己也变了
        Vector3d bOrigin = new Vector3d(origin).add(8, 0, 0);
        PortalEndpoint b = PortalEndpoint.world(bOrigin, new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);

        PortalGeometry ga = a.resolve(space -> java.util.Optional.empty());
        PortalGeometry gb = b.resolve(space -> java.util.Optional.empty());

        Pose cam = new Pose(new Vector3d(origin.x + 1, origin.y + 1, origin.z + 2), new Quaterniond());
        Pose virtual = PortalCameraMath.virtualCamera(ga, gb, cam);
        if (virtual == null) {
            throw new IllegalStateException("virtual camera was rejected");
        }
        if (Math.abs(virtual.position().x - (origin.x + 8 + 1)) > 1e-6) {
            throw new IllegalStateException("virtual camera x mismatch: " + virtual.position());
        }

        PortalScreenBounds.compute(new org.joml.Matrix4f(), ga, 1280, 720);
        LOGGER.info("camera ok at {}", virtual.position());
    }
}
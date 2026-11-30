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
import net.minecraft.world.level.block.Blocks;
import com.mojang.blaze3d.platform.NativeImage;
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
                    + " lastFailure=" + PortalRenderHook.lastFailure
                    + " bounds=" + PortalRenderHook.lastBounds
                    + " links=" + PortalRenderHook.lastLinkCount
                    + " cameraMoved=" + PortalRenderHook.cameraMovedRenders
                    + " vcam=" + PortalRenderHook.lastCamera);
            finish(minecraft, null);
        } catch (Throwable t) {
            finish(minecraft, t);
        }
    }

    private static void setupPortal(Minecraft minecraft) {
        // 门必须摆在玩家视线正前方，否则四角全在相机后方、包围盒为空，二次渲染根本不会触发
        var look = minecraft.player.getLookAngle();
        var flat = new net.minecraft.world.phys.Vec3(look.x, 0.0, look.z);
        if (flat.lengthSqr() < 1e-6) {
            flat = new net.minecraft.world.phys.Vec3(0.0, 0.0, 1.0);
        }
        flat = flat.normalize();
        var eye = minecraft.player.getEyePosition();
        var center = eye.add(flat.scale(4.0));

        Vector3d axisH = new Vector3d(0, 1, 0);
        Vector3d normal = new Vector3d(-flat.x, 0, -flat.z).normalize();
        Vector3d axisW = new Vector3d(axisH).cross(normal).normalize();
        Vector3d origin = new Vector3d(center.x, center.y, center.z)
                .fma(-1.0, axisW)
                .fma(-1.5, axisH);

        // B 必须沿门的法向摆放，才能与 A 构成镜像关系（沿世界 Z 偏移在门不朝 Z 时没有意义）
        Vector3d bOrigin = new Vector3d(origin).fma(-8.0, normal);
        // 虚拟相机目标：与 PortalCameraMath 一致，塔必须摆在这个方向上才可能出现在门框里
        // 用 look 方向构造旋转：q * (0,0,-1) == look，与 PortalCameraMath 的约定一致
        var lookVec = minecraft.player.getLookAngle();
        org.joml.Quaterniond camRot = new org.joml.Quaterniond().rotationTo(
                new Vector3d(0, 0, -1), new Vector3d(lookVec.x, lookVec.y, lookVec.z).normalize());
        Pose realCam = new Pose(
                new Vector3d(minecraft.player.getEyePosition().x, minecraft.player.getEyePosition().y,
                        minecraft.player.getEyePosition().z),
                camRot);
        PortalEndpoint probeA = PortalEndpoint.world(origin, axisW, axisH, 2, 3);
        PortalEndpoint probeB = PortalEndpoint.world(bOrigin, axisW, axisH, 2, 3);
        PortalGeometry probeGa = probeA.resolve(s -> java.util.Optional.of(Pose.IDENTITY));
        PortalGeometry probeGb = probeB.resolve(s -> java.util.Optional.of(Pose.IDENTITY));
        Pose virtualCam = PortalCameraMath.virtualCamera(probeGa, probeGb, realCam);
        Vector3d pillarCenter;
        if (virtualCam == null) {
            pillarCenter = new Vector3d(origin);
        } else {
            Vector3d fwd = virtualCam.rotate(new Vector3d(0, 0, -1));
            pillarCenter = new Vector3d(virtualCam.position()).fma(15.0, fwd);
        }

        PortalEndpoint a = PortalEndpoint.world(origin, axisW, axisH, 2, 3);
        PortalEndpoint b = PortalEndpoint.world(bOrigin, axisW, axisH, 2, 3);

        link = new PortalLink(UUID.randomUUID(), a, b, minecraft.level.dimension(), minecraft.level.dimension());
        ClientPortalCache.add(link);

        // 洋红光塔：原版 UI/地形里没有这个颜色，像素断言不会误报
        int placed = 0;
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                for (int dy = 0; dy < 6; dy++) {
                    var pos = net.minecraft.core.BlockPos.containing(
                            pillarCenter.x + dx, pillarCenter.y + dy, pillarCenter.z + dz);
                    if (minecraft.level.setBlockAndUpdate(pos, Blocks.MAGENTA_CONCRETE.defaultBlockState())) {
                        placed++;
                    }
                }
            }
        }
        LOGGER.info("registered test portal at {} center={} pillarBlocks={} pillarAt={} eye={}",
                origin, center, placed,
                String.format("(%.1f,%.1f,%.1f)", pillarCenter.x, pillarCenter.y, pillarCenter.z),
                String.format("(%.1f,%.1f,%.1f)", eye.x, eye.y, eye.z));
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

        // 相机必须放在门的"进入侧"：沿门的法向偏移，而不是假定门朝 +Z
        Vector3d camPos = new Vector3d(ga.origin())
                .fma(1.0, ga.axisW())
                .fma(1.0, ga.axisH())
                .fma(2.0, ga.normal());
        Pose cam = new Pose(camPos, new Quaterniond());
        Pose virtual = PortalCameraMath.virtualCamera(ga, gb, cam);
        if (virtual == null) {
            throw new IllegalStateException("virtual camera was rejected");
        }
        // 虚拟相机应在门 B 的局部坐标里镜像：u -> width-u, d -> -d
        Vector3d expectedLocal = new Vector3d(gb.width() - 1.0, 1.0, -2.0);
        Vector3d actualLocal = gb.toLocal(virtual.position());
        if (actualLocal.distance(expectedLocal) > 1e-6) {
            throw new IllegalStateException("virtual camera local mismatch: expected "
                    + expectedLocal + " got " + actualLocal);
        }

        PortalScreenBounds.compute(new org.joml.Matrix4f(), camPos, new org.joml.Quaternionf(), ga, 1280, 720);

        // scissor 必须真的落在门框上（fallback 说明包围盒算错了）
        String bounds = PortalRenderHook.lastBounds;
        if (bounds == null || bounds.startsWith("fallback")) {
            throw new IllegalStateException("portal bounds not computed: " + bounds);
        }

        // 渲染挂载点必须真的在客户端里被调用过
        if (PortalRenderHook.framesWithPortals <= 0) {
            throw new IllegalStateException("render hook never drew a portal frame");
        }
        // 探针 A：二次世界渲染必须成功过，且没有抛异常
        if (PortalRenderHook.lastFailure != null) {
            throw new IllegalStateException("reentrant render failed: " + PortalRenderHook.lastFailure);
        }
        if (PortalRenderHook.reentrantRenders <= 0) {
            throw new IllegalStateException("reentrant renderLevel never succeeded, bounds="
                    + PortalRenderHook.lastBounds);
        }
        LOGGER.info("camera ok at {}, frames={}, reentrant={}",
                virtual.position(), PortalRenderHook.framesWithPortals, PortalRenderHook.reentrantRenders);

        try {
            Screenshot.grab(new File("."), minecraft.getMainRenderTarget(), message -> { });
            LOGGER.info("screenshot written");
        } catch (Throwable t) {
            LOGGER.warn("screenshot failed", t);
        }

        // 像素断言：红色塔只应出现在门框内
        PortalScreenBounds.Bounds rect = PortalRenderHook.lastBoundsRect;
        if (rect == null) {
            throw new IllegalStateException("no scissor rect recorded");
        }
        int inside = 0;
        int outside = 0;
        try (NativeImage image = Screenshot.takeScreenshot(minecraft.getMainRenderTarget())) {
            int w = image.getWidth();
            int h = image.getHeight();
            for (int y = 0; y < h; y += 2) {
                for (int x = 0; x < w; x += 2) {
                    int argb = image.getPixelRGBA(x, y);
                    int r = (argb) & 0xFF;
                    int g = (argb >> 8) & 0xFF;
                    int b2 = (argb >> 16) & 0xFF;
                    // 洋红混凝土在阴影里是暗紫，阈值必须容许暗色
                    if (r > 70 && b2 > 60 && g < 60 && (r - g) > 30 && (b2 - g) > 20) {
                        boolean inRectFlipped = x >= rect.x() && x < rect.x() + rect.width()
                                && (h - 1 - y) >= rect.y() && (h - 1 - y) < rect.y() + rect.height();
                        boolean inRectDirect = x >= rect.x() && x < rect.x() + rect.width()
                                && y >= rect.y() && y < rect.y() + rect.height();
                        if (inRectFlipped || inRectDirect) {
                            inside++;
                        } else {
                            outside++;
                        }
                    }
                }
            }
        }
        LOGGER.info("pixels: inside={} outside={}", inside, outside);
        if (inside < 20) {
            throw new IllegalStateException("no red pillar visible inside portal rect: inside=" + inside
                    + " outside=" + outside + " rect=" + rect);
        }
        if (outside > 0) {
            throw new IllegalStateException("red pillar leaked outside portal rect: outside=" + outside);
        }
    }
}
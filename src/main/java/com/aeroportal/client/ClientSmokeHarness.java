package com.aeroportal.client;

import com.aeroportal.AeroPortals;
import com.aeroportal.portal.FrameSpace;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalFrameProvider;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.PortalLinkManager;
import com.aeroportal.portal.Pose;
import com.mojang.blaze3d.platform.NativeImage;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.IntBinaryOperator;
import org.joml.Quaterniond;
import org.joml.Vector3d;
import net.minecraft.client.GraphicsStatus;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.AccessibilityOnboardingScreen;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.world.level.block.Blocks;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.neoforged.neoforge.client.event.ScreenEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 无头客户端冒烟。
 *
 * <p>门由服务端创建并通过 {@code PortalLinkSyncPayload} 下发——客户端只负责：
 * 关掉阻塞界面、摆一座判据用的洋红塔、断言"同步到达 / 包围盒正确 / 透视真的画了"。
 *
 * <p>端点几何一律走 {@code AeroPortals.links().frameProvider()}，与渲染侧同一份姿态来源；
 * 可选的船载场景（{@code -Daeroportal.shipSmoke=true}）在解析链路上单独验证"姿态由 provider 提供"，
 * 与上面的像素断言互不依赖。
 */
@EventBusSubscriber(modid = AeroPortals.MODID, value = Dist.CLIENT)
public final class ClientSmokeHarness {

    private static final Logger LOGGER = LoggerFactory.getLogger("aeroportal-smoke");
    private static final Path MARKER = Path.of("aeroportal-smoke-success.txt");
    private static final Path FAILURE = Path.of("aeroportal-smoke-failure.txt");
    private static final String CROSS_DIMENSION_SCREENSHOT = "aeroportal-cross-dimension.png";
    private static final int PILLAR_AT_TICK = 20;
    private static final int ASSERT_AT_TICK = 300;
    private static final int GIVE_UP_AT_TICK = 1800;

    /** 斜视角留证前等待画面稳定的 tick 数（区块编译 + 遮挡图更新）。 */
    private static final int POSE_CAPTURE_SETTLE_TICKS = 40;

    /** 船载冒烟的开关：-Daeroportal.shipSmoke=true。默认关闭，它断言的是解析链路而不是世界内容。 */
    private static final String SHIP_SMOKE_PROPERTY = "aeroportal.shipSmoke";

    /**
     * 船载冒烟用的假子层级 UUID。
     *
     * <p>固定值而不是随机：同一份 marker 跑两次要能对比。它不进存档，也不会去 Sable 的索引里查——
     * 姿态完全由测试自己造的可控 provider 提供，所以没装 Sable 也能跑。
     */
    private static final UUID SHIP_SUBLEVEL_ID = new UUID(0x5A1B0C00L, 0x000000000001L);

    private static int ticks;
    private static int idleTicks;
    private static boolean finished;
    private static boolean subscribed;
    private static boolean fabulousConfigured;
    private static boolean crossCaptureHideGui;
    private static int crossCaptureTick = -1;
    private static String pendingMarker;
    private static PortalScreenBounds.Bounds sameDimensionBounds;
    private static PortalScreenBounds.Bounds crossDimensionBounds;

    /**
     * 断言全过之后的"斜视角留证"阶段。
     *
     * <p><b>为什么要在冒烟里多拍一张</b>：现有像素断言只覆盖**轴对齐、正对门心**的门
     * （洋红塔在门洞里可见）。而实机反馈的缺陷全部出现在**低头 + 偏离门心**的工况：
     * 门内被右上角一大块黑曜石切掉、只剩左下角一道亮缝。那种工况在自动测试里从未留下过画面，
     * 所以只能靠人工复现。这里把玩家搬到"侧上方 + 俯视门心"，等画面稳定后拍一张，
     * 让每次 CI 都留下一张可以直接看的斜视角证据。
     *
     * <p><b>为什么放在断言之后</b>：搬动玩家会破坏洋红塔的像素判据，所以它必须是最后一步，
     * 且不参与任何断言——它的产物是截图与 marker 里的相机姿态，不是通过/失败。
     */
    private static int poseCaptureTick = -1;
    private static boolean poseCaptureStarted;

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
            if (idleTicks % 60 == 0) {
                LOGGER.info("waiting for world ({}), screen={}", idleTicks,
                        minecraft.screen == null ? "<none>" : minecraft.screen.getClass().getSimpleName());
            }
            if (idleTicks >= GIVE_UP_AT_TICK) {
                finish(minecraft, new IllegalStateException("never entered a world, screen="
                        + (minecraft.screen == null ? "<none>" : minecraft.screen.getClass().getName())));
            }
            return;
        }

        if (poseCaptureTick >= 0) {
            advancePoseCapture(minecraft);
            return;
        }
        if (crossCaptureTick >= 0) {
            advanceCrossDimensionCapture(minecraft);
            return;
        }

        ticks++;
        // 门同步的到达时间不确定，订阅要等它到了再发；固定 tick 会在缓存还空的时候白试一次
        if (!subscribed && ticks >= PILLAR_AT_TICK) {
            subscribed = subscribeToAllPortals(minecraft);
        }
        if (ticks == PILLAR_AT_TICK) {
            // 探针：能否在没有 ClientPacketListener 的情况下造出远端 ClientLevel
            RemoteLevelCache.getOrCreate(minecraft, minecraft.level.dimension().location().toString());
            LOGGER.info("remote level probe: {}", RemoteLevelCache.lastResult);
        }
        if (ticks < ASSERT_AT_TICK) {
            return;
        }
        try {
            // 船载场景不依赖世界里的任何东西（姿态是测试自己喂的），所以放在最前面跑：
            // 后面的主断言一旦抛异常，日志里也已经留下它的结论了。
            String ship = runShipScenarioIfEnabled();
            verifyPillar(minecraft);
            String sameDimensionPixels = runAssertions(minecraft);
            List<PortalLink> links = ClientPortalCache.links();
            pendingMarker = "ok links=" + links.size()
                    + " synced=" + ClientPortalCache.syncedCount()
                    + " bounds=" + PortalRenderHook.lastBounds
                    + " frames=" + PortalRenderHook.framesWithPortals
                    + " reentrant=" + PortalRenderHook.reentrantRenders
                    + " remoteChunks=" + RemoteChunkStorage.size()
                    + " remoteLevel=" + RemoteLevelCache.lastResult
                    + " terrain=" + RemoteTerrainCache.size()
                    + " terrainBox=" + PortalRenderHook.lastTerrainBox
                    // provider=real 表示 harness 拿到的是链接管理器的真 provider；
                    // 出现 identity-fallback 说明 links() 还是 null，三处解析会退化成恒等姿态
                    + " provider=" + (AeroPortals.links() != null ? "real" : "identity-fallback")
                    + " poseExact=" + PortalRenderHook.lastPoseExact
                    + " oblique=" + PortalRenderHook.lastObliqueApplied
                    + " camera=" + PortalRenderHook.lastCamera
                    + " ship=" + ship
                    + " " + sameDimensionPixels;
            if (crossDimensionDemoEnabled()) {
                crossCaptureTick = 0;
                return;
            }
            Files.writeString(MARKER, pendingMarker + crossDimensionStats(minecraft));
            // 断言已全过：转入斜视角留证阶段（不参与断言，产物是截图）
            poseCaptureTick = 0;
        } catch (Throwable t) {
            finish(minecraft, t);
        }
    }

    private static boolean crossDimensionDemoEnabled() {
        return "true".equals(System.getProperty("aeroportal.crossDimDemo"));
    }

    /** Compute each aperture from the main camera, independently of the last portal drawn. */
    @SubscribeEvent
    public static void onRenderLevel(RenderLevelStageEvent event) {
        if (!enabled() || !crossDimensionDemoEnabled() || finished || PortalRenderContext.isRendering()
                || event.getStage() != RenderLevelStageEvent.Stage.AFTER_LEVEL) {
            return;
        }
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft.level == null || minecraft.player == null) {
            return;
        }
        var camera = event.getCamera();
        var pos = camera.getPosition();
        Vector3d eye = new Vector3d(pos.x, pos.y, pos.z);
        int width = minecraft.getMainRenderTarget().width;
        int height = minecraft.getMainRenderTarget().height;
        PortalLink same = sameDimensionLink(minecraft);
        PortalLink cross = crossDimensionLink(minecraft);
        sameDimensionBounds = same == null ? null : PortalScreenBounds.compute(event.getProjectionMatrix(),
                eye, camera.rotation(), resolveEndpoint(same.a()), width, height).orElse(null);
        crossDimensionBounds = cross == null ? null : PortalScreenBounds.compute(event.getProjectionMatrix(),
                eye, camera.rotation(), resolveEndpoint(cross.a()), width, height).orElse(null);
    }

    /** Keep the magenta camera/assertions first, then inspect the separate Nether aperture. */
    private static void advanceCrossDimensionCapture(Minecraft minecraft) {
        try {
            PortalLink link = crossDimensionLink(minecraft);
            if (link == null) {
                throw new IllegalStateException("cross-dimension smoke portal was not synced");
            }
            if (crossCaptureTick++ == 0) {
                if (!fabulousConfigured) {
                    fabulousConfigured = true;
                    minecraft.options.graphicsMode().set(GraphicsStatus.FABULOUS);
                    minecraft.levelRenderer.allChanged();
                    LOGGER.info("cross-dimension smoke: graphics=fabulous");
                }
                positionPlayerAtPortal(minecraft, link);
                crossCaptureHideGui = minecraft.options.hideGui;
                // A cyan sleeve or HUD item is not target terrain and must not pollute the leak check.
                minecraft.options.hideGui = true;
                crossDimensionBounds = null;
                return;
            }
            if (crossCaptureTick < POSE_CAPTURE_SETTLE_TICKS) {
                return;
            }
            verifyCrossDimensionRendering(minecraft);
            if (minecraft.options.graphicsMode().get() != GraphicsStatus.FABULOUS
                    || !Minecraft.useShaderTransparency()
                    || minecraft.levelRenderer.getTranslucentTarget() == null) {
                throw new IllegalStateException("cross-dimension smoke requires active Fabulous render targets");
            }
            String evidence;
            Path screenshot = Path.of("screenshots", CROSS_DIMENSION_SCREENSHOT);
            Files.createDirectories(screenshot.getParent());
            try (NativeImage image = Screenshot.takeScreenshot(minecraft.getMainRenderTarget())) {
                // Save the exact final framebuffer being evaluated, including on assertion failure.
                image.writeToFile(screenshot);
                evidence = assertCrossDimensionPixels(image.getWidth(), image.getHeight(),
                        crossDimensionBounds, image::getPixelRGBA);
            }
            evidence += " crossDimGraphics=fabulous crossDimScreenshot=screenshots/" + CROSS_DIMENSION_SCREENSHOT
                    + " crossDimSource=" + resolveEndpoint(link.a()).origin()
                    + crossDimensionStats(minecraft);
            LOGGER.info("cross-dimension visible target: {}", evidence);
            Files.writeString(MARKER, pendingMarker + " " + evidence);
            minecraft.options.hideGui = crossCaptureHideGui;
            crossCaptureTick = -1;
            poseCaptureTick = 0;
        } catch (Throwable failure) {
            finish(minecraft, failure);
        }
    }

    /** NativeImage screenshot pixels are ABGR with top-left origin; GL bounds start bottom-left. */
    private static String assertCrossDimensionPixels(int width, int height, PortalScreenBounds.Bounds rect,
                                                     IntBinaryOperator rgbaAt) {
        if (rect == null || rect.width() <= 0 || rect.height() <= 0) {
            throw new IllegalStateException("no projected cross-dimension aperture");
        }
        int inside = 0;
        int outside = 0;
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int pixel = rgbaAt.applyAsInt(x, y);
                int r = pixel & 0xFF;
                int g = (pixel >> 8) & 0xFF;
                int b = (pixel >> 16) & 0xFF;
                // Cyan concrete remains distinguishable from magenta, sky, foliage and white lamps
                // under target block light and Nether fog, without requiring an exact texture RGB.
                if (g > 45 && b > 45 && Math.min(g, b) > r * 1.7
                        && Math.abs(g - b) < Math.max(g, b) * 0.35) {
                    int glY = height - 1 - y;
                    if (x >= rect.x() && x < rect.x() + rect.width()
                            && glY >= rect.y() && glY < rect.y() + rect.height()) {
                        inside++;
                    } else {
                        outside++;
                    }
                }
            }
        }
        if (inside < 20 || outside != 0) {
            throw new IllegalStateException("cross-dimension cyan pixels: inside=" + inside
                    + " outside=" + outside + " rect=" + rect);
        }
        return "crossDimPixels=pass crossDimPixelsInside=" + inside
                + " crossDimPixelsOutside=" + outside + " crossDimRect=" + rect;
    }

    /**
     * 斜视角留证：第 0 tick 把玩家搬到门的侧上方并俯视门心，等 {@value #POSE_CAPTURE_SETTLE_TICKS}
     * tick 让区块/光照/遮挡图稳定后截图，然后把虚拟相机诊断写进 marker 并结束。
     */
    private static void advancePoseCapture(Minecraft minecraft) {
        poseCaptureTick++;
        PortalLink link = sameDimensionLink(minecraft);
        if (link == null) {
            finish(minecraft, new IllegalStateException("pose capture: no same-dimension portal"));
            return;
        }
        PortalGeometry g = resolveEndpoint(link.a());
        Vector3d center = new Vector3d(g.origin())
                .fma(g.width() * 0.5, g.axisW())
                .fma(g.height() * 0.5, g.axisH());

        if (!poseCaptureStarted) {
            poseCaptureStarted = true;
            // 侧上方偏移 + 俯视门心：这正是实机反馈里出问题的工况
            Vector3d eye = new Vector3d(center)
                    .fma(-1.2, g.axisW())
                    .fma(0.8, g.axisH())
                    .fma(1.5, g.normal());
            Vector3d toCenter = new Vector3d(center).sub(eye);
            float yaw = (float) Math.toDegrees(Math.atan2(-toCenter.x, toCenter.z));
            float pitch = (float) Math.toDegrees(-Math.asin(Math.max(-1.0, Math.min(1.0,
                    new Vector3d(toCenter).normalize().y))));
            minecraft.player.setPos(eye.x, eye.y - 1.62, eye.z);
            minecraft.player.setYRot(yaw);
            minecraft.player.setXRot(pitch);
            minecraft.player.setOldPosAndRot();
            LOGGER.info("pose capture: eye=({},{},{}) yaw={} pitch={}", eye.x, eye.y, eye.z, yaw, pitch);
            return;
        }
        if (poseCaptureTick < POSE_CAPTURE_SETTLE_TICKS) {
            // 留证阶段顺手抓一份渲染诊断快照：CI 会把 run/logs/** 上传成 artifact，
            // 于是"这一帧的离屏视锥剔掉了多少区段、有多少区段已编译、斜裁剪/外框裁剪是否生效"
            // 都变成了可读的数字，而不是只能靠看截图猜。
            if (poseCaptureTick == POSE_CAPTURE_SETTLE_TICKS - 1) {
                PortalRenderDebugLogger.requestDump();
            }
            return;
        }
        try {
            Screenshot.grab(new File("."), minecraft.getMainRenderTarget(), message -> { });
        } catch (Throwable t) {
            LOGGER.warn("pose capture screenshot failed", t);
        }
        LOGGER.info("pose capture: camera={} bounds={} poseExact={} oblique={}",
                PortalRenderHook.lastCamera, PortalRenderHook.lastBounds,
                PortalRenderHook.lastPoseExact, PortalRenderHook.lastObliqueApplied);
        finish(minecraft, null);
    }

    /**
     * 冒烟场景要用的那扇门：同维度 + 离玩家最近。
     *
     * <p>只按"同维度"取第一个会选到存档里遗留的测试门（几百万格外），
     * 于是区块订阅拿不到数据、断言也对着错的门；加上"最近"这一条才是确定性的。
     */
    private static PortalLink sameDimensionLink(Minecraft minecraft) {
        var dim = minecraft.level.dimension();
        var pos = minecraft.player.position();
        PortalLink best = null;
        double bestDistance = Double.MAX_VALUE;
        for (PortalLink candidate : ClientPortalCache.links()) {
            if (!candidate.dimA().equals(dim) || !candidate.dimB().equals(dim)) {
                continue;
            }
            // 姿态必须走真 provider：船载门的 space 是 SubLevel，写死恒等会让"门跟着船动"在冒烟里假绿
            PortalGeometry g = resolveEndpoint(candidate.a());
            double d = g.origin().distance(pos.x, pos.y, pos.z);
            if (d < bestDistance) {
                bestDistance = d;
                best = candidate;
            }
        }
        return best;
    }

    private static PortalLink crossDimensionLink(Minecraft minecraft) {
        var dimension = minecraft.level.dimension();
        var pos = minecraft.player.position();
        PortalLink best = null;
        double bestDistance = Double.MAX_VALUE;
        for (PortalLink candidate : ClientPortalCache.links()) {
            if (!candidate.dimA().equals(dimension) || candidate.dimA().equals(candidate.dimB())) {
                continue;
            }
            double distance = resolveEndpoint(candidate.a()).origin().distance(pos.x, pos.y, pos.z);
            if (distance < bestDistance) {
                bestDistance = distance;
                best = candidate;
            }
        }
        return best;
    }

    /**
     * 取当前的 frame provider（世界恒等 + 子层级姿态）。
     *
     * <p>和 {@link PortalRenderHook} 用同一份实现：门端点的世界几何必须由 provider 给出姿态。
     * 之前 harness 里三处写死恒等姿态，等于"渲染读 provider、harness 读恒等"两套事实——
     * 将来让 harness 覆盖船载门，就会拿到恒等姿态而误判为通过。
     *
     * <p>拿不到就退回恒等：链接管理器在 {@code ServerStartedEvent} 之后才存在，
     * 而客户端可能在更早的 tick 就跑起来。
     */
    private static PortalFrameProvider frameProvider() {
        PortalLinkManager manager = AeroPortals.links();
        if (manager != null) {
            return manager.frameProvider();
        }
        // 分支写成语句而不是三元表达式：lambda 放进三元分支里需要目标类型推断，容易出歧义
        return space -> Optional.of(Pose.IDENTITY);
    }

    /** 解析端点的世界几何：harness 里所有"门在哪、朝哪"的判定都走这里，不再各自写死恒等。 */
    private static PortalGeometry resolveEndpoint(PortalEndpoint endpoint) {
        return resolveEndpoint(endpoint, frameProvider());
    }

    /**
     * 带注入 provider 的版本：只给船载冒烟用。
     *
     * <p>为什么不改全局状态而是加一个参数：冒烟跑在真实客户端进程里，
     * 渲染线程正在读同一个 provider，动静态字段会污染同一进程的渲染路径。
     */
    private static PortalGeometry resolveEndpoint(PortalEndpoint endpoint, PortalFrameProvider provider) {
        return endpoint.resolve(provider);
    }

    /** 订阅同维度那扇门的目标侧区块。 */
    /** @return 是否成功发出订阅 */
    private static boolean subscribeToAllPortals(Minecraft minecraft) {
        var links = ClientPortalCache.links();
        if (links.isEmpty()) {
            if (ticks % 100 == 0) {
                LOGGER.info("waiting for portals to sync (synced={})", ClientPortalCache.syncedCount());
            }
            return false;
        }
        // 同维度门要区块（能真渲染），跨维度门只要地形（区块没有 ClientLevel 也用不上）
        for (PortalLink link : links) {
            net.neoforged.neoforge.network.PacketDistributor.sendToServer(
                    new com.aeroportal.net.PortalViewSubscribePayload(link.id(), 2));
        }
        LOGGER.info("subscribed to {} portals at tick {}", links.size(), ticks);
        return true;
    }

    /** 把玩家搬到门的正前方（门可能由服务端创建在任何位置）。 */
    private static void positionPlayerAtPortal(Minecraft minecraft, PortalLink link) {
        PortalGeometry g = resolveEndpoint(link.a());
        Vector3d n = g.normal();
        Vector3d eye = new Vector3d(g.origin())
                .fma(g.width() * 0.5, g.axisW())
                .fma(g.height() * 0.5, g.axisH())
                .fma(4.0, n);
        Vector3d fwd = new Vector3d(n).negate();
        float yaw = (float) Math.toDegrees(Math.atan2(-fwd.x, fwd.z));
        minecraft.player.setPos(eye.x, eye.y - 1.62, eye.z);
        minecraft.player.setYRot(yaw);
        minecraft.player.setXRot(0.0f);
        minecraft.player.setOldPosAndRot();
        LOGGER.info("player moved to portal front at ({},{},{}) yaw={}", eye.x, eye.y, eye.z, yaw);
    }

    /** 塔由服务端摆好；客户端只确认它真的存在（服务端日志已给出 blocks=N）。 */
    private static void verifyPillar(Minecraft minecraft) {
        var look = minecraft.player.getLookAngle();
        var flat = new net.minecraft.world.phys.Vec3(look.x, 0.0, look.z);
        if (flat.lengthSqr() < 1e-6) {
            flat = new net.minecraft.world.phys.Vec3(0.0, 0.0, 1.0);
        }
        flat = flat.normalize();
        var eye = minecraft.player.getEyePosition();
        var center = eye.subtract(flat.scale(25.0));
        int present = 0;
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                for (int dy = 0; dy < 6; dy++) {
                    var pos = net.minecraft.core.BlockPos.containing(
                            center.x + dx, Math.floor(eye.y) - 1.0 + dy, center.z + dz);
                    if (minecraft.level.getBlockState(pos).is(net.minecraft.world.level.block.Blocks.MAGENTA_CONCRETE)) {
                        present++;
                    }
                }
            }
        }
        LOGGER.info("pillar verification: {} magenta blocks present at ({},{},{})",
                present, center.x, center.y, center.z);
        if (present == 0) {
            LOGGER.warn("pillar missing on the client; the pixel assertion will have nothing to find");
        }
    }

    /** 在玩家背后 25 格落地摆一座洋红塔：主相机看不到，镜像相机（透过门看）看得到。 */
    @Deprecated
    private static void placePillar(Minecraft minecraft) {
        var look = minecraft.player.getLookAngle();
        var flat = new net.minecraft.world.phys.Vec3(look.x, 0.0, look.z);
        if (flat.lengthSqr() < 1e-6) {
            flat = new net.minecraft.world.phys.Vec3(0.0, 0.0, 1.0);
        }
        flat = flat.normalize();
        var eye = minecraft.player.getEyePosition();
        var center = eye.subtract(flat.scale(25.0));

        int placed = 0;
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                for (int dy = 0; dy < 6; dy++) {
                    var pos = net.minecraft.core.BlockPos.containing(
                            center.x + dx, Math.floor(eye.y) - 1.0 + dy, center.z + dz);
                    if (minecraft.level.setBlockAndUpdate(pos, Blocks.MAGENTA_CONCRETE.defaultBlockState())) {
                        placed++;
                    }
                }
            }
        }
        LOGGER.info("pillar placed blocks={} at ({},{},{})", placed, center.x, center.y, center.z);
    }

    /**
     * 船载门冒烟：验证「端点解析链路真的读 frame provider」。
     *
     * <p><b>做法</b>：用 {@link PortalEndpoint#onSubLevel} 造一个子层级端点，再用可控 provider
     * 喂两个不同的世界姿态，断言解析出来的世界几何跟着变（原点随平移、轴向随旋转）。
     * 端点故意建在局部原点、朝向局部 +X/+Y，这样姿态一变，世界几何必然跟着变，判据最直白。
     *
     * <p><b>为什么还要一条反向对照</b>：旧写法在这里恒等姿态，同一个端点喂两个姿态解析结果完全相等，
     * 断言照样"通过"——那正是误判的来源。所以这里显式用恒等 provider 再解析两次，
     * 断言两次结果相等（identityBlind），证明本用例确实有区分力、不是恒真。
     *
     * <p><b>边界（不要夸大）</b>：姿态是测试自己喂的，不经过 {@code SableCompat} 索引、
     * 不查真实子层级、也不存在真的载具，所以<b>没装 Sable 时同样能跑</b>。
     * 它验证的是"解析链路读 provider"，<b>不是 Sable 本身</b>：Sable 的
     * {@code getAllIntersecting} 索引、{@code logicalPose()} 的数值正确性、真实船载门
     * 的端到端（建船 → 船上建门 → 开船过门）都不在覆盖范围内。
     *
     * <p><b>为什么端点不注册进 {@code PortalLinkManager}</b>：注册就会变成一条真实链接，
     * 被同步给客户端并参与渲染——假子层级没有载具，真 provider 会把它解析到世界原点，
     * 于是凭空多出一扇门，污染主场景的像素断言。注册入口在 {@code AeroPortals}/{@code PortalLinkManager}
     * 里（本任务禁改），而本场景要证明的是解析链路，不是链接存储。
     *
     * @return 写进 marker 的字段值；开关关闭时返回 {@code off}
     */
    private static String runShipScenarioIfEnabled() {
        if (!"true".equals(System.getProperty(SHIP_SMOKE_PROPERTY))) {
            return "off";
        }
        PortalEndpoint endpoint = PortalEndpoint.onSubLevel(SHIP_SUBLEVEL_ID,
                new Vector3d(0.0, 0.0, 0.0),
                new Vector3d(1.0, 0.0, 0.0),
                new Vector3d(0.0, 1.0, 0.0),
                2.0, 3.0);
        // 姿态 A：船停在局部原点、没转向；姿态 B：船平移走 + 绕 Y 轴转 90°。
        // 选 90° 是为了让 axisW 的点积正好落到 0，浮点误差再大也判得出差别。
        Pose poseA = Pose.IDENTITY;
        Pose poseB = new Pose(new Vector3d(100.0, 64.0, -40.0), new Quaterniond().rotateY(Math.PI / 2.0));

        PortalGeometry a = resolveEndpoint(endpoint, fixedPose(poseA));
        PortalGeometry b = resolveEndpoint(endpoint, fixedPose(poseB));
        double originDelta = a.origin().distance(b.origin());
        double axisDot = a.axisW().dot(b.axisW());
        double normalDot = a.normal().dot(b.normal());
        if (originDelta < 1.0) {
            throw new IllegalStateException("ship smoke: sublevel endpoint ignored the pose translation, originDelta="
                    + originDelta);
        }
        if (axisDot > 0.9 || normalDot > 0.9) {
            throw new IllegalStateException("ship smoke: sublevel endpoint ignored the pose rotation, axisDot="
                    + axisDot + " normalDot=" + normalDot);
        }
        // 反向对照：恒等 provider 对同一端点的两次解析必须完全一致（旧写法无法区分姿态）
        double blindDelta = resolveEndpoint(endpoint, identityOnlyProvider()).origin()
                .distance(resolveEndpoint(endpoint, identityOnlyProvider()).origin());
        if (blindDelta > 1e-9) {
            throw new IllegalStateException("ship smoke: identity provider is not pose-blind, delta=" + blindDelta);
        }
        // 生产路径的降级：真 provider 索引不到这个假子层级（没装 Sable、或船不在场）→ 按恒等处理，不能抛
        PortalGeometry viaRealProvider = resolveEndpoint(endpoint);
        if (viaRealProvider.origin().length() > 1e-9) {
            throw new IllegalStateException("ship smoke: unknown sublevel should degrade to identity, origin="
                    + viaRealProvider.origin());
        }
        // 尺寸不参与姿态变换，必须原样带出来（否则门会被缩放成 0 或错位）
        if (a.width() != 2.0 || a.height() != 3.0 || b.width() != 2.0 || b.height() != 3.0) {
            throw new IllegalStateException("ship smoke: size changed during pose resolution, a="
                    + a.width() + "x" + a.height() + " b=" + b.width() + "x" + b.height());
        }
        String summary = String.format(java.util.Locale.ROOT,
                "pass originDelta=%.2f axisDot=%.3f normalDot=%.3f identityBlind=true realProvider=identity",
                originDelta, axisDot, normalDot);
        LOGGER.info("ship smoke: {} (poseA={} poseB={} sable={})", summary, poseA.position(), poseB.position(),
                com.aeroportal.compat.SableCompat.isAvailable() ? "present" : "absent");
        return summary;
    }

    /** 可控 provider：子层级端点用给定姿态，世界端点仍恒等（与 WorldFrameProvider 的形状一致）。 */
    private static PortalFrameProvider fixedPose(Pose pose) {
        return space -> space instanceof FrameSpace.SubLevel ? Optional.of(pose) : Optional.of(Pose.IDENTITY);
    }

    /** 旧写法原样搬过来：一律恒等。用来做"这条断言能不能区分姿态"的反向对照。 */
    private static PortalFrameProvider identityOnlyProvider() {
        return space -> Optional.of(Pose.IDENTITY);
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

    private static String runAssertions(Minecraft minecraft) {
        List<PortalLink> links = ClientPortalCache.links();
        if (ClientPortalCache.syncedCount() <= 0) {
            throw new IllegalStateException("no links synced from server");
        }
        PortalLink link = sameDimensionLink(minecraft);
        if (link == null) {
            throw new IllegalStateException("no same-dimension portal synced");
        }
        PortalGeometry ga = resolveEndpoint(link.a());

        String bounds = PortalRenderHook.lastBounds;
        if (bounds == null || bounds.startsWith("fallback") || bounds.startsWith("rejected")) {
            throw new IllegalStateException("portal bounds not usable: " + bounds);
        }
        if (PortalRenderHook.framesWithPortals <= 0) {
            throw new IllegalStateException("render hook never drew a portal frame");
        }
        if (PortalRenderHook.lastFailure != null) {
            throw new IllegalStateException("reentrant render failed: " + PortalRenderHook.lastFailure);
        }
        if (PortalRenderHook.reentrantRenders <= 0) {
            throw new IllegalStateException("reentrant renderLevel never succeeded, bounds=" + bounds);
        }
        // 虚拟相机姿态必须是**精确**写入的那一条通道。false 意味着反射拿不到 Camera 的
        // protected setter，于是相机位置会叠上玩家的 eyeHeight（1.62 格）、roll 也被丢掉：
        // 门内画面整体偏高、斜门会歪，而且斜裁剪面的原点也跟着错。这种降级在游戏里
        // 看起来像“俯仰角不对”，所以必须让它在 CI 里变成红灯，而不是靠人眼发现。
        if (!PortalRenderHook.lastPoseExact) {
            throw new IllegalStateException("virtual camera pose was not applied exactly "
                    + "(Camera#setPosition/setRotation unavailable); camera=" + PortalRenderHook.lastCamera);
        }
        // 斜裁剪没生效时，出口门的黑曜石框会整块出现在门洞里。同样必须红灯。
        if (!PortalRenderHook.lastObliqueApplied) {
            throw new IllegalStateException("oblique near-plane was not applied; the destination frame "
                    + "will be visible through the portal, bounds=" + bounds);
        }

        try {
            Screenshot.grab(new File("."), minecraft.getMainRenderTarget(), message -> { });
        } catch (Throwable t) {
            LOGGER.warn("screenshot failed", t);
        }

        PortalScreenBounds.Bounds rect = crossDimensionDemoEnabled()
                ? sameDimensionBounds : PortalRenderHook.lastBoundsRect;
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
                    int r = argb & 0xFF;
                    int g = (argb >> 8) & 0xFF;
                    int b2 = (argb >> 16) & 0xFF;
                    if (r > 70 && b2 > 60 && g < 60 && (r - g) > 30 && (b2 - g) > 20) {
                        boolean inFlipped = x >= rect.x() && x < rect.x() + rect.width()
                                && (h - 1 - y) >= rect.y() && (h - 1 - y) < rect.y() + rect.height();
                        boolean inDirect = x >= rect.x() && x < rect.x() + rect.width()
                                && y >= rect.y() && y < rect.y() + rect.height();
                        if (inFlipped || inDirect) {
                            inside++;
                        } else {
                            outside++;
                        }
                    }
                }
            }
        }
        // 区块订阅仍在跨维度改造中：记录但不阻塞流水线
        if (RemoteChunkStorage.size() <= 0) {
            LOGGER.warn("no remote chunks received yet");
        }
        // 跨维度地形仍在开发中：只记录，不作为失败条件（避免整条流水线被半成品拖红）
        if (RemoteTerrainCache.size() <= 0) {
            LOGGER.warn("cross-dimension: no remote terrain received yet");
        }
        if (PortalRenderHook.crossDimensionFrames <= 0) {
            LOGGER.warn("cross-dimension: terrain never rendered yet");
        }
        LOGGER.info("pixels inside={} outside={} remoteChunks={} anchor={}",
                inside, outside, RemoteChunkStorage.size(),
                new Vector3d(ga.origin().x, ga.origin().y, ga.origin().z));
        if (inside < 20) {
            throw new IllegalStateException("no magenta pixels inside portal rect: inside=" + inside
                    + " outside=" + outside + " rect=" + rect);
        }
        if (outside > 0) {
            throw new IllegalStateException("magenta leaked outside portal rect: outside=" + outside);
        }
        return "sameDimPixels=pass sameDimPixelsInside=" + inside + " sameDimPixelsOutside=" + outside;
    }

    private static void verifyCrossDimensionRendering(Minecraft minecraft) {
        PortalLink link = crossDimensionLink(minecraft);
        if (link == null) {
            throw new IllegalStateException("cross-dimension smoke portal was not synced");
        }
        var targetDimension = link.dimB();
        int targetChunks = RemoteChunkStorage.size(targetDimension);
        if (RemoteDimensionStateCache.get(targetDimension) == null) {
            throw new IllegalStateException("no dimension state received for " + targetDimension.location());
        }
        if (targetChunks <= 0) {
            throw new IllegalStateException("no remote chunks received for " + targetDimension.location());
        }
        if (PortalRenderHook.crossDimensionFrames <= 0) {
            throw new IllegalStateException("cross-dimension portal FBO path never rendered");
        }
        if (PortalRenderHook.crossDimensionDrawnChunks <= 0) {
            throw new IllegalStateException("cross-dimension portal drew no target chunks: "
                    + RemoteTerrainRenderer.probe());
        }
        LOGGER.info("cross-dimension smoke passed: target={} chunks={} drawnChunks={}",
                targetDimension.location(), targetChunks, PortalRenderHook.crossDimensionDrawnChunks);
    }

    private static String crossDimensionTargetId(Minecraft minecraft) {
        if (!crossDimensionDemoEnabled() || minecraft.level == null || minecraft.player == null) {
            return "disabled";
        }
        PortalLink link = crossDimensionLink(minecraft);
        return link == null ? "missing" : link.dimB().location().toString();
    }

    private static String crossDimensionStats(Minecraft minecraft) {
        return " crossDimFrames=" + PortalRenderHook.crossDimensionFrames
                + " crossDimTarget=" + crossDimensionTargetId(minecraft)
                + " crossDimDrawnChunks=" + PortalRenderHook.crossDimensionDrawnChunks;
    }
}

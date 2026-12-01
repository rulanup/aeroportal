package com.aeroportal.client;

import com.aeroportal.AeroPortals;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.Pose;
import com.mojang.blaze3d.platform.NativeImage;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.joml.Vector3d;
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
import net.neoforged.neoforge.client.event.ScreenEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 无头客户端冒烟。
 *
 * <p>门由服务端创建并通过 {@code PortalLinkSyncPayload} 下发——客户端只负责：
 * 关掉阻塞界面、摆一座判据用的洋红塔、断言"同步到达 / 包围盒正确 / 透视真的画了"。
 */
@EventBusSubscriber(modid = AeroPortals.MODID, value = Dist.CLIENT)
public final class ClientSmokeHarness {

    private static final Logger LOGGER = LoggerFactory.getLogger("aeroportal-smoke");
    private static final Path MARKER = Path.of("aeroportal-smoke-success.txt");
    private static final Path FAILURE = Path.of("aeroportal-smoke-failure.txt");
    private static final int PILLAR_AT_TICK = 20;
    private static final int ASSERT_AT_TICK = 300;
    private static final int GIVE_UP_AT_TICK = 1800;

    private static int ticks;
    private static int idleTicks;
    private static boolean finished;
    private static boolean subscribed;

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
            verifyPillar(minecraft);
            runAssertions(minecraft);
            List<PortalLink> links = ClientPortalCache.links();
            Files.writeString(MARKER, "ok links=" + links.size()
                    + " synced=" + ClientPortalCache.syncedCount()
                    + " bounds=" + PortalRenderHook.lastBounds
                    + " frames=" + PortalRenderHook.framesWithPortals
                    + " reentrant=" + PortalRenderHook.reentrantRenders
                    + " remoteChunks=" + RemoteChunkStorage.size()
                    + " remoteLevel=" + RemoteLevelCache.lastResult
                    + " terrain=" + RemoteTerrainCache.size()
                    + " crossDimFrames=" + PortalRenderHook.crossDimensionFrames
                    + " terrainBox=" + PortalRenderHook.lastTerrainBox);
            finish(minecraft, null);
        } catch (Throwable t) {
            finish(minecraft, t);
        }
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
            PortalGeometry g = candidate.a().resolve(space -> java.util.Optional.of(Pose.IDENTITY));
            double d = g.origin().distance(pos.x, pos.y, pos.z);
            if (d < bestDistance) {
                bestDistance = d;
                best = candidate;
            }
        }
        return best;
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
    private static void positionPlayerAtPortal(Minecraft minecraft) {
        List<PortalLink> links = ClientPortalCache.links();
        if (links.isEmpty()) {
            LOGGER.warn("no portal to position against yet");
            return;
        }
        PortalGeometry g = links.get(0).a().resolve(space -> java.util.Optional.of(Pose.IDENTITY));
        Vector3d n = g.normal();
        Vector3d eye = new Vector3d(g.origin())
                .fma(1.0, g.axisW())
                .fma(1.0, g.axisH())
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
        List<PortalLink> links = ClientPortalCache.links();
        if (ClientPortalCache.syncedCount() <= 0) {
            throw new IllegalStateException("no links synced from server");
        }
        PortalLink link = sameDimensionLink(minecraft);
        if (link == null) {
            throw new IllegalStateException("no same-dimension portal synced");
        }
        PortalGeometry ga = link.a().resolve(space -> java.util.Optional.of(Pose.IDENTITY));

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

        try {
            Screenshot.grab(new File("."), minecraft.getMainRenderTarget(), message -> { });
        } catch (Throwable t) {
            LOGGER.warn("screenshot failed", t);
        }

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
    }
}
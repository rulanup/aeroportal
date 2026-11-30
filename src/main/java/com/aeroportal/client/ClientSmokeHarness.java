package com.aeroportal.client;

import com.aeroportal.AeroPortals;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.Pose;
import java.nio.file.Files;
import java.nio.file.Path;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import org.joml.Vector3d;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 无头客户端冒烟：由环境变量 {@code AEROPORTAL_SMOKE=1} 打开。
 *
 * <p>进入世界后跑固定步数的断言，写成功标记并主动退出——CI 不能依赖超时来结束进程。
 */
@EventBusSubscriber(modid = AeroPortals.MODID, value = Dist.CLIENT)
public final class ClientSmokeHarness {

    private static final Logger LOGGER = LoggerFactory.getLogger("aeroportal-smoke");
    private static final Path MARKER = Path.of("aeroportal-smoke-success.txt");
    private static final Path FAILURE = Path.of("aeroportal-smoke-failure.txt");

    private static int ticks;
    private static boolean finished;

    private ClientSmokeHarness() {
    }

    @SubscribeEvent
    public static void onClientTick(ClientTickEvent.Post event) {
        if (!"1".equals(System.getenv("AEROPORTAL_SMOKE")) || finished) {
            return;
        }
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft.level == null || minecraft.player == null) {
            return;
        }

        ticks++;
        if (ticks < 60) {
            return;
        }

        finished = true;
        try {
            runAssertions(minecraft);
            Files.writeString(MARKER, "ok level=" + minecraft.level.dimension().location() + " ticks=" + ticks);
            LOGGER.info("smoke passed");
        } catch (Throwable t) {
            try {
                Files.writeString(FAILURE, String.valueOf(t));
            } catch (Exception ignored) {
                // 标记写不出去时，异常本身仍会进日志
            }
            LOGGER.error("smoke failed", t);
        } finally {
            minecraft.stop();
        }
    }

    private static void runAssertions(Minecraft minecraft) {
        BlockPos base = minecraft.player.blockPosition();

        Vector3d origin = new Vector3d(base.getX(), base.getY(), base.getZ());
        PortalEndpoint a = PortalEndpoint.world(origin, new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        PortalEndpoint b = PortalEndpoint.world(origin.add(8, 0, 0), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);

        PortalGeometry ga = a.resolve(space -> java.util.Optional.empty());
        PortalGeometry gb = b.resolve(space -> java.util.Optional.empty());

        // 相机数学：站在 A 前方应得到虚拟相机
        Pose cam = new Pose(new Vector3d(origin.x + 1, origin.y + 1, origin.z + 2), new org.joml.Quaterniond());
        Pose virtual = PortalCameraMath.virtualCamera(ga, gb, cam);
        if (virtual == null) {
            throw new IllegalStateException("virtual camera was rejected");
        }
        if (Math.abs(virtual.position().x - (origin.x + 8 + 1)) > 1e-6) {
            throw new IllegalStateException("virtual camera x mismatch: " + virtual.position());
        }

        // 渲染路径：一帧内能算出包围盒（返回 empty 只说明门在相机后方，不算失败）
        PortalScreenBounds.compute(new org.joml.Matrix4f(), ga, 1280, 720);
        LOGGER.info("camera ok at {}", virtual.position());
    }
}
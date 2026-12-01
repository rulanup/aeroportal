package com.aeroportal;

import com.aeroportal.command.AeroPortalsCommand;
import com.aeroportal.config.AeroPortalsConfig;
import com.aeroportal.frame.WorldFrameProvider;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalLinkManager;
import org.joml.Vector3d;
import com.aeroportal.teleport.PortalTeleportService;
import com.aeroportal.teleport.TeleportCooldown;
import com.mojang.logging.LogUtils;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import org.slf4j.Logger;

@Mod(AeroPortals.MODID)
public class AeroPortals {

    public static final String MODID = "aeroportal";
    public static final Logger LOGGER = LogUtils.getLogger();

    private static PortalLinkManager links;

    public AeroPortals(IEventBus modEventBus, ModContainer modContainer) {
        modContainer.registerConfig(ModConfig.Type.COMMON, AeroPortalsConfig.SPEC);
        NeoForge.EVENT_BUS.register(this);
    }

    public static PortalLinkManager links() {
        return links;
    }

    @SubscribeEvent
    public void onServerStarted(ServerStartedEvent event) {
        links = new PortalLinkManager(event.getServer(), new WorldFrameProvider());
        NeoForge.EVENT_BUS.register(new PortalTeleportService(links,
                new TeleportCooldown(AeroPortalsConfig.TELEPORT_COOLDOWN_TICKS.get())));
        LOGGER.info("{} loaded {} portal link(s)", MODID, links.all().size());


    }

    @SubscribeEvent
    public void onPlayerLogin(PlayerEvent.PlayerLoggedInEvent event) {
        if (!(event.getEntity() instanceof net.minecraft.server.level.ServerPlayer player)) {
            return;
        }
        // 冒烟环境：按玩家当前朝向把门造在他前方 4 格，客户端只负责渲染与断言
        if ("1".equals(System.getenv("AEROPORTAL_SMOKE")) && links != null) {
            createSmokePortal(player);
        }
        AeroPortalsNetwork.syncTo(player);
        LOGGER.info("{} synced {} link(s) to {}", MODID,
                links == null ? 0 : links.all().size(), player.getGameProfile().getName());
    }

    private void createSmokePortal(net.minecraft.server.level.ServerPlayer player) {
        var look = player.getLookAngle();
        var flat = new net.minecraft.world.phys.Vec3(look.x, 0.0, look.z);
        if (flat.lengthSqr() < 1e-6) {
            flat = new net.minecraft.world.phys.Vec3(0.0, 0.0, 1.0);
        }
        flat = flat.normalize();
        var eye = player.getEyePosition();
        var center = eye.add(flat.scale(4.0));

        Vector3d axisH = new Vector3d(0, 1, 0);
        Vector3d normal = new Vector3d(-flat.x, 0, -flat.z).normalize();
        Vector3d axisW = new Vector3d(axisH).cross(normal).normalize();
        Vector3d origin = new Vector3d(center.x, center.y, center.z)
                .fma(-1.0, axisW)
                .fma(-1.5, axisH);
        Vector3d bOrigin = new Vector3d(origin).fma(-8.0, normal);

        links.create(
                PortalEndpoint.world(origin, axisW, axisH, 2, 3),
                PortalEndpoint.world(bOrigin, axisW, axisH, 2, 3),
                player.level().dimension(), player.level().dimension());

        // 再建一条跨维度门：A 在主世界，B 在下界（用于验证跨维度地形渲染）
        // 跨维度演示默认关闭：它会触发的下界区块同步生成会拖慢冒烟链路
        var nether = "true".equals(System.getProperty("aeroportal.crossDimDemo"))
                ? player.server.getLevel(net.minecraft.world.level.Level.NETHER)
                : null;
        if (nether != null) {
            // 下界那侧必须建在下界地表高度：刚性映射保持 Y，建在玩家 Y 上会对着基岩以下的空气
            int nx = (int) Math.floor(origin.x);
            int nz = (int) Math.floor(origin.z);
            // 目标区块未生成时 getHeight 返回 0，必须先强制生成
            nether.getChunk(nx >> 4, nz >> 4);
            // 映射是「B 维度绝对坐标 → A 维度」，所以门建在下界顶上（y=128 基岩层）就只能看到顶上那层，
            // 而洞底地形在 y≈40，永远落在门框下方。这里从 y=70 往下扫第一块实心方块，把门建在洞底。
            // （不能从 100 往下扫：会先撞到洞顶的岩架。）
            int surfaceY = 32;
            for (int y = 70; y > 0; y--) {
                var probe = new net.minecraft.core.BlockPos(nx, y, nz);
                if (!nether.getBlockState(probe).isAir()) {
                    surfaceY = y + 1;
                    break;
                }
            }
            Vector3d netherOrigin = new Vector3d(origin.x, surfaceY, origin.z);
            links.create(
                    PortalEndpoint.world(origin, axisW, axisH, 2, 3),
                    PortalEndpoint.world(netherOrigin, axisW, axisH, 2, 3),
                    player.level().dimension(), nether.dimension());
            LOGGER.info("{} created cross-dimension smoke portal (nether y={})", MODID, surfaceY);
        }

        // 客户端 setPos/setYRot 会被服务端同步覆盖，所以位置必须在这里定
        // 相机必须站在门的“进入侧”：沿法向往前 4 格（center 本身在门平面上，距离为 0 会被贴面保护跳过）
        Vector3d camera = new Vector3d(center.x, center.y, center.z).fma(4.0, normal);
        Vector3d forward = new Vector3d(normal).negate();
        float yaw = (float) Math.toDegrees(Math.atan2(-forward.x, forward.z));
        if (player.level() instanceof net.minecraft.server.level.ServerLevel serverLevel) {
            player.teleportTo(serverLevel, camera.x, camera.y - 1.62, camera.z, yaw, 0.0f);
        }
        // 判据用的洋红塔也由服务端摆：客户端在未加载区块上 setBlockAndUpdate 会静默失败（blocks=0）
        int placed = 0;
        Vector3d behind = new Vector3d(center.x, center.y, center.z).fma(-25.0, forward);
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                for (int dy = 0; dy < 6; dy++) {
                    var pos = net.minecraft.core.BlockPos.containing(
                            behind.x + dx, Math.floor(eye.y) - 1.0 + dy, behind.z + dz);
                    if (player.level().setBlockAndUpdate(pos,
                            net.minecraft.world.level.block.Blocks.MAGENTA_CONCRETE.defaultBlockState())) {
                        placed++;
                    }
                }
            }
        }
        LOGGER.info("{} smoke pillar placed {} blocks at {}", MODID, placed, behind);

        LOGGER.info("{} created smoke portal at {} and moved player to {}", MODID, origin, camera);
    }

    @SubscribeEvent
    public void onPlayerLogout(PlayerEvent.PlayerLoggedOutEvent event) {
        // 门框选择状态是会话级内存状态，玩家走了没人会再读它；不清理就永久留一条 UUID。
        // 配对成功后也会清，但半途退出的玩家只能靠这里。
        com.aeroportal.block.PortalFrameBlock.onPlayerLoggedOut(event.getEntity().getUUID());
    }

    @SubscribeEvent
    public void onServerTick(net.neoforged.neoforge.event.tick.ServerTickEvent.Post event) {
        // 传送侧按 UUID 查子层级姿态，索引过期会让"门跟着船动"变成"门停在上一秒的位置"。
        // Sable 的 plot 网格挂在维度里，这里用主世界——载具绝大多数在主世界。
        com.aeroportal.compat.SableCompat.refresh(
                event.getServer().overworld(), event.getServer().getTickCount());
    }

    @SubscribeEvent
    public void onRegisterCommands(RegisterCommandsEvent event) {
        AeroPortalsCommand.register(event.getDispatcher());
    }
}
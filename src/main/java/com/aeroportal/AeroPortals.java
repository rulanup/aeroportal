package com.aeroportal;

import com.aeroportal.command.AeroPortalsCommand;
import com.aeroportal.compat.create.CreateCompat;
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
    private PortalTeleportService teleports;

    public AeroPortals(IEventBus modEventBus, ModContainer modContainer) {
        modContainer.registerConfig(ModConfig.Type.COMMON, AeroPortalsConfig.SPEC);
        modContainer.registerConfig(ModConfig.Type.CLIENT, com.aeroportal.anchor.AnchorOptions.SPEC);
        NeoForge.EVENT_BUS.register(this);
    }

    public static PortalLinkManager links() {
        return links;
    }

    @SubscribeEvent
    public void onServerStarted(ServerStartedEvent event) {
        links = new PortalLinkManager(event.getServer(), new WorldFrameProvider());
        CreateCompat.onServerStarted(event.getServer());
        teleports = new PortalTeleportService(links,
                new TeleportCooldown(AeroPortalsConfig.TELEPORT_COOLDOWN_TICKS.get()));
        NeoForge.EVENT_BUS.register(teleports);
        LOGGER.info("{} loaded {} portal link(s)", MODID, links.all().size());
        if (com.aeroportal.compat.IpCompat.pipelineDelegated()) {
            // IP 托管：不再做任何门实体对账。门由 IP 自己的机制创建与销毁，
            // 存档里遗留的 Link 只是历史数据，不参与渲染/传送/碰撞（六处管线守卫已停用）。
            LOGGER.info("{} delegated portal behaviour to Immersive Portals; native pipeline disabled",
                    MODID);
        }


    }

    @SubscribeEvent
    public void onPlayerLogin(PlayerEvent.PlayerLoggedInEvent event) {
        if (!(event.getEntity() instanceof net.minecraft.server.level.ServerPlayer player)) {
            return;
        }
        // 冒烟环境：按玩家当前朝向把门造在他前方 4 格，客户端只负责渲染与断言
        if ("1".equals(System.getenv("AEROPORTAL_SMOKE")) && links != null
                && !com.aeroportal.compat.IpCompat.pipelineDelegated()) {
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
        // 双面门开启后，若把 B 放到 A 背面（-8*normal），从 B 望向 -Z 的视线会正面撞上 A 的背面导致嵌套自遮挡；
        // 改为放到 A 前侧 10 格（+10*normal），使虚拟相机落在 player 与洋红塔之间且与 A 无视线交叉。
        Vector3d bOrigin = new Vector3d(origin).fma(10.0, normal);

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
            // Separate source apertures: equal-depth GL_LESS composition lets the older same-dimension
            // surface hide this one completely if both links use the same rectangle.
            Vector3d crossOrigin = new Vector3d(origin).fma(6.0, axisW);
            // Keep the second camera's view clear even beside structures in the smoke world.
            for (int u = -1; u <= 3; u++) {
                for (int d = 0; d <= 5; d++) {
                    Vector3d column = new Vector3d(crossOrigin).fma(u, axisW).fma(d, normal);
                    for (int y = -1; y <= 4; y++) {
                        var pos = net.minecraft.core.BlockPos.containing(column.x, crossOrigin.y + y, column.z);
                        player.level().setBlockAndUpdate(pos, (y == -1
                                ? net.minecraft.world.level.block.Blocks.STONE
                                : net.minecraft.world.level.block.Blocks.AIR).defaultBlockState());
                    }
                }
            }
            // 下界那侧必须建在下界地表高度：刚性映射保持 Y，建在玩家 Y 上会对着基岩以下的空气
            int nx = (int) Math.floor(crossOrigin.x);
            int nz = (int) Math.floor(crossOrigin.z);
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
            Vector3d netherOrigin = new Vector3d(crossOrigin.x, surfaceY, crossOrigin.z);
            // Carve a small lit viewing chamber before any target snapshots can be streamed.
            // The cyan concrete exists only in the Nether, so final-screen cyan pixels prove that
            // target block geometry survived both the off-screen draw and aperture composition.
            Vector3d targetCenter = new Vector3d(netherOrigin).fma(1.0, axisW);
            for (int u = -4; u <= 4; u++) {
                for (int d = -6; d <= 10; d++) {
                    Vector3d column = new Vector3d(targetCenter).fma(u, axisW).fma(d, normal);
                    for (int y = -1; y <= 7; y++) {
                        var pos = net.minecraft.core.BlockPos.containing(column.x, surfaceY + y, column.z);
                        nether.setBlockAndUpdate(pos, (y == -1
                                ? net.minecraft.world.level.block.Blocks.NETHERRACK
                                : net.minecraft.world.level.block.Blocks.AIR).defaultBlockState());
                    }
                }
            }
            Vector3d target = new Vector3d(targetCenter).fma(6.0, normal);
            int cyanPlaced = 0;
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    for (int dy = 0; dy < 4; dy++) {
                        var pos = net.minecraft.core.BlockPos.containing(target.x + dx, surfaceY + dy, target.z + dz);
                        if (nether.setBlockAndUpdate(pos,
                                net.minecraft.world.level.block.Blocks.CYAN_CONCRETE.defaultBlockState())) {
                            cyanPlaced++;
                        }
                    }
                }
            }
            for (int u : new int[]{-3, 3}) {
                Vector3d lamp = new Vector3d(targetCenter).fma(u, axisW).fma(3.0, normal);
                nether.setBlockAndUpdate(net.minecraft.core.BlockPos.containing(lamp.x, surfaceY + 2, lamp.z),
                        net.minecraft.world.level.block.Blocks.SEA_LANTERN.defaultBlockState());
            }
            // Exercise the translucent chunk layer while the capture uses Fabulous output targets.
            for (int u = -1; u <= 1; u++) {
                Vector3d glass = new Vector3d(targetCenter).fma(u, axisW).fma(3.0, normal);
                for (int y = 0; y < 4; y++) {
                    nether.setBlockAndUpdate(net.minecraft.core.BlockPos.containing(glass.x, surfaceY + y, glass.z),
                            net.minecraft.world.level.block.Blocks.CYAN_STAINED_GLASS.defaultBlockState());
                }
            }
            links.create(
                    PortalEndpoint.world(crossOrigin, axisW, axisH, 2, 3),
                    PortalEndpoint.world(netherOrigin, axisW, axisH, 2, 3),
                    player.level().dimension(), nether.dimension());
            LOGGER.info("{} created cross-dimension smoke portal source={} target={} cyanBlocks={} cyanAt={}",
                    MODID, crossOrigin, netherOrigin, cyanPlaced, target);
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
    public void onServerTick(net.neoforged.neoforge.event.tick.ServerTickEvent.Post event) {
        // 传送侧按 UUID 查子层级姿态，索引过期会让"门跟着船动"变成"门停在上一秒的位置"。
        // Sable 的 plot 网格挂在维度里，这里用主世界——载具绝大多数在主世界。
        // **优先级必须留在默认（NORMAL）**：它是整个服务端唯一一处子层级姿态刷新，
        // PortalTeleportService 的传送/区块流式都排在它后面读这份索引。
        // 曾经把它一起挪到 LOWEST，结果是载具移动时门几何晚一 tick，实机表现为门抖一格。
        // 未装 Sable 时不进入 refresh 内部（避免每 tick 拿两次 synchronized 锁并清空 5 张静态表）。
        if (com.aeroportal.compat.SableCompat.isAvailable()) {
            com.aeroportal.compat.SableCompat.refresh(
                    event.getServer().overworld(), event.getServer().getTickCount());
        }
        // 物理化重绑：门先建在世界里、之后 Sable 才把门框搬进子层级时，端点里冻结的 World
        // 坐标系已经过期。放在 refresh 之后（本 tick 的 access 已在索引里）、CreateCompat.tick
        // 之前（重绑触发的 onLinksChanged 能在同一 tick 的索引重建里被消费）。
        com.aeroportal.portal.PortalRebindService.tick(event.getServer());
        CreateCompat.tick(event.getServer());
    }

    /**
     * 远端视区推送的 flush 点：方块增量 + 实体快照。
     *
     * <p><b>必须是 LOWEST</b>：订阅表由 {@code PortalViewStreamer.tick} 在
     * {@code PortalTeleportService} 的 NORMAL 处理器里每 tick 重算，flush 排在它之后
     * 才能让「本 tick 刚订阅上来的门」立刻收到方块更新；排在前面会永远晚一 tick。
     * 与姿态刷新拆成两个处理器，是为了不让「晚一 tick 无所谓」的推送去拖慢姿态刷新。
     *
     * <p><b>远端实体为什么也挂在这里</b>：{@code RemoteEntityStreamer.tick} 读的是同一张
     * 订阅表（哪些玩家正对着哪扇门、目标维度与目标区块），口径与方块推送完全一致。
     * 它同样必须排在 {@code PortalTeleportService} 的 NORMAL 之后——否则玩家刚走近门口时，
     * 这一 tick 拿到的是上一 tick 的订阅快照，门内生物要等下一 tick 才出现（表现为
     * 「门已经画出来了，里面的人慢半拍才冒出来」）。方块与实体放在同一个处理器里，
     * 还顺带保证了两者用同一份订阅快照，不会出现「方块按新区域推、实体按旧区域推」的错位。
     */
    @SubscribeEvent(priority = net.neoforged.bus.api.EventPriority.LOWEST)
    public void onServerTickFlushRemoteUpdates(net.neoforged.neoforge.event.tick.ServerTickEvent.Post event) {
        com.aeroportal.teleport.RemoteViewBlockWatcher.tick(event.getServer());
        com.aeroportal.teleport.RemoteEntityStreamer.tick(event.getServer());
    }

    /**
     * 玩家离开时收掉跨门交互的残留状态。
     *
     * <p>三条链路都是"按玩家存的服务端会话"：持续挖掘的裂纹进度、远端容器菜单的放行票据。
     * 不在这里收掉的话，同一 UUID 重连后会被上一局的状态命中，表现为"刚上线箱子自己关"或
     * "裂纹停在半截"。
     */
    @SubscribeEvent
    public void onPlayerLoggedOut(net.neoforged.neoforge.event.entity.player.PlayerEvent.PlayerLoggedOutEvent event) {
        if (event.getEntity() instanceof net.minecraft.server.level.ServerPlayer player) {
            com.aeroportal.teleport.PortalViewStreamer.forget(player);
            AeroPortalsNetwork.forgetPlayerSubscribe(player.getUUID());
            com.aeroportal.server.CrossPortalDiggingService.onPlayerRemoved(player);
            com.aeroportal.server.CrossPortalContainerSession.forget(player);
        }
    }

    /** 切维度会让"源维度"校验整体失效，旧会话必须丢掉，否则下一 tick 会对着别的维度挖。 */
    @SubscribeEvent
    public void onPlayerChangedDimension(net.neoforged.neoforge.event.entity.player.PlayerEvent.PlayerChangedDimensionEvent event) {
        if (event.getEntity() instanceof net.minecraft.server.level.ServerPlayer player) {
            var previous = player.serverLevel().getServer().getLevel(event.getFrom());
            if (previous != player.serverLevel()) {
                com.aeroportal.compat.SablePlots.leaveDimension(previous, player.getUUID());
            }
            com.aeroportal.teleport.PortalViewStreamer.forget(player);
            AeroPortalsNetwork.forgetPlayerSubscribe(player.getUUID());
            com.aeroportal.server.CrossPortalDiggingService.onPlayerRemoved(player);
            com.aeroportal.server.CrossPortalContainerSession.forget(player);
        }
    }

    /** 服务端停止：所有按玩家/按区块的静态表都要清空，否则集成服务器重开世界会带脏数据。 */
    @SubscribeEvent
    public void onServerStopping(net.neoforged.neoforge.event.server.ServerStoppingEvent event) {
        CreateCompat.onServerStopping(event.getServer());
        com.aeroportal.teleport.RemoteViewBlockWatcher.reset();
        // 重绑服务的轮转游标/上次 tick 是静态的，跨世界必须清掉（tick 计数会重置）
        com.aeroportal.portal.PortalRebindService.reset();
        // 实体的追踪表按「玩家 × 实体」记账，里面存着真实 Entity 引用；
        // 集成服务器重开世界时不清就会指着上一个世界的实体发 update（甚至 NPE）。
        com.aeroportal.teleport.RemoteEntityStreamer.reset();
        com.aeroportal.server.CrossPortalDiggingService.reset();
        com.aeroportal.server.CrossPortalContainerSession.reset();
        com.aeroportal.server.CrossPortalInteractionService.reset();
        AeroPortalsNetwork.resetServerState();
        com.aeroportal.server.CrossPortalSoundForwarder.reset();
    }

    // Wait until ServerStoppingEvent has run the ticket/stream cleanup on the old service.
    // Leaving it subscribed makes every later integrated world drain *and reset* the same queue.
    @SubscribeEvent
    public void onServerStopped(net.neoforged.neoforge.event.server.ServerStoppedEvent event) {
        if (teleports != null) {
            NeoForge.EVENT_BUS.unregister(teleports);
            teleports.detach();
            teleports = null;
        }
        links = null;
        com.aeroportal.compat.SableCompat.releaseWorlds(false);
    }

    @SubscribeEvent
    public void onRegisterCommands(RegisterCommandsEvent event) {
        AeroPortalsCommand.register(event.getDispatcher());
    }
}

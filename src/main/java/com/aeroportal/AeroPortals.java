package com.aeroportal;

import com.aeroportal.command.AeroPortalsCommand;
import com.aeroportal.config.AeroPortalsConfig;
import com.aeroportal.frame.WorldFrameProvider;
import com.aeroportal.portal.PortalLinkManager;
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
    private static final Logger LOGGER = LogUtils.getLogger();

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

        // 冒烟环境下由服务端造一扇门：客户端应当通过 PortalLinkSyncPayload 收到它
        if ("1".equals(System.getenv("AEROPORTAL_SMOKE")) && links.all().isEmpty()) {
            var spawn = event.getServer().overworld().getSharedSpawnPos();
            var origin = new org.joml.Vector3d(spawn.getX(), spawn.getY(), spawn.getZ());
            var endpointA = com.aeroportal.portal.PortalEndpoint.world(origin,
                    new org.joml.Vector3d(1, 0, 0), new org.joml.Vector3d(0, 1, 0), 2, 3);
            var endpointB = com.aeroportal.portal.PortalEndpoint.world(
                    new org.joml.Vector3d(origin).fma(-8.0, new org.joml.Vector3d(0, 0, -1)),
                    new org.joml.Vector3d(1, 0, 0), new org.joml.Vector3d(0, 1, 0), 2, 3);
            links.create(endpointA, endpointB,
                    event.getServer().overworld().dimension(), event.getServer().overworld().dimension());
            LOGGER.info("{} created smoke demo link at {}", MODID, origin);
        }
    }

    @SubscribeEvent
    public void onPlayerLogin(PlayerEvent.PlayerLoggedInEvent event) {
        if (event.getEntity() instanceof net.minecraft.server.level.ServerPlayer player) {
            AeroPortalsNetwork.syncTo(player);
            LOGGER.info("{} synced links to {}", MODID, player.getGameProfile().getName());
        }
    }

    @SubscribeEvent
    public void onRegisterCommands(RegisterCommandsEvent event) {
        AeroPortalsCommand.register(event.getDispatcher());
    }
}
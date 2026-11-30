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
    }

    @SubscribeEvent
    public void onRegisterCommands(RegisterCommandsEvent event) {
        AeroPortalsCommand.register(event.getDispatcher());
    }
}

package com.aeroportal.client.manager;

import com.aeroportal.AeroPortals;
import com.aeroportal.manager.ManagerProtocol.Action;
import com.aeroportal.manager.ManagerProtocol.Entry;
import com.aeroportal.manager.ManagerProtocol.Filter;
import com.aeroportal.manager.ManagerProtocol.Reply;
import com.aeroportal.manager.ManagerProtocol.Request;
import com.mojang.blaze3d.platform.InputConstants;
import java.util.UUID;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.client.settings.KeyConflictContext;
import net.neoforged.neoforge.network.PacketDistributor;
import org.lwjgl.glfw.GLFW;

@EventBusSubscriber(modid = AeroPortals.MODID, value = Dist.CLIENT)
public final class ManagerClient {
    private static final KeyMapping OPEN = new KeyMapping("key.aeroportal.manager", KeyConflictContext.IN_GAME,
            InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_K, "key.categories.aeroportal");
    private static int serial;

    private ManagerClient() {}

    @SubscribeEvent
    public static void register(RegisterKeyMappingsEvent event) { event.register(OPEN); }

    @SubscribeEvent
    public static void tick(ClientTickEvent.Post event) {
        var mc = Minecraft.getInstance();
        while (OPEN.consumeClick()) {
            if (mc.screen == null && mc.getOverlay() == null && mc.player != null && mc.level != null) {
                mc.setScreen(new PortalManagerScreen());
            }
        }
    }

    static int request(Action action, UUID id, String name, UUID token, String search, Filter filter, int page, int size) {
        var connection = Minecraft.getInstance().getConnection();
        if (connection == null || !connection.getConnection().isConnected()
                || !connection.hasChannel(Request.TYPE) || !connection.hasChannel(Reply.TYPE)) return -1;
        int number = ++serial;
        PacketDistributor.sendToServer(new Request(number, action, id, name, token, search, filter, page, size));
        return number;
    }

    public static void accept(Reply reply) {
        if (Minecraft.getInstance().screen instanceof PortalManagerScreen screen) screen.accept(reply);
    }

    static void locate(Entry entry) {
        Minecraft.getInstance().setScreen(null);
        PortalLocator.start(entry);
    }
}

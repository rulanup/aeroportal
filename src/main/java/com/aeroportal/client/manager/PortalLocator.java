package com.aeroportal.client.manager;

import com.aeroportal.AeroPortals;
import com.aeroportal.anchor.AnchorFrame;
import com.aeroportal.anchor.AnchorPlan.Side;
import com.aeroportal.client.ClientPortalCache;
import com.aeroportal.client.PortalRenderHook;
import com.aeroportal.client.anchor.AnchorInput;
import com.aeroportal.manager.ManagerProtocol.End;
import com.aeroportal.manager.ManagerProtocol.Entry;
import com.aeroportal.portal.PortalLink;
import com.mojang.math.Axis;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;
import net.minecraft.world.phys.Vec3;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RenderGuiEvent;

/** A short-lived bearing to the single entrance approved by the server's LOCATE response. */
@EventBusSubscriber(modid = AeroPortals.MODID, value = Dist.CLIENT)
public final class PortalLocator {
    private static final int DURATION = 60 * 20;
    private static PortalLocator active;

    private final Entry target;
    private Vec3 center;
    private Side side;
    private boolean lastKnown;
    private int remaining = DURATION;

    private PortalLocator(Entry target) {
        this.target = target;
        End end = target.source();
        center = new Vec3(end.x(), end.y(), end.z());
        lastKnown = end.frame() != null;
    }

    public static void start(Entry target) {
        Minecraft mc = Minecraft.getInstance();
        active = mc.level != null && mc.player != null && usable(target.source(), mc.level.dimension().location().toString())
                ? new PortalLocator(target) : null;
    }

    static boolean usable(End end, String dimension) {
        return end.resolved() && dimension.equals(end.dimension())
                && Double.isFinite(end.x()) && Double.isFinite(end.y()) && Double.isFinite(end.z());
    }

    @SubscribeEvent
    public static void leave(ClientPlayerNetworkEvent.LoggingOut event) { active = null; }

    @SubscribeEvent
    public static void tick(ClientTickEvent.Post event) {
        if (active == null) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null || mc.getConnection() == null || --active.remaining <= 0
                || !active.target.source().dimension().equals(mc.level.dimension().location().toString())
                || !active.refresh()) active = null;
    }

    static Side findEntrance(Entry target, List<PortalLink> links) {
        for (var link : links) {
            if (target.id().equals(link.id()) && target.source().dimension().equals(link.dimA().location().toString()))
                return Side.of(link.dimA(), link.a());
        }
        return null;
    }

    private boolean refresh() {
        // Check for removal or rebinding four times a second. Never enumerate the cache for display.
        if (side == null || remaining % 5 == 0) {
            side = findEntrance(target, ClientPortalCache.links());
            if (side == null) return false;
        } else if (side.frame() == null) return true;
        // An unloaded Sable plot has no usable world transform. Keep the last confirmed center.
        AnchorFrame frame = AnchorFrame.resolve(side.frame());
        lastKnown = frame == null;
        if (frame != null) {
            Vec3 next = frame.world(side.center());
            if (!Double.isFinite(next.x) || !Double.isFinite(next.y) || !Double.isFinite(next.z)) return false;
            center = next;
        }
        return true;
    }

    /** Minecraft faces +Z at yaw 0. Positive angles rotate the arrow clockwise on screen. */
    static float bearing(double dx, double dz, float yaw) {
        return (float) Math.IEEEremainder(Math.toDegrees(Math.atan2(-dx, dz)) - yaw, 360.0);
    }

    @SubscribeEvent
    public static void hud(RenderGuiEvent.Post event) {
        if (active == null) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null || mc.options.hideGui || mc.screen != null
                || mc.getOverlay() != null || PortalRenderHook.isRenderingPortalView()
                || !active.target.source().dimension().equals(mc.level.dimension().location().toString())) return;
        active.draw(event.getGuiGraphics(), mc);
    }

    private void draw(GuiGraphics g, Minecraft mc) {
        Vec3 delta = center.subtract(mc.player.getEyePosition());
        long rise = Math.round(delta.y);
        String info = Component.translatable("manager.aeroportal.render." + (lastKnown ? "last" : "distance"),
                Math.round(delta.length()), rise > 0 ? "+" + rise : Long.toString(rise)).getString();
        String name = target.label();
        int w = Math.min(g.guiWidth() - 14, Math.max(146, 39 + Math.max(mc.font.width(info), mc.font.width(name))));
        int x = (g.guiWidth() - w) / 2, y = AnchorInput.active() ? 64 : 9;
        int accent = lastKnown ? 0xFFFFCD84 : 0xFFCC9CFF;
        g.fill(x, y, x + w, y + 30, 0xD9121023);
        g.fill(x, y + 29, x + w * remaining / DURATION, y + 30, accent);
        g.drawString(mc.font, mc.font.plainSubstrByWidth(name, w - 36), x + 30, y + 4, 0xFFF6F1FF);
        g.drawString(mc.font, mc.font.plainSubstrByWidth(info, w - 36), x + 30, y + 16, accent);
        if (delta.horizontalDistanceSqr() < 0.25) {
            g.renderOutline(x + 10, y + 10, 9, 9, accent);
            g.fill(x + 13, y + 13, x + 16, y + 16, accent);
            return;
        }
        g.pose().pushPose();
        try {
            g.pose().translate(x + 14, y + 14, 0);
            g.pose().mulPose(Axis.ZP.rotationDegrees(bearing(delta.x, delta.z, mc.gameRenderer.getMainCamera().getYRot())));
            for (int i = 0; i < 7; i++) g.fill(-i, i - 7, i + 1, i - 6, accent);
            g.fill(-1, 0, 2, 7, accent);
        } finally {
            g.pose().popPose();
        }
    }
}

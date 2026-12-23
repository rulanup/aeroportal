package com.aeroportal.client;

import com.aeroportal.AeroPortals;
import com.aeroportal.block.PortalFrameBlock;
import com.aeroportal.portal.FrameSpace;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalGeometry;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import org.joml.Matrix4f;
import org.joml.Vector3d;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** One perimeter per mounted endpoint. No block entities or chunk rebuilds during animation. */
@EventBusSubscriber(modid = AeroPortals.MODID, value = Dist.CLIENT)
public final class FrameLight {
    private record Key(UUID pair, PortalEndpoint end) {}
    private static final Map<Key, FrameLight> lights = new HashMap<>();
    private static ClientLevel world;
    private static int tick;
    private int seen, pulse = -100;
    private final Matrix4f transform = new Matrix4f();
    private final Matrix4f basis = new Matrix4f();
    private double depth;
    private PortalGeometry fixed;
    private BlockPos firstCorner, lastCorner;

    static void clearWorld() {
        lights.clear();
        world = null;
    }

    public static void flash(UUID pair) {
        lights.forEach((key, light) -> {
            if (key.pair.equals(pair)) light.pulse = tick;
        });
    }

    @SubscribeEvent
    public static void update(ClientTickEvent.Post event) {
        var mc = Minecraft.getInstance();
        if (world != mc.level) {
            lights.clear();
            world = mc.level;
        }
        if (world == null || mc.isPaused()) return;
        tick++;
        if ((tick & 1) != 0) return;
        for (var link : ClientPortalCache.links()) {
            if (link.dimA().equals(world.dimension())) track(link.pairId(), link.a());
            if (link.dimB().equals(world.dimension())) track(link.pairId(), link.b());
        }
        lights.values().removeIf(l -> tick - l.seen >= 6);
    }

    private static void track(UUID pair, PortalEndpoint e) {
        var key = new Key(pair, e);
        var l = lights.get(key);
        if (l != null && l.seen == tick) return;
        if (l == null || tick % 20 == 0) {
            if (e.width() > 64 || e.height() > 64 || e.width() != Math.rint(e.width())
                    || e.height() != Math.rint(e.height())) return;
            var n = e.axisW().cross(e.axisH(), new Vector3d());
            int sign = mounted(e, n, -0.5) ? -1 : mounted(e, n, 0.5) ? 1 : 0;

            if (l == null) {
                l = new FrameLight();
                lights.put(key, l);
            }
            l.depth = sign;
            if (sign != 0 && e.space() instanceof FrameSpace.World) {
                l.fixed = e.resolveOrEmpty(null).orElseThrow();
                var p = new Vector3d(e.localOrigin()).fma(sign * .5, n)
                        .fma(-.5, e.axisW()).fma(-.5, e.axisH());
                l.firstCorner = BlockPos.containing(p.x, p.y, p.z);
                p.fma(e.width() + 1, e.axisW()).fma(e.height() + 1, e.axisH());
                l.lastCorner = BlockPos.containing(p.x, p.y, p.z);
            }
        }
        l.seen = tick;
    }

    private static boolean mounted(PortalEndpoint e, Vector3d n, double d) {
        var p = new Vector3d();
        var pos = new BlockPos.MutableBlockPos();
        int w = (int)e.width(), h = (int)e.height();
        for (int i = -1; i <= w; i++) {
            for (int j = -1; j <= h; j += i == -1 || i == w ? 1 : h+1) {
                p.set(e.localOrigin()).fma(i+.5, e.axisW()).fma(j+.5, e.axisH()).fma(d, n);
                pos.set(p.x, p.y, p.z);
                if (p.distanceSquared(pos.getX()+.5, pos.getY()+.5, pos.getZ()+.5) > 1e-6
                        || !(world.getBlockState(pos).getBlock() instanceof PortalFrameBlock)) return false;
            }
        }
        return true;
    }

    @SubscribeEvent
    public static void render(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_TRANSLUCENT_BLOCKS
                || lights.isEmpty() || world != Minecraft.getInstance().level) return;
        var mc = Minecraft.getInstance();
        if (mc.getOverlay() != null) return;
        var buffers = mc.renderBuffers().bufferSource();
        var camera = event.getCamera().getPosition();
        double time = tick + event.getPartialTick().getGameTimeDeltaPartialTick(false);
        VertexConsumer out = null;
        for (var entry : lights.entrySet()) {
            var l = entry.getValue();
            if (l.depth == 0) continue;
            // During resource reload the links survive while the terrain buffers are empty.
            // Ship plot positions do not belong to the main world's section grid.
            if (l.fixed != null && (!mc.levelRenderer.isSectionCompiled(l.firstCorner)
                    || !mc.levelRenderer.isSectionCompiled(l.lastCorner))) continue;
            var g = l.fixed != null ? l.fixed : PortalRenderHook.renderGeometry(entry.getKey().end, PortalRenderHook.frameProvider());
            if (g == null || g.origin().distanceSquared(camera.x, camera.y, camera.z) > 128*128) continue;
            if (out == null) out = buffers.getBuffer(RenderType.debugQuads());
            l.draw(g, camera, event.getPoseStack().last().pose(), out, time);
        }
        if (out != null) {
            var shader = RenderSystem.getShader();
            try {
                buffers.endBatch(RenderType.debugQuads());
            } finally {
                RenderSystem.setShader(() -> shader);
            }
        }
    }

    private void draw(PortalGeometry g, Vec3 eye, Matrix4f view, VertexConsumer out, double time) {
        var n = g.normal();
        double side = n.dot(eye.x-g.origin().x, eye.y-g.origin().y, eye.z-g.origin().z);
        double z = side > depth*.5 ? depth*.5+.502 : depth*.5-.502;
        var o = g.origin();
        var u = g.axisW();
        var v = g.axisH();
        var pose = transform.set(view).translate((float)(o.x-eye.x+z*n.x),
                (float)(o.y-eye.y+z*n.y),(float)(o.z-eye.z+z*n.z))
                .mul(basis.set((float)u.x,(float)u.y,(float)u.z,0,
                        (float)v.x,(float)v.y,(float)v.z,0,(float)n.x,(float)n.y,(float)n.z,0,0,0,0,1));
        float w = (float)g.width(), h = (float)g.height();
        double length = 2*(w+h+0.75);
        double offset = 0;
        double fade = Math.min(1, (6+seen-time)/5);
        for (int i = 0; i < 4; i++) {
            float span = (i%2 == 0 ? w : h);
            int steps = Math.abs(side)>48 ? 1 : (int)span*2+1;
            for (int j = 0; j < steps; j++) {
                float a = -.1875f + (span+.375f)*j/steps;
                float b = -.1875f + (span+.375f)*(j+1)/steps;
                double s = (offset+a+.1875)/length;
                double wave = .5+.5*Math.cos(2*Math.PI*(s*4-time/32));
                double hit = Math.max(0,1-Math.abs(time-pulse-10*s)/4);
                int rgb = net.minecraft.util.FastColor.ARGB32.lerp((float)hit,0xffa32aff,0xff27defb);
                rect(out,pose,a,-.27f,b,-.105f,alpha(rgb,fade*.45));
                rect(out,pose,a,-.225f,b,-.15f,alpha(rgb,fade));
                rect(out,pose,a,-.20f,b,-.175f,alpha(0xffffffff,fade*(.28+.68*wave)));
            }
            double boost = Math.max(0,1-Math.abs(time-pulse-10*offset/length)/4);
            float x = -.5f, y = -.5f, r = .21f;
            int gem = alpha(boost>0 ? 0xff72ffff : 0xffdaabff,fade*(.3+.16*Math.sin(time*.13)+.5*boost));
            out.addVertex(pose,x-r,y,0).setColor(gem);
            out.addVertex(pose,x,y-r,0).setColor(gem);
            out.addVertex(pose,x+r,y,0).setColor(gem);
            out.addVertex(pose,x,y+r,0).setColor(gem);
            offset += span+.375;
            pose.translate(span,0,0).rotateZ((float)Math.PI/2);
        }
    }

    private static int alpha(int color, double a) {
        return (color & 0xffffff) | (int)(255*Math.clamp(a,0,1)) << 24;
    }

    private static void rect(VertexConsumer out, Matrix4f m, float x, float y, float r, float b, int c) {
        out.addVertex(m,x,y,0).setColor(c);
        out.addVertex(m,r,y,0).setColor(c);
        out.addVertex(m,r,b,0).setColor(c);
        out.addVertex(m,x,b,0).setColor(c);
    }
}

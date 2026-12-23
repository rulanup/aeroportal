package com.aeroportal.client;

import com.aeroportal.AeroPortals;
import com.aeroportal.anchor.AnchorFrame;
import com.aeroportal.anchor.AnchorMath;
import com.aeroportal.anchor.AnchorMath.Issue;
import com.aeroportal.anchor.AnchorOptions;
import com.aeroportal.anchor.AnchorPlan;
import com.aeroportal.anchor.AnchorPlan.Mode;
import com.aeroportal.anchor.AnchorPlan.Side;
import com.aeroportal.client.anchor.AnchorCursor;
import com.aeroportal.client.anchor.AnchorInput;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.network.chat.Component;
import net.minecraft.world.phys.Vec3;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.RenderGuiEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import org.joml.Matrix4f;
import org.joml.Vector3f;

/** Renders confirmed points separately from the candidate produced by the shared solver. */
@EventBusSubscriber(modid = AeroPortals.MODID, value = Dist.CLIENT)
public final class ClientPortalCreationPreview {
    private static final int VIOLET = 0xFFCD88FF, CYAN = 0xFF56F1FF, GOLD = 0xFFFFD074, RED = 0xFFFF5369;
    private static final int STEPS = 64;
    private static final double[] SIN = new double[STEPS+1], COS = new double[STEPS+1];
    static {
        for (int n = 0; n <= STEPS; n++) {
            SIN[n] = Math.sin(Math.PI*2*n/STEPS);
            COS[n] = Math.cos(Math.PI*2*n/STEPS);
        }
    }
    private static final Guides GUIDES = new Guides();
    private static AnchorCursor lastCursor;
    private ClientPortalCreationPreview() {}

    @SubscribeEvent
    public static void clear(net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent.LoggingOut event) {
        lastCursor = null;
        GUIDES.reset();
    }

    private static boolean visible() {
        return AnchorInput.active() && AnchorInput.cursor() != null && Minecraft.getInstance().getOverlay() == null
                && !Minecraft.getInstance().options.hideGui
                && !PortalRenderHook.isRenderingPortalView();
    }

    private static Side resolve(Side s) {
        if (s == null || s.dimension() != Minecraft.getInstance().level.dimension()) return null;
        AnchorFrame f = AnchorFrame.resolve(s.frame());
        return f == null ? null : f.world(s);
    }

    @SubscribeEvent
    public static void draw(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_TRANSLUCENT_BLOCKS || !visible()) return;
        var c = AnchorInput.cursor();
        var plan = c.plan();
        var pose = event.getPoseStack().last().pose();
        Vec3 camera = event.getCamera().getPosition();
        if (plan.mode() != Mode.REMOVE && c.frame().id() == null && (plan.first() == null || plan.first().frame() == null)
                && c.equals(lastCursor) && GUIDES.rest == resting(c)) {
            GUIDES.draw(pose, camera);
            return;
        }
        Side first = plan.mode().constructs() ? resolve(plan.first()) : null;
        Side work = plan.mode().constructs() ? resolve(plan.work()) : null;
        Side proposed = resolve(c.trial().side());
        Side selection = resolve(c.highlight());
        if (selection == null && plan.pick() != null) selection = resolve(plan.pick().source());
        var g = GUIDES;
        g.reset();
        g.eye = camera;
        g.rest = resting(c);
        lastCursor = c;
        int colour = resting(c) ? CYAN : c.trial().ok() ? VIOLET : RED;
        Vec3 cursor = c.cursor();
        if (!AnchorMath.finite(cursor)) return;
        if (first != null || proposed != null && proposed.complete()) {
            if (first != null) g.fill(first, CYAN, 34);
            if (proposed != null && proposed.complete()) g.fill(proposed, colour, 54);
        }
        if (first != null) g.rectangle(first, CYAN, true);
        if (selection != null && plan.mode() == Mode.REMOVE) {
            g.rectangle(selection, RED, false);
            if (!AnchorInput.single()) {
                var id = plan.pick() != null ? plan.pick().link() : c.aim().target();
                var other = AnchorInput.partner(id);
                Side peer = other == null ? null : resolve(Side.of(other.dimA(), other.a()));
                if (peer != null) g.rectangle(peer, RED, false);
            }
        } else if (selection != null) g.rectangle(selection, GOLD, true);
        if (proposed != null && proposed.complete()) g.rectangle(proposed, colour, true);
        if (work != null && !work.complete() && !plan.suspended()) {
            Vec3 o = work.origin();
            if (proposed != null && proposed.pickedOrigin() != null) {
                g.line(o, proposed.origin(), GOLD);
                if (work.width() != null) g.line(o.add(work.width()), proposed.origin().add(work.width()), GOLD);
            }
            g.marker(o, CYAN);
            if (work.width() == null) {
                g.line(o, cursor, colour);
                if (work.normal() != null) {
                    g.guidePlane(o, work.normal(), Math.max(1, o.distanceTo(cursor)));
                } else if (plan.first() != null && plan.mode() == Mode.CREATE) {
                    g.circle(o, c.ray(), plan.first().width().length(), 0xB0FFD074);
                }
            } else {
                Vec3 w = work.width();
                g.line(o, o.add(w), CYAN);
                g.marker(o.add(w), CYAN);
                Vec3 n = w.normalize();
                g.line(o.subtract(n.scale(.45)), o.add(w).add(n.scale(.45)), 0xB0FFD074);
                if (plan.first() == null) g.guidePlane(o, n, Math.max(1, o.distanceTo(cursor)));
                else g.circle(o, n, plan.first().height().length(), GOLD);
                g.line(o, cursor, colour);
            }
        }
        if (plan.mode() == Mode.MOVE && plan.pick() != null && selection != null) {
            Vec3 grab = plan.pick().grab();
            g.guidePlane(grab, plan.pick().axis(), 2.2);
            g.line(grab, cursor, GOLD);
        }
        if (!resting(c)) g.marker(cursor, colour);
        g.draw(pose, camera);
    }

    private static final class Guides {
        // This batch contains only world positions and colors. No level, sprite, GPU buffer
        // or per-frame PoseStack is retained across renders. Its size is bounded by the guides.
        private final Vec3[] points = new Vec3[768];
        private final int[] colors = new int[768];
        private final Vector3f tmp = new Vector3f();
        private int count, filled;
        private Matrix4f matrix;
        private Vec3 eye;
        private VertexConsumer out;
        private boolean rest;

        void reset() { count = filled = 0; }

        void draw(Matrix4f pose, Vec3 camera) {
            var buffers = Minecraft.getInstance().renderBuffers().bufferSource();
            eye = camera;
            matrix = pose;
            try {
                if (filled > 0) {
                    out = buffers.getBuffer(RenderType.debugQuads());
                    for (int i = 0; i < filled; i++) vertex(points[i], colors[i]);
                    buffers.endBatch(RenderType.debugQuads());
                }
                if (count > filled) {
                    out = buffers.getBuffer(RenderType.lines());
                    for (int i = filled; i < count; i += 2) emit(points[i], points[i+1], colors[i]);
                    buffers.endBatch(RenderType.lines());
                }
            } finally {
                matrix = null;
                out = null;
            }
        }

        void add(Vec3 p, int color) {
            points[count] = p;
            colors[count++] = color;
        }

        void line(Vec3 a, Vec3 b, int color) { add(a, color); add(b, color); }

        VertexConsumer vertex(Vec3 p, int color) {
            // Subtract in doubles before float conversion, including at the world border.
            double dx = p.x-eye.x, dy = p.y-eye.y, dz = p.z-eye.z;
            double bias = 1 - Math.min(.002, .008 / Math.max(.001, Math.sqrt(dx*dx+dy*dy+dz*dz)));
            matrix.transformPosition((float)(dx*bias), (float)(dy*bias), (float)(dz*bias), tmp);
            return out.addVertex(tmp.x, tmp.y, tmp.z).setColor(color);
        }
        void emit(Vec3 a, Vec3 b, int color) {
            double dx = b.x-a.x, dy = b.y-a.y, dz = b.z-a.z;
            double len = Math.sqrt(dx*dx+dy*dy+dz*dz);
            if (len < 1e-7) return;
            matrix.transformDirection((float)(dx/len), (float)(dy/len), (float)(dz/len), tmp);
            float x = tmp.x, y = tmp.y, z = tmp.z;
            vertex(a, color).setNormal(x,y,z);
            vertex(b, color).setNormal(x,y,z);
        }
        void fill(Side s, int color, int alpha) {
            int shade = (color & 0xFFFFFF) | alpha << 24;
            var o = s.origin();
            add(o, shade);
            add(o.add(s.width()), shade);
            add(o.add(s.width()).add(s.height()), shade);
            add(o.add(s.height()), shade);
            filled = count;
        }
        void marker(Vec3 center, int color) {
            double r = Math.clamp(eye.distanceTo(center)*.014, .043, .65);
            Vec3 top = center.add(0,r,0), bottom = center.add(0,-r,0);
            Vec3 prev = center.add(r,0,0);
            for (int i=1;i<=4;i++) {
                Vec3 p = center.add(COS[i*16]*r,0,SIN[i*16]*r);
                line(prev,p,color); line(top,p,color); line(bottom,p,color);
                prev = p;
            }
        }
        void rectangle(Side s, int color, boolean grid) {
            Vec3 o = s.origin(), w = s.width(), h = s.height();
            Vec3 u = o.add(w), v = o.add(h), q = u.add(h);
            line(o,u,color); line(o,v,color); line(v,q,color); line(u,q,color);
            if (grid) {
                int thin = (color & 0xFFFFFF) | 0x51000000;
                for (int i = 1; i < 4; i++) {
                    Vec3 a = o.add(w.scale(i*.25)), b = o.add(h.scale(i*.25));
                    line(a,a.add(h),thin); line(b,b.add(w),thin);
                }
            }
            double r = Math.clamp(Math.min(w.length(),h.length())*.19,.20,1.25);
            Vec3 center = s.center(), normal = s.facing();
            arrow(center, normal, w.normalize(), r, GOLD);
            // Arrow along the chosen height explicitly shows which edge becomes the top.
            arrow(o.add(w.scale(.12)), h.normalize(), w.normalize(), r, color);
            marker(q,color);
            if (color == CYAN) {
                marker(o,color);
                marker(u,color);
                marker(v,color);
            }
        }
        void arrow(Vec3 o, Vec3 axis, Vec3 cross, double r, int color) {
            Vec3 end = o.add(axis.scale(r)), neck = o.add(axis.scale(.68*r)), wing = cross.scale(r*.19);
            line(o,end,color); line(end,neck.add(wing),color); line(end,neck.subtract(wing),color);
        }
        Vec3 tangent(Vec3 axis) {
            return axis.cross(Math.abs(axis.y) < .92 ? new Vec3(0,1,0) : new Vec3(1,0,0)).normalize();
        }
        void circle(Vec3 center, Vec3 axis, double r, int color) {
            Vec3 u = tangent(axis), v = axis.cross(u);
            Vec3 prev = center.add(u.scale(r));
            for (int i=1; i<=STEPS; i++) {
                double a=COS[i]*r, b=SIN[i]*r;
                Vec3 p=center.add(u.x*a+v.x*b, u.y*a+v.y*b, u.z*a+v.z*b);
                line(prev,p,color);
                prev=p;
            }
        }
        void guidePlane(Vec3 center, Vec3 axis, double radius) {
            double r = Math.min(6, radius * 1.12);
            Vec3 u = tangent(axis), v = axis.cross(u);
            Vec3 a = u.scale(r), b = v.scale(r);
            for (int i=-3; i<=3; i++) {
                Vec3 p=center.add(u.scale(i*r/3)), q=center.add(v.scale(i*r/3));
                int color=i==0 ? 0xCCFFD074 : 0x57FFD074;
                line(p.subtract(b),p.add(b),color);
                line(q.subtract(a),q.add(a),color);
            }
        }
    }

    @SubscribeEvent
    public static void hud(RenderGuiEvent.Post event) {
        if (!visible()) return;
        var c = AnchorInput.cursor();
        var p = c.plan();
        Minecraft mc = Minecraft.getInstance();
        GuiGraphics g = event.getGuiGraphics();
        int center = g.guiWidth()/2;
        Issue problem = AnchorInput.warning();
        if (problem == Issue.OK && !resting(c) && p.mode() != Mode.REMOVE) problem = c.trial().issue();
        String notice = AnchorInput.notice();
        int color = notice != null ? CYAN : problem == Issue.OK ? VIOLET : RED;
        int progress = p.stage();
        boolean triple = p.mode() == Mode.CREATE;
        String step = instruction(p);
        String detail = notice != null ? Component.translatable("anchor.aeroportal.notice." + notice).getString() :
                problem != Issue.OK ? Component.translatable(problem.key()).getString() :
                AnchorInput.waiting() ? Component.translatable("anchor.aeroportal.wait").getString() : step;
        String dims = size(c);
        int grid = AnchorOptions.grid();
        String top = Component.translatable(p.mode().key()).getString() + "   " + (grid == 0 ?
                Component.translatable("anchor.aeroportal.free").getString() : "1/" + grid) + "   " + dims;
        if (c.trial().side() != null && c.trial().side().pickedOrigin() != null) {
            top += "   " + Component.translatable("anchor.aeroportal.mounted").getString();
        }
        int w = Math.min(g.guiWidth()-12, Math.max(200, Math.max(mc.font.width(top), mc.font.width(detail))+22));
        int x = center - w/2, y = 9;
        g.fill(x,y,x+w,y+35,0xD0101422);
        g.fill(x,y,x+2,y+35,color);
        g.drawCenteredString(mc.font, mc.font.plainSubstrByWidth(top,w-10),center,y+5,GOLD);
        g.drawCenteredString(mc.font, mc.font.plainSubstrByWidth(detail,w-10),center,y+18,color);
        int total = triple ? 6 : p.mode() == Mode.QUICK ? 4 : p.mode() == Mode.FRAME ? 4 : 2;
        int done = triple ? progress : p.mode().constructs() ?
                (p.first()==null?0:2)+(p.work()==null?0:1) : p.pick()==null?0:1;
        int segment=(w-12)/total;
        for (int i=0; i<total; i++) {
            int start=x+6+i*segment;
            g.fill(start,y+30,start+segment-3,y+32,i<done ? CYAN : i==done ? color : 0xFF49516A);
        }
        if (g.guiWidth() >= 340) {
            String hint = Component.translatable(p.mode() == Mode.REMOVE ? "anchor.aeroportal.delete.keys" : "anchor.aeroportal.keys",
                    mc.options.keyAttack.getTranslatedKeyMessage(), mc.options.keyUse.getTranslatedKeyMessage()).getString();
            int half = Math.min(g.guiWidth()/2 - 3, mc.font.width(hint)/2 + 6);
            g.fill(center-half,y+37,center+half,y+51,0xAA101422);
            g.drawCenteredString(mc.font,mc.font.plainSubstrByWidth(hint,half*2-2),center,y+40,0xFFE6E5FF);
        }
    }

    private static boolean resting(AnchorCursor c) {
        return AnchorInput.warning() == Issue.OK &&
                (c.trial().issue() == Issue.REPEAT || c.trial().issue() == Issue.PARALLEL);
    }

    private static String instruction(AnchorPlan p) {
        String key;
        if (p.mode().constructs()) {
            if (p.work()!=null && p.work().complete()) key="confirm";
            else if (p.mode()==Mode.FRAME) key=p.work()==null?"frame_start":"frame_end";
            else if (p.work()==null) key="origin";
            else if (p.mode()==Mode.QUICK) key="diagonal";
            else if (p.work().width()==null) key=p.first()==null?"width":"aim_width";
            else key=p.first()==null?"height":"aim_height";
            String number = p.mode() == Mode.CREATE && p.stage() < 6 ? (p.stage() % 3 + 1) + "/3  " : "";
            return (p.first()==null?"A  ":"B  ") + number + Component.translatable("anchor.aeroportal.step."+key).getString();
        }
        if (p.mode() == Mode.REMOVE && AnchorInput.cursor().aim() == null)
            return Component.translatable("anchor.aeroportal.delete.air").getString();
        key = p.pick()==null?"select":switch(p.mode()){
            case MOVE -> "move";
            case REMOVE -> "remove";
            default -> "copy";
        };
        return Component.translatable("anchor.aeroportal.step."+key).getString();
    }

    private static String size(AnchorCursor c) {
        Side s = c.trial().side();
        if (s==null || s.width()==null) s = c.highlight()!=null ? c.highlight() : c.plan().first();
        if (s==null || s.width()==null) return c.surface() ?
                Component.translatable("anchor.aeroportal.surface").getString() : "↔ "+AnchorOptions.distance()+" m";
        Vec3 h = s.height() == null && c.plan().first() != null ? c.plan().first().height() : s.height();
        return format(s.width().length())+" × "+(h==null?"?":format(h.length()));
    }

    private static String format(double value) {
        return Double.toString(Math.round(value * 1000) / 1000.0);
    }
}

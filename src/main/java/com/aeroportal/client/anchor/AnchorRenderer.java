package com.aeroportal.client.anchor;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.math.Axis;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.BlockEntityWithoutLevelRenderer;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.Sheets;
import net.minecraft.client.renderer.entity.ItemRenderer;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.client.NeoForgeRenderTypes;
import org.joml.Vector3f;

import static com.aeroportal.client.anchor.AnchorModel.*;

/** Native item extension. Metal and crystal retain their normals. Diodes have no diffuse shading. */
final class AnchorRenderer extends BlockEntityWithoutLevelRenderer {
    private static final int[] AMETHYST = {0x913DF9, 0xC27AFF, 0xE7ABFF, 0xFFF4FF};
    private static final int[] EXCITED = {0xC496FF, 0xEACDFF, 0xFFF5FF, 0xFFFFFF};
    private static final int[] LINKED = {0x2199EC, 0x38EDFF, 0x99FCFF, 0xE8FFFF};
    private static final int[] FAULT = {0x88156E, 0xF63372, 0xFF7397, 0xFFD1E0};
    private static final int[] REST = colours(new AnchorMotion.Frame(), new int[COUNT]);

    private final Vector3f normal = new Vector3f();
    private final Vector3f position = new Vector3f();
    private final AnchorMotion.Frame frame = new AnchorMotion.Frame();
    private final int[] palette = new int[COUNT];

    AnchorRenderer() {
        super(Minecraft.getInstance().getBlockEntityRenderDispatcher(), Minecraft.getInstance().getEntityModels());
    }

    @Override
    public void renderByItem(ItemStack stack, ItemDisplayContext context, PoseStack poses,
                             MultiBufferSource buffers, int light, int overlay) {
        Minecraft mc = Minecraft.getInstance();
        if (!(mc.getModelManager().getModel(ID) instanceof AnchorModel model)) return;
        if (context == ItemDisplayContext.GUI) {
            VertexConsumer icon = ItemRenderer.getFoilBufferDirect(buffers,
                    NeoForgeRenderTypes.getUnlitTranslucent(TextureAtlas.LOCATION_BLOCKS, false), true, stack.hasFoil());
            drawIcon(icon, poses.last(), model.icon, overlay);
            return;
        }
        VertexConsumer vertices = ItemRenderer.getFoilBufferDirect(buffers, Sheets.cutoutBlockSheet(), true, stack.hasFoil());
        boolean held = context.firstPerson() || context == ItemDisplayContext.THIRD_PERSON_LEFT_HAND
                || context == ItemDisplayContext.THIRD_PERSON_RIGHT_HAND;
        AnchorMotion motion = held ? AnchorAnimations.lookup(stack) : null;
        if (motion == null) {
            // Stable, stateless displays in inventory, item frames, drops, and during equip transitions.
            for (int i = 0; i < COUNT; i++) {
                model.parts[i].draw(vertices, poses.last(), i < NODE ? light : LightTexture.FULL_BRIGHT,
                        overlay, REST[i], 0, 0, normal, position);
            }
            return;
        }
        motion.sample(mc.getTimer().getGameTimeDeltaPartialTick(false), frame);
        colours(frame, palette);
        model.parts[BODY].draw(vertices, poses.last(), light, overlay, -1, 0, 0, normal, position);
        arms(model, poses, vertices, ARM, light, overlay);
        poses.pushPose();
        poses.translate(0, frame.bob / 16, 0);
        rotate(poses, Axis.YP, frame.angle, 8, 11, 1.78f);
        for (int i = CRYSTAL; i < LAMP; i++) {
            model.parts[i].draw(vertices, poses.last(), LightTexture.FULL_BRIGHT, overlay,
                    palette[i], 0, 0, normal, position);
        }
        poses.popPose();
        // Opaque swatches in the unsorted unlit pipeline keep depth writes. Draw each face just once.
        vertices = buffers.getBuffer(NeoForgeRenderTypes.getUnlitTranslucent(TextureAtlas.LOCATION_BLOCKS, false));
        arms(model, poses, vertices, NODE, LightTexture.FULL_BRIGHT, overlay);
        for (int i = LAMP; i < COUNT; i++) {
            var mesh = i == SCREEN && context == ItemDisplayContext.FIRST_PERSON_LEFT_HAND
                    ? model.leftScreen : model.parts[i];
            mesh.draw(vertices, poses.last(), LightTexture.FULL_BRIGHT, overlay, palette[i],
                    i == SCREEN ? frame.column * model.columnWidth : 0,
                    i == SCREEN ? frame.scope * model.rowHeight : 0, normal, position);
        }
    }

    private void drawIcon(VertexConsumer vertices, PoseStack.Pose pose, TextureAtlasSprite sprite, int overlay) {
        for (int i = 0; i < 4; i++) {
            int x = i == 1 || i == 2 ? 1 : 0;
            int y = i >= 2 ? 1 : 0;
            pose.pose().transformPosition(x, y, .5f, position);
            vertices.addVertex(position.x, position.y, position.z, -1, sprite.getU(x), sprite.getV(1 - y),
                    overlay, LightTexture.FULL_BRIGHT, 0, 0, 1);
        }
    }

    private void arms(AnchorModel model, PoseStack poses, VertexConsumer vertices, int start, int light, int overlay) {
        for (int arm = 0; arm < 3; arm++) {
            if (frame.open != 0) {
                poses.pushPose();
                float x = arm == 0 ? 8 : arm == 1 ? 4.08f : 11.92f;
                float y = arm == 0 ? 15.45f : 8.4f;
                rotate(poses, arm == 0 ? Axis.XP : Axis.YP, arm == 2 ? -frame.open : frame.open, x, y, 5.65f);
            }
            model.parts[start + arm].draw(vertices, poses.last(), light, overlay, palette[start + arm],
                    0, 0, normal, position);
            if (frame.open != 0) poses.popPose();
        }
    }

    private static void rotate(PoseStack poses, Axis axis, float angle, float x, float y, float z) {
        poses.translate(x / 16, y / 16, z / 16);
        poses.mulPose(axis.rotationDegrees(angle));
        poses.translate(-x / 16, -y / 16, -z / 16);
    }

    static int[] colours(AnchorMotion.Frame f, int[] out) {
        for (int i = BODY; i < NODE; i++) out[i] = -1;
        float excite = .12f + f.energy * .57f + (.09f + .16f * f.energy) * f.breath;
        for (int i = 0; i < 4; i++) {
            int c = mix(AMETHYST[i], EXCITED[i], excite);
            c = mix(c, EXCITED[i], f.charge);
            out[CRYSTAL + i] = mix(mix(c, LINKED[i], f.success), FAULT[i], f.failure);
        }
        for (int i = 0; i < 3; i++) {
            int active = mix(mix(0xE4B8FF, 0x66E6FF, f.destination), 0xFFD16B, f.amber);
            int lamp = mix(0x43245E, active, f.lamps[i]);
            // The pulse colour must match across all three lamps, even after an amber frame latch.
            lamp = mix(lamp, mix(0x146090, 0x75FFFF, f.success), Math.min(1, 3 * f.success));
            lamp = mix(lamp, mix(0x810A32, 0xFF344C, f.failure), Math.min(1, 3 * f.failure));
            out[LAMP + i] = mix(lamp, 0xFFD06B, f.release);
            out[NODE + i] = signal(mix(0xBC7CFF, 0xFFF1FF, .24f + .64f * f.lamps[i]), f);
        }
        out[SCREEN] = -1;
        for (int i = 0; i < 8; i++) {
            float wave = .5f + .5f * (float) Math.cos(f.flow - i * Math.PI / 4);
            out[RING + i] = signal(mix(0x8537DB, 0xF5D8FF, .23f * f.energy + .76f * wave * wave * wave), f);
        }
        return out;
    }

    private static int signal(int c, AnchorMotion.Frame f) {
        c = mix(c, 0xFFD06B, f.release);
        c = mix(c, 0x5BFFFF, f.success);
        return mix(c, 0xFF273E, f.failure);
    }

    private static int mix(int a, int b, float t) {
        int r = (int) (((a >> 16) & 255) * (1 - t) + ((b >> 16) & 255) * t);
        int g = (int) (((a >> 8) & 255) * (1 - t) + ((b >> 8) & 255) * t);
        int blue = (int) ((a & 255) * (1 - t) + (b & 255) * t);
        return 0xFF000000 | r << 16 | g << 8 | blue;
    }
}

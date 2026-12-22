package com.aeroportal.client.anchor;

import com.aeroportal.AeroPortals;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.block.model.ItemOverrides;
import com.aeroportal.client.compat.YsmGrip;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.texture.MissingTextureAtlasSprite;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.client.resources.model.Material;
import net.minecraft.client.resources.model.ModelResourceLocation;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.RandomSource;
import net.minecraft.world.item.ItemDisplayContext;
import net.neoforged.neoforge.client.event.ModelEvent;
import net.neoforged.neoforge.client.model.BakedModelWrapper;
import org.joml.Vector3f;

/**
 * The original model remains a complete vanilla fallback. During baking, the exporter's
 * tintindex partitions its faces once; no element order or global atlas coordinates are assumed.
 * The model manager owns the whole cache, including sprite UVs, until the next reload.
 */
final class AnchorModel extends BakedModelWrapper<BakedModel> {
    static final ModelResourceLocation ID = ModelResourceLocation.inventory(
            ResourceLocation.fromNamespaceAndPath(AeroPortals.MODID, "portal_connector"));
    static final int BODY = 0, ARM = 1, NODE = 4, CRYSTAL = 7, LAMP = 11, SCREEN = 14, RING = 15;
    static final int COUNT = RING + 8;
    final Mesh[] parts = new Mesh[COUNT];
    private final ItemOverrides heldOverrides;
    final Mesh leftScreen;
    final TextureAtlasSprite icon;
    final float columnWidth, rowHeight;

    static void wrap(ModelEvent.ModifyBakingResult event) {
        BakedModel original = event.getModels().get(ID);
        if (original == null || original.isCustomRenderer()) return;
        List<BakedQuad> quads = original.getQuads(null, null, RandomSource.create(42));
        List<List<BakedQuad>> groups = new ArrayList<>(COUNT);
        for (int i = 0; i < COUNT; i++) groups.add(new ArrayList<>());
        for (BakedQuad quad : quads) {
            int id = quad.isTinted() ? quad.getTintIndex() : BODY;
            if (id < 0 || id >= COUNT || quad.getVertices().length != 32) return;
            groups.get(id).add(quad);
        }
        // Do not try to animate unrelated resource-pack replacements.
        if (groups.get(SCREEN).size() != 1 || groups.stream().anyMatch(List::isEmpty)) return;
        var energy = sprite(event, "anchor_energy");
        var scope = sprite(event, "anchor_scope");
        var icon = sprite(event, "anchor_icon");
        if (missing(energy) || missing(scope) || missing(icon)) return;
        event.getModels().put(ID, new AnchorModel(original, groups, energy, scope, icon));
    }

    private static boolean missing(TextureAtlasSprite sprite) {
        return sprite == null || sprite.contents().name().equals(MissingTextureAtlasSprite.getLocation());
    }

    private static TextureAtlasSprite sprite(ModelEvent.ModifyBakingResult event, String name) {
        return event.getTextureGetter().apply(new Material(TextureAtlas.LOCATION_BLOCKS,
                ResourceLocation.fromNamespaceAndPath(AeroPortals.MODID, "item/" + name)));
    }

    private AnchorModel(BakedModel original, List<List<BakedQuad>> groups,
                        TextureAtlasSprite energy, TextureAtlasSprite scope, TextureAtlasSprite icon) {
        super(original);
        this.icon = icon;
        columnWidth = (scope.getU1() - scope.getU0()) / 16;
        rowHeight = (scope.getV1() - scope.getV0()) / 16;
        for (int i = 0; i < COUNT; i++) {
            parts[i] = new Mesh(groups.get(i), i < NODE ? null : i == SCREEN ? scope : energy, i == SCREEN);
        }
        leftScreen = new Mesh(parts[SCREEN], scope);
        heldOverrides = YsmGrip.overrides(this);
    }

    @Override public ItemOverrides getOverrides() { return heldOverrides; }

    @Override
    public boolean isCustomRenderer() {
        return true;
    }

    @Override
    public BakedModel applyTransform(ItemDisplayContext context, PoseStack poses, boolean left) {
        // The GUI transform is already applied by bake_icon.py to the 64 px inventory sprite.
        if (context != ItemDisplayContext.GUI) originalModel.applyTransform(context, poses, left);
        return this;
    }

    /** Packed once from NeoForge's BLOCK vertex layout. Each face has a normal and four XYZUVs. */
    static final class Mesh {
        private final float[] data;

        /** Viewed across the opposite shoulder, the scope would otherwise be upside down. */
        Mesh(Mesh rightScreen, TextureAtlasSprite scope) {
            data = rightScreen.data.clone();
            float uSum = scope.getU0() + scope.getU(1 / 16f);
            float vSum = scope.getV0() + scope.getV(1 / 16f);
            for (int i = 6; i < data.length; i += 5) {
                data[i] = uSum - data[i];
                data[i + 1] = vSum - data[i + 1];
            }
        }

        Mesh(List<BakedQuad> quads, TextureAtlasSprite target, boolean screen) {
            data = new float[quads.size() * 23];
            int offset = 0;
            for (var quad : quads) {
                int[] vertices = quad.getVertices();
                int n = vertices[7];
                data[offset++] = (byte) n / 127f;
                data[offset++] = (byte) (n >> 8) / 127f;
                data[offset++] = (byte) (n >> 16) / 127f;
                for (int v = 0; v < 32; v += 8) {
                    data[offset++] = Float.intBitsToFloat(vertices[v]);
                    data[offset++] = Float.intBitsToFloat(vertices[v + 1]);
                    data[offset++] = Float.intBitsToFloat(vertices[v + 2]);
                    float u = Float.intBitsToFloat(vertices[v + 4]);
                    float t = Float.intBitsToFloat(vertices[v + 5]);
                    if (target != null) {
                        u = quad.getSprite().getUOffset(u);
                        t = quad.getSprite().getVOffset(t);
                        if (screen) {
                            // Preserve the panel's UV orientation; sample inside the first 32x16 tile.
                            u = (u < .875f ? .5f : 31.5f) / 512f;
                            t = (t < .5625f ? .5f : 15.5f) / 256f;
                        }
                        u = target.getU(u);
                        t = target.getV(t);
                    }
                    data[offset++] = u;
                    data[offset++] = t;
                }
            }
        }

        void draw(VertexConsumer consumer, PoseStack.Pose pose, int light, int overlay, int argb,
                  float du, float dv, Vector3f normal, Vector3f pos) {
            int i = 0;
            while (i < data.length) {
                pose.transformNormal(data[i++], data[i++], data[i++], normal);
                for (int vertex = 0; vertex < 4; vertex++) {
                    pose.pose().transformPosition(data[i++], data[i++], data[i++], pos);
                    consumer.addVertex(pos.x, pos.y, pos.z, argb, data[i++] + du, data[i++] + dv,
                            overlay, light, normal.x, normal.y, normal.z);
                }
            }
        }
    }
}

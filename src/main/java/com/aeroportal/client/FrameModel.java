package com.aeroportal.client;

import com.aeroportal.AeroPortals;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.client.resources.model.ModelResourceLocation;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ModelEvent;
import net.neoforged.neoforge.client.model.BakedModelWrapper;
import net.neoforged.neoforge.client.model.data.ModelData;
import net.neoforged.neoforge.client.model.data.ModelProperty;

import java.util.List;

/** Project a six-neighbour mask onto the UV basis of each visible face. */
@EventBusSubscriber(modid = AeroPortals.MODID, value = Dist.CLIENT)
public final class FrameModel extends BakedModelWrapper<BakedModel> {
    private static final Direction[] DIRECTIONS = Direction.values();
    private static final ModelProperty<Integer> MASK = new ModelProperty<>();
    private static final ModelData[] DATA = new ModelData[64];
    // down, up, north, south, west, east. Each row lists top, right, bottom, left.
    private static final int[][] BASIS = {
            {3,5,2,4}, {2,5,3,4}, {1,4,0,5}, {1,5,0,4}, {1,3,0,2}, {1,2,0,3}
    };
    static {
        for (int i = 0; i < DATA.length; i++) DATA[i] = ModelData.builder().with(MASK, i).build();
    }

    private final BakedModel[] tiles;

    private FrameModel(BakedModel[] tiles) {
        super(tiles[0]);
        this.tiles = tiles;
    }

    private static ModelResourceLocation tile(int i) {
        return new ModelResourceLocation(ResourceLocation.fromNamespaceAndPath(AeroPortals.MODID,
                "block/frame_" + i), ModelResourceLocation.STANDALONE_VARIANT);
    }

    @SubscribeEvent
    public static void register(ModelEvent.RegisterAdditional event) {
        for (int i = 1; i < 16; i++) event.register(tile(i));
    }

    @SubscribeEvent
    public static void bake(ModelEvent.ModifyBakingResult event) {
        var id = new ModelResourceLocation(ResourceLocation.fromNamespaceAndPath(AeroPortals.MODID, "portal_frame"), "");
        var models = event.getModels();
        if (!models.containsKey(id)) return;
        BakedModel[] tiles = new BakedModel[16];
        tiles[0] = models.get(id);
        for (int i = 1; i < 16; i++) tiles[i] = models.get(tile(i));
        models.put(id, new FrameModel(tiles));
    }

    @Override
    public ModelData getModelData(BlockAndTintGetter level, BlockPos pos, BlockState state, ModelData data) {
        int mask = 0;
        var cursor = new BlockPos.MutableBlockPos();
        for (var d : DIRECTIONS) {
            if (level.getBlockState(cursor.setWithOffset(pos, d)).is(state.getBlock())) mask |= 1 << d.ordinal();
        }
        return DATA[mask];
    }

    static int project(int mask, int face) {
        int result = 0;
        for (int i = 0; i < 4; i++) result |= ((mask >> BASIS[face][i]) & 1) << i;
        return result;
    }

    @Override
    public List<BakedQuad> getQuads(BlockState state, Direction side, RandomSource random,
                                    ModelData data, RenderType type) {
        if (side == null) return List.of();
        Integer mask = data.get(MASK);
        if (mask == null) return originalModel.getQuads(state, side, random);
        if ((mask & (1 << side.ordinal())) != 0) return List.of();
        return tiles[project(mask, side.ordinal())].getQuads(state, side, random);
    }
}

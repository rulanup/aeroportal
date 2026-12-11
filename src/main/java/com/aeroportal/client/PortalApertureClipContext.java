package com.aeroportal.client;

import com.aeroportal.mixin.client.RenderChunkRegionAccessor;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.client.renderer.chunk.RenderChunkRegion;

/** Worker-thread context for the section and model quad currently being compiled. */
public final class PortalApertureClipContext {

    public record Target(PortalApertureClipMath.Plane plane, BlockPos sectionOrigin) {
    }

    private record Section(ResourceKey<Level> dimension, BlockPos origin) {
    }

    private static final ThreadLocal<Section> SECTION = new ThreadLocal<>();
    private static final ThreadLocal<Target> TARGET = new ThreadLocal<>();
    private static final ThreadLocal<PortalApertureVertexConsumer> CONSUMER = new ThreadLocal<>();

    private PortalApertureClipContext() {
    }

    public static void beginSection(SectionPos sectionPos, RenderChunkRegion region) {
        endBlock();
        Level level = ((RenderChunkRegionAccessor) region).aeroportal$getLevel();
        SECTION.set(new Section(level.dimension(), sectionPos.origin().immutable()));
    }

    public static void endSection() {
        endBlock();
        SECTION.remove();
    }

    public static boolean shouldClipBakedModel(boolean hasBlockEntity) {
        // Baked section meshes are shared by the main world and portal passes; clipping them would
        // also remove geometry in the main world. Dynamic block entities are culled per pass instead.
        return !hasBlockEntity;
    }

    public static void beginBlock(BlockPos position, boolean dynamicBlockEntity) {
        endBlock();
        if (!shouldClipBakedModel(dynamicBlockEntity)) {
            return;
        }
        Section section = SECTION.get();
        if (section == null) {
            return;
        }
        PortalApertureClipMath.Plane plane = ClientPortalApertureClip.planeAt(
                section.dimension(), position);
        if (plane != null) {
            TARGET.set(new Target(plane, section.origin()));
        }
    }

    public static Target currentTarget() {
        return TARGET.get();
    }

    public static void setConsumer(PortalApertureVertexConsumer consumer) {
        CONSUMER.set(consumer);
    }

    public static void endBlock() {
        PortalApertureVertexConsumer consumer = CONSUMER.get();
        if (consumer != null) {
            consumer.finish();
            CONSUMER.remove();
        }
        TARGET.remove();
    }
}

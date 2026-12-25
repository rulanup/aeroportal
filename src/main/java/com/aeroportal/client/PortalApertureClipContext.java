package com.aeroportal.client;

import com.aeroportal.mixin.client.RenderChunkRegionAccessor;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.client.renderer.chunk.RenderChunkRegion;
import java.util.List;

/**
 * Worker-thread context for the section and model quads currently being compiled.
 *
 * <p>块级状态放在每线程 {@link SectionContext#stack} 栈中，按 BlockPos 配对弹出：
 * 正常返回的块在 {@link #endBlock(BlockPos)} 中 finish 对应 consumer；异常中断遗留的未闭合帧
 * 在下一次 {@code beginBlock} 或 {@code endSection} 中只 {@code discard()} 不发射，防止残块写入后续缓冲。
 */
public final class PortalApertureClipContext {

    public record Target(PortalApertureClipMath.Plane plane, BlockPos sectionOrigin) {
    }

    private static final class BlockFrame {
        final BlockPos position;
        final Target target;
        PortalApertureVertexConsumer consumer;

        BlockFrame(BlockPos position, Target target) {
            this.position = position;
            this.target = target;
        }
    }

    private static final class SectionContext {
        final ResourceKey<Level> dimension;
        final BlockPos origin;
        final boolean active;
        List<BlockFrame> stack;

        SectionContext(ResourceKey<Level> dimension, BlockPos origin, boolean active) {
            this.dimension = dimension;
            this.origin = origin;
            this.active = active;
        }

        List<BlockFrame> stack() {
            if (stack == null) stack = new java.util.ArrayList<>();
            return stack;
        }
    }

    private static final ThreadLocal<SectionContext> SECTION = new ThreadLocal<>();

    private PortalApertureClipContext() {
    }

    public static void beginSection(SectionPos sectionPos, RenderChunkRegion region) {
        // 任何上次异常退出留下的未闭合块只丢弃、不 finish（不可把半个块的残余顶点写进新 section 的缓冲）。
        SectionContext previous = SECTION.get();
        if (previous != null) {
            discardAll(previous.stack);
        }
        Level level = ((RenderChunkRegionAccessor) region).aeroportal$getLevel();
        boolean active = ClientPortalApertureClip.hasApertures();
        if (!active) {
            // 无裁剪面整段短路：不保留 active SectionContext，beginBlock/currentTarget 单次 null 判断即返回。
            SECTION.remove();
            return;
        }
        SECTION.set(new SectionContext(level.dimension(), sectionPos.origin().immutable(), true));
    }

    public static void endSection() {
        SectionContext previous = SECTION.get();
        if (previous != null) {
            discardAll(previous.stack);
        }
        SECTION.remove();
    }

    public static boolean shouldClipBakedModel(boolean hasBlockEntity) {
        // Baked section meshes are shared by the main world and portal passes; clipping them would
        // also remove geometry in the main world. Dynamic block entities are culled per pass instead.
        return !hasBlockEntity;
    }

    public static void beginBlock(BlockPos position, boolean dynamicBlockEntity) {
        SectionContext section = SECTION.get();
        if (section == null || !section.active) {
            return;
        }
        List<BlockFrame> stack = section.stack;
        if (stack != null && !stack.isEmpty()) {
            // 上一次块异常退出未走到 RETURN：其 consumer 内可能只有残顶点，丢弃而不 finish。
            discardAll(stack);
        }
        if (!shouldClipBakedModel(dynamicBlockEntity)) {
            return;
        }
        PortalApertureClipMath.Plane plane = ClientPortalApertureClip.planeAt(
                section.dimension, position);
        if (plane != null) {
            section.stack().add(new BlockFrame(position, new Target(plane, section.origin)));
        }
    }

    public static Target currentTarget() {
        SectionContext section = SECTION.get();
        if (section == null || !section.active || section.stack == null || section.stack.isEmpty()) {
            return null;
        }
        return section.stack.get(section.stack.size() - 1).target;
    }

    public static void setConsumer(PortalApertureVertexConsumer consumer) {
        SectionContext section = SECTION.get();
        if (section == null || !section.active || section.stack == null || section.stack.isEmpty()) {
            return;
        }
        section.stack.get(section.stack.size() - 1).consumer = consumer;
    }

    /** 正常返回路径按 position 弹出对应块帧并完成其 consumer；上方未闭合的异常残留帧只丢弃。 */
    public static void endBlock(BlockPos position) {
        SectionContext section = SECTION.get();
        if (section == null || section.stack == null || section.stack.isEmpty()) {
            return;
        }
        List<BlockFrame> stack = section.stack;
        int match = -1;
        for (int i = stack.size() - 1; i >= 0; i--) {
            if (stack.get(i).position.equals(position)) {
                match = i;
                break;
            }
        }
        if (match < 0) {
            return;
        }
        for (int i = stack.size() - 1; i >= match; i--) {
            BlockFrame frame = stack.get(i);
            if (frame.consumer != null) {
                if (i == match) frame.consumer.finish();
                else frame.consumer.discard();
            }
        }
        stack.subList(match, stack.size()).clear();
    }

    /** 兼容无参入口：完成并弹出栈顶帧。 */
    public static void endBlock() {
        SectionContext section = SECTION.get();
        if (section == null || section.stack == null || section.stack.isEmpty()) {
            return;
        }
        List<BlockFrame> stack = section.stack;
        BlockFrame frame = stack.remove(stack.size() - 1);
        if (frame.consumer != null) {
            frame.consumer.finish();
        }
    }

    private static void discardAll(List<BlockFrame> stack) {
        if (stack == null || stack.isEmpty()) {
            return;
        }
        for (int i = stack.size() - 1; i >= 0; i--) {
            PortalApertureVertexConsumer consumer = stack.get(i).consumer;
            if (consumer != null) {
                consumer.discard();
            }
        }
        stack.clear();
    }
}

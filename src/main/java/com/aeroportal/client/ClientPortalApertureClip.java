package com.aeroportal.client;

import com.aeroportal.AeroPortals;
import com.aeroportal.portal.PortalFrameProvider;
import com.aeroportal.portal.PortalLink;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.event.level.LevelEvent;
import org.joml.Vector3d;

/** Client-owned aperture planes shared by section compilation and optional dynamic render hooks. */
@EventBusSubscriber(modid = AeroPortals.MODID, value = Dist.CLIENT)
public final class ClientPortalApertureClip {

    private static final PortalApertureClipMath.BuildResult EMPTY =
            new PortalApertureClipMath.BuildResult(Map.of(), Set.of());

    private record Snapshot(ResourceKey<Level> dimension, PortalApertureClipMath.BuildResult geometry) {
        private static final Snapshot EMPTY = new Snapshot(null, ClientPortalApertureClip.EMPTY);
    }

    /** Published as one value so dimensions and their immutable geometry cannot get out of sync. */
    private static volatile Snapshot snapshot = Snapshot.EMPTY;

    private ClientPortalApertureClip() {
    }

    @SubscribeEvent
    public static void onClientTick(ClientTickEvent.Post event) {
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft.level == null) {
            clear();
            return;
        }
        refresh(minecraft, minecraft.level);
    }

    /** Applies link-list changes immediately; the client tick refresh also tracks moving frames. */
    public static void refreshCurrentLevel() {
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft.level == null) {
            clear();
            return;
        }
        refresh(minecraft, minecraft.level);
    }

    @SubscribeEvent
    public static void onLevelUnload(LevelEvent.Unload event) {
        if (event.getLevel().isClientSide()) {
            clear();
        }
    }

    /** Refreshes endpoint geometry on the client thread and dirties sections affected by the diff. */
    public static void refresh(Minecraft minecraft, Level level) {
        if (minecraft == null || level == null || !level.isClientSide) {
            clear();
            return;
        }

        PortalFrameProvider frames = PortalRenderHook.frameProvider();
        PortalApertureClipMath.BuildResult nextGeometry = PortalApertureClipMath.build(
                ClientPortalCache.links(), level.dimension(), frames);
        Snapshot previous = snapshot;
        // 快照内容未变化（99% 的 client tick）：直接复用旧 snapshot，不做 diff 集合分配也不触发任何 section 重建。
        if (Objects.equals(previous.dimension(), level.dimension())
                && previous.geometry().equals(nextGeometry)) {
            return;
        }
        Snapshot next = new Snapshot(level.dimension(), nextGeometry);
        Set<BlockPos> changed = changedPositions(previous.geometry(), nextGeometry);
        snapshot = next;
        markSectionsDirty(minecraft, level, changed);
    }

    /** The chunk compiler reads only this immutable snapshot; it never resolves moving frame poses. */
    public static PortalApertureClipMath.Plane planeAt(ResourceKey<Level> dimension, BlockPos position) {
        Snapshot current = snapshot;
        if (dimension == null || !dimension.equals(current.dimension()) || position == null) {
            return null;
        }
        return current.geometry().planeAt(position);
    }

    /** Fast guard for optional renderers that only need work when this level has centered apertures. */
    public static boolean hasApertures() {
        return !snapshot.geometry().planes().isEmpty();
    }

    /** Positive-kept shaft geometry in the current pass, including opposed half-spaces at the seam. */
    public static PortalApertureClipMath.ShaftClip shaftClip(ResourceKey<Level> dimension, BlockPos position) {
        if (dimension == null || position == null) {
            return null;
        }
        return PortalApertureClipMath.shaftClip(
                PortalRenderContext.current(), planeAt(dimension, position), position);
    }

    /** Renderer bridge used by the optional Create/Flywheel source set. */
    public static boolean shouldRenderDynamic(Level level, BlockPos position, Vec3 cameraPosition) {
        if (level == null || position == null || cameraPosition == null || !level.isClientSide) {
            return true;
        }
        PortalRenderContext.Layer pass = PortalRenderContext.current();
        return PortalApertureClipMath.shouldRenderDynamicInPortalPass(
                pass != null, pass != null && pass.sameDimension(),
                pass == null ? null : pass.destination(), position,
                new Vector3d(cameraPosition.x, cameraPosition.y, cameraPosition.z));
    }

    /** Cells whose baked geometry may differ between two immutable snapshots. */
    public static Set<BlockPos> changedPositions(PortalApertureClipMath.BuildResult previous,
                                                 PortalApertureClipMath.BuildResult next) {
        if (previous == next || (previous.planes().equals(next.planes())
                && previous.ambiguousPositions().equals(next.ambiguousPositions()))) {
            return Set.of();
        }
        Set<BlockPos> candidates = new HashSet<>(previous.planes().keySet());
        candidates.addAll(previous.ambiguousPositions());
        candidates.addAll(next.planes().keySet());
        candidates.addAll(next.ambiguousPositions());

        Set<BlockPos> changed = new HashSet<>();
        for (BlockPos position : candidates) {
            if (!Objects.equals(previous.planeAt(position), next.planeAt(position))) {
                changed.add(position);
            }
        }
        return Set.copyOf(changed);
    }

    private static void markSectionsDirty(Minecraft minecraft, Level level, Set<BlockPos> positions) {
        if (positions.isEmpty() || minecraft.level != level || minecraft.levelRenderer == null) {
            return;
        }
        Set<SectionPos> sections = new HashSet<>();
        for (BlockPos position : positions) {
            sections.add(SectionPos.of(position));
        }
        for (SectionPos section : sections) {
            minecraft.levelRenderer.setSectionDirty(section.x(), section.y(), section.z());
        }
    }

    private static void clear() {
        snapshot = Snapshot.EMPTY;
    }
}

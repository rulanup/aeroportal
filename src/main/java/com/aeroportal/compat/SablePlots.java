package com.aeroportal.compat;

import dev.ryanhcode.sable.companion.SableCompanion;
import dev.ryanhcode.sable.companion.SubLevelAccess;
import dev.ryanhcode.sable.companion.math.BoundingBox3d;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Collection;
import java.util.UUID;
import java.util.function.BiConsumer;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.joml.Vector3d;

/** Companion exposes poses and world bounds but no enumeration of allocated plot chunks. */
public final class SablePlots {
    private SablePlots() {}
    public interface Revision { long aeroportal$plotRevision(); }
    public record Source(LevelChunkSection section, long revision) {
        public int[] snapshot() {
            int[] data = new int[4096];
            for (int i = 0; i < data.length; i++)
                data[i] = Block.getId(section.getBlockState(i & 15, i >> 8, (i >> 4) & 15));
            return data;
        }
    }

    /**
     * 预解析的 MethodHandle（统一转成 (Object)Object 签名后调用点 invokeExact 零装箱/零 Object[] varargs 分配），
     * 替代高频 visit/tracked 中每次反射 Method.invoke 产生的空参数数组。
     */
    private record Access(MethodHandle plot, MethodHandle holders, MethodHandle chunk, MethodHandle tracking) {}

    private static final Access ACCESS = resolve();

    private static Access resolve() {
        if (!SableCompat.isAvailable()) return null;
        try {
            String base = "dev.ryanhcode.sable.sublevel.";
            var loader = SablePlots.class.getClassLoader();
            var plot = Class.forName(base + "SubLevel", false, loader).getMethod("getPlot");
            var lookup = MethodHandles.lookup();
            MethodType objToObj = MethodType.methodType(Object.class, Object.class);
            MethodHandle plotHandle = lookup.unreflect(plot).asType(objToObj);
            MethodHandle holdersHandle = lookup.unreflect(plot.getReturnType().getMethod("getLoadedChunks"))
                    .asType(objToObj);
            MethodHandle chunkHandle = lookup.unreflect(
                    Class.forName(base + "plot.PlotChunkHolder", false, loader).getMethod("getChunk"))
                    .asType(objToObj);
            MethodHandle trackingHandle = lookup.unreflect(
                    Class.forName(base + "ServerSubLevel", false, loader).getMethod("getTrackingPlayers"))
                    .asType(objToObj);
            return new Access(plotHandle, holdersHandle, chunkHandle, trackingHandle);
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            com.aeroportal.AeroPortals.LOGGER.warn("Sable plot access unavailable", e);
            return null;
        }
    }

    public static boolean available() { return ACCESS != null; }

    /**
     * Sable 2.0.1 addresses a removal by plot coordinates only. On the next tracking tick it
     * looks up departed players globally, after their clients have already switched worlds.
     * Remove only this observer from the previous level before that lookup. Native tracking
     * still owns every same-level removal, and the new level builds its own tracking set.
     */
    public static void leaveDimension(ServerLevel previous, UUID player) {
        if (previous == null || !available()) return;
        var sable = net.neoforged.fml.ModList.get().getModContainerById("sable");
        if (sable.isEmpty() || !"2.0.1".equals(sable.get().getModInfo().getVersion().toString())) return;
        try {
            for (var ship : SableCompanion.INSTANCE.getAllIntersecting(previous, SableCompat.FULL_SCAN_BOX)) {
                Object collection = (Object) ACCESS.tracking.invokeExact((Object) ship);
                if (collection instanceof Collection<?> c) {
                    ((Collection<?>) c).remove(player);
                }
            }
        } catch (Throwable e) {
            com.aeroportal.AeroPortals.LOGGER.warn("Could not release previous Sable tracking in {}", previous.dimension(), e);
        }
    }

    public static Iterable<? extends SubLevelAccess> near(Level level, Vector3d p, double radius) {
        return SableCompanion.INSTANCE.getAllIntersecting(level,
                new BoundingBox3d(p.x-radius, p.y-radius, p.z-radius, p.x+radius, p.y+radius, p.z+radius));
    }

    public static boolean tracked(SubLevelAccess ship, java.util.UUID player) {
        if (!available() || ship == null) return false;
        try {
            Object collection = (Object) ACCESS.tracking.invokeExact((Object) ship);
            return collection instanceof Collection<?> c && c.contains(player);
        } catch (Throwable t) {
            return false;
        }
    }

    public static void visit(SubLevelAccess ship, BiConsumer<SectionPos, Source> visitor,
                             java.util.function.Consumer<net.minecraft.world.level.block.entity.BlockEntity> machines) {
        if (!available() || ship == null) return;
        try {
            Object plotObj = (Object) ACCESS.plot.invokeExact((Object) ship);
            Object holdersObj = (Object) ACCESS.holders.invokeExact(plotObj);
            if (!(holdersObj instanceof Collection<?> holders)) return;
            for (Object holder : holders) {
                Object chunkObj = (Object) ACCESS.chunk.invokeExact(holder);
                if (!(chunkObj instanceof LevelChunk chunk)) continue;
                if (machines != null) chunk.getBlockEntities().values().forEach(machines);
                var sections = chunk.getSections();
                long revision = ((Revision) chunk).aeroportal$plotRevision();
                for (int i = 0; i < sections.length; i++) {
                    if (sections[i].hasOnlyAir()) continue;
                    visitor.accept(SectionPos.of(chunk.getPos(), chunk.getSectionYFromSectionIndex(i)),
                            new Source(sections[i], revision));
                }
            }
        } catch (Throwable e) {
            if (e instanceof RuntimeException re) throw re;
            if (e instanceof Error err) throw err;
            throw new IllegalStateException("Sable plot read failed", e);
        }
    }
}

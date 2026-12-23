package com.aeroportal.compat.create.bridge;

import com.aeroportal.compat.create.PortalRailLayout.RailPosition;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HashMap;
import java.util.Map;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.saveddata.SavedData;

/** Keeps affected rail positions available for a remote unlink, including after a restart. */
final class RailPortalSavedData extends SavedData {
    record Binding(UUID pairId, RailPosition first, RailPosition second) {
        Binding {
            int order = first.dimension().location().compareTo(second.dimension().location());
            if (order > 0 || (order == 0 && first.pos().compareTo(second.pos()) > 0)) {
                RailPosition swap = first;
                first = second;
                second = swap;
            }
        }
    }

    private static final Factory<RailPortalSavedData> FACTORY =
            new Factory<>(RailPortalSavedData::new, RailPortalSavedData::load);
    private final Set<Binding> entries = new HashSet<>();
    private final Map<RailPosition, CompoundTag> curves = new HashMap<>();

    void saveCurve(CurveRoute route) {
        var entry = new CompoundTag();
        entry.put("Link", route.link().toTag());
        entry.put("Curve", route.original().write(BlockPos.ZERO));
        entry.put("Source", writeRail(route.start()));
        curves.put(route.start(), entry);
        setDirty();
    }

    void forgetCurve(CurveRoute route) {
        if (curves.remove(route.start()) != null) {
            setDirty();
        }
    }

    List<CompoundTag> curves() {
        return List.copyOf(curves.values());
    }

    static RailPortalSavedData get(MinecraftServer server) {
        return server.overworld().getDataStorage().computeIfAbsent(FACTORY, "aeroportal_rail_bindings");
    }

    List<Binding> bindings() {
        return new ArrayList<>(entries);
    }

    void add(Binding binding) {
        if (entries.add(binding)) {
            setDirty();
        }
    }

    void remove(UUID pairId, RailPosition rail) {
        if (entries.removeIf(binding -> binding.pairId().equals(pairId)
                && (binding.first().equals(rail) || binding.second().equals(rail)))) {
            setDirty();
        }
    }

    @Override
    public CompoundTag save(CompoundTag tag, HolderLookup.Provider registries) {
        ListTag bindings = new ListTag();
        for (Binding binding : entries) {
            CompoundTag entry = new CompoundTag();
            entry.putUUID("pair", binding.pairId());
            entry.put("a", writeRail(binding.first()));
            entry.put("b", writeRail(binding.second()));
            bindings.add(entry);
        }
        tag.put("bindings", bindings);
        var savedCurves = new ListTag();
        savedCurves.addAll(curves.values());
        tag.put("portalCurves", savedCurves);
        return tag;
    }

    private static RailPortalSavedData load(CompoundTag tag, HolderLookup.Provider registries) {
        RailPortalSavedData data = new RailPortalSavedData();
        ListTag bindings = tag.getList("bindings", Tag.TAG_COMPOUND);
        for (int i = 0; i < bindings.size(); i++) {
            CompoundTag entry = bindings.getCompound(i);
            RailPosition a = readRail(entry.getCompound("a"));
            RailPosition b = readRail(entry.getCompound("b"));
            if (entry.hasUUID("pair") && a != null && b != null && !a.equals(b)) {
                data.entries.add(new Binding(entry.getUUID("pair"), a, b));
            }
        }
        for (Tag t : tag.getList("portalCurves", Tag.TAG_COMPOUND)) {
            var entry = (CompoundTag) t;
            var source = readRail(entry.getCompound("Source"));
            if (source != null) {
                data.curves.put(source, entry);
            }
        }
        return data;
    }

    private static CompoundTag writeRail(RailPosition rail) {
        CompoundTag out = new CompoundTag();
        out.putString("dimension", rail.dimension().location().toString());
        out.putLong("pos", rail.pos().asLong());
        return out;
    }

    private static RailPosition readRail(CompoundTag tag) {
        ResourceLocation dimension = ResourceLocation.tryParse(tag.getString("dimension"));
        return dimension == null || !tag.contains("pos", Tag.TAG_LONG) ? null
                : new RailPosition(ResourceKey.create(Registries.DIMENSION, dimension), BlockPos.of(tag.getLong("pos")));
    }
}

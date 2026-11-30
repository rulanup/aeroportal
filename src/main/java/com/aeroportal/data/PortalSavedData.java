package com.aeroportal.data;

import com.aeroportal.portal.PortalLink;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.level.saveddata.SavedData;

/** 存档里的门对表。 */
public final class PortalSavedData extends SavedData {

    public static final String NAME = "aeroportal_links";

    private final Map<UUID, PortalLink> links = new LinkedHashMap<>();

    public static SavedData.Factory<PortalSavedData> factory() {
        return new SavedData.Factory<>(PortalSavedData::new, PortalSavedData::load);
    }

    public static PortalSavedData load(CompoundTag tag, HolderLookup.Provider provider) {
        PortalSavedData data = new PortalSavedData();
        ListTag list = tag.getList("links", Tag.TAG_COMPOUND);
        for (int i = 0; i < list.size(); i++) {
            PortalLink link = PortalLink.fromTag(list.getCompound(i));
            data.links.put(link.id(), link);
        }
        return data;
    }

    @Override
    public CompoundTag save(CompoundTag tag, HolderLookup.Provider provider) {
        ListTag list = new ListTag();
        for (PortalLink link : links.values()) {
            list.add(link.toTag());
        }
        tag.put("links", list);
        return tag;
    }

    public Map<UUID, PortalLink> links() {
        return Collections.unmodifiableMap(links);
    }

    public void put(PortalLink link) {
        links.put(link.id(), link);
        setDirty();
    }

    public boolean remove(UUID id) {
        if (links.remove(id) != null) {
            setDirty();
            return true;
        }
        return false;
    }
}

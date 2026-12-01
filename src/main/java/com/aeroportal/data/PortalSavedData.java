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
        int skipped = 0;
        for (int i = 0; i < list.size(); i++) {
            // 单条损坏不能拖垮整表：读档路径没有别的补救机会，
            // 一条坏记录抛异常就等于玩家的所有门一起消失（缺 id 会 NPE、id 长度错会 IAE）。
            try {
                PortalLink link = PortalLink.fromTag(list.getCompound(i));
                data.links.put(link.id(), link);
            } catch (RuntimeException broken) {
                skipped++;
                com.aeroportal.AeroPortals.LOGGER.warn(
                        "skipping unreadable portal link entry #{}: {}", i, broken.toString());
            }
        }
        if (skipped > 0) {
            com.aeroportal.AeroPortals.LOGGER.warn(
                    "{} portal link entries were unreadable and skipped", skipped);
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

    /** 按 {@code pairId} 成对移除同属一组双向门的所有 Link；返回实际移除条数。 */
    public int removeByPairId(UUID pairId) {
        if (pairId == null) {
            return 0;
        }
        int removed = 0;
        var iterator = links.values().iterator();
        while (iterator.hasNext()) {
            if (pairId.equals(iterator.next().pairId())) {
                iterator.remove();
                removed++;
            }
        }
        if (removed > 0) {
            setDirty();
        }
        return removed;
    }

    /** 根据任意一端 Link ID（或直接使用 {@code pairId}）成对移除整组双向门。 */
    public int removePairByLinkOrPairId(UUID id) {
        if (id == null) {
            return 0;
        }
        PortalLink target = links.get(id);
        UUID pairId = target != null ? target.pairId() : id;
        return removeByPairId(pairId);
    }
}
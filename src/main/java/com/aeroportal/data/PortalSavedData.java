package com.aeroportal.data;

import com.aeroportal.manager.PortalNames;
import com.aeroportal.portal.PortalLink;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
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

    private static final SavedData.Factory<PortalSavedData> FACTORY =
            new SavedData.Factory<>(PortalSavedData::new, PortalSavedData::load);

    private final Map<UUID, PortalLink> links = new LinkedHashMap<>();
    // links 只在原地增删、实例不替换引用：缓存不可变视图后每次读取零包装分配，且实时反映全部修改。
    private final Map<UUID, PortalLink> unmodifiableLinks = Collections.unmodifiableMap(links);
    private final java.util.Collection<PortalLink> linkValuesView = unmodifiableLinks.values();
    private final Map<UUID, UUID> owners = new LinkedHashMap<>();
    // Keep private labels out of PortalLink, whose geometry is broadcast to all renderers.
    private final Map<UUID, String> names = new LinkedHashMap<>();

    public static SavedData.Factory<PortalSavedData> factory() {
        return FACTORY;
    }

    public static PortalSavedData load(CompoundTag tag, HolderLookup.Provider provider) {
        PortalSavedData data = new PortalSavedData();
        ListTag list = tag.getList("links", Tag.TAG_COMPOUND);
        int skipped = 0;
        for (int i = 0; i < list.size(); i++) {
            // 单条损坏不能拖垮整表：读档路径没有别的补救机会，
            // 一条坏记录抛异常就等于玩家的所有门一起消失（缺 id 会 NPE、id 长度错会 IAE）。
            try {
                CompoundTag entry = list.getCompound(i);
                PortalLink link = PortalLink.fromTag(entry);
                data.links.put(link.id(), link);
                if (entry.hasUUID("anchorOwner")) data.owners.put(link.id(), entry.getUUID("anchorOwner"));
                else data.owners.remove(link.id());
                String name = entry.getString("portalName");
                if (PortalNames.valid(name)) data.names.put(link.id(), name);
                else data.names.remove(link.id());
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
            CompoundTag entry = link.toTag();
            UUID owner = owners.get(link.id());
            if (owner != null) entry.putUUID("anchorOwner", owner);
            String name = names.get(link.id());
            if (name != null) entry.putString("portalName", name);
            list.add(entry);
        }
        tag.put("links", list);
        return tag;
    }

    public Map<UUID, PortalLink> links() {
        return unmodifiableLinks;
    }

    /** 只读实时 values 视图（与 {@code links().values()} 同一内容，缓存一次避免热路径重复建包装）。 */
    public java.util.Collection<PortalLink> linkValues() {
        return linkValuesView;
    }

    public boolean isEmpty() {
        return links.isEmpty();
    }

    public int size() {
        return links.size();
    }

    /** A null owner denotes an operator-only legacy link. */
    public record OwnedLink(PortalLink link, UUID owner, String name) {
        public OwnedLink(PortalLink link, UUID owner) { this(link, owner, ""); }
    }

    public OwnedLink snapshot(PortalLink link) {
        return new OwnedLink(link, owners.get(link.id()), name(link.id()));
    }

    public String name(UUID id) {
        return names.getOrDefault(id, "");
    }

    /** The server checks editable() for the requesting player before calling this. */
    public boolean rename(UUID id, String name) {
        if (!links.containsKey(id) || !PortalNames.valid(name)) return false;
        if (name.equals(names.get(id))) return true;
        names.put(id, name);
        setDirty();
        return true;
    }

    /** Validate the entire undo batch before installing any links or their private metadata. */
    public boolean restore(List<OwnedLink> batch) {
        if (batch.isEmpty()) return false;
        var ids = new HashSet<UUID>();
        for (var entry : batch) {
            UUID id = entry.link().id();
            if (!ids.add(id) || links.containsKey(id)) return false;
            if (!"".equals(entry.name()) && !PortalNames.valid(entry.name())) return false;
        }
        for (var entry : batch) {
            UUID id = entry.link().id();
            links.put(id, entry.link());
            if (entry.owner() != null) owners.put(id, entry.owner());
            if (!entry.name().isEmpty()) names.put(id, entry.name());
        }
        setDirty();
        return true;
    }

    public void put(PortalLink link) {
        links.put(link.id(), link);
        setDirty();
    }

    public boolean remove(UUID id) {
        if (links.remove(id) != null) {
            owners.remove(id);
            names.remove(id);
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
            PortalLink entry = iterator.next();
            if (pairId.equals(entry.pairId())) {
                owners.remove(entry.id());
                names.remove(entry.id());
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

    /** Called by the level-2 operator command. Never replace even one existing owner. */
    public int assignUnowned(UUID linkId, UUID player) {
        PortalLink selected = links.get(linkId);
        if (selected == null || player == null) return 0;
        var group = links.values().stream()
                .filter(link -> selected.pairId().equals(link.pairId())).toList();
        if (group.stream().anyMatch(link -> owners.containsKey(link.id()))) return 0;
        for (var link : group) owners.put(link.id(), player);
        setDirty();
        return group.size();
    }

    public void setOwner(UUID id, UUID owner) {
        if (!links.containsKey(id) || owner == null) return;
        owners.put(id, owner);
        setDirty();
    }

    /** Existing saves have no ownership information. Only operators may edit those portals. */
    public boolean editable(UUID id, UUID player, boolean operator) {
        return links.containsKey(id) && (operator || (player != null && player.equals(owners.get(id))));
    }
}

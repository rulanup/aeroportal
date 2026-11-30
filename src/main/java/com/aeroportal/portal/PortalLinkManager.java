package com.aeroportal.portal;

import com.aeroportal.data.PortalSavedData;
import java.util.Collection;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.Level;

/** 服务端的门对索引；真正的存储在 {@link PortalSavedData}。 */
public final class PortalLinkManager {

    private final MinecraftServer server;
    private final PortalFrameProvider frameProvider;

    public PortalLinkManager(MinecraftServer server, PortalFrameProvider frameProvider) {
        this.server = server;
        this.frameProvider = frameProvider;
    }

    public PortalFrameProvider frameProvider() {
        return frameProvider;
    }

    public PortalSavedData data() {
        return server.overworld().getDataStorage()
                .computeIfAbsent(PortalSavedData.factory(), PortalSavedData.NAME);
    }

    public Collection<PortalLink> all() {
        return data().links().values();
    }

    public Optional<PortalLink> get(UUID id) {
        return Optional.ofNullable(data().links().get(id));
    }

    public PortalLink create(PortalEndpoint a, PortalEndpoint b,
                             ResourceKey<Level> dimA, ResourceKey<Level> dimB) {
        PortalLink link = new PortalLink(UUID.randomUUID(), a, b, dimA, dimB);
        data().put(link);
        return link;
    }

    public boolean remove(UUID id) {
        return data().remove(id);
    }
}

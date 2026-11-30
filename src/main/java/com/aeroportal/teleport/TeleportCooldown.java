package com.aeroportal.teleport;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** 纯逻辑的过门冷却：同一实体在冷却期内不重复触发，防止贴面乒乓。 */
public final class TeleportCooldown {

    private final int cooldownTicks;
    private final Map<UUID, Long> lastTeleport = new HashMap<>();

    public TeleportCooldown(int cooldownTicks) {
        if (cooldownTicks < 0) {
            throw new IllegalArgumentException("cooldownTicks must be >= 0");
        }
        this.cooldownTicks = cooldownTicks;
    }

    /** 冷却已过则记录本次并返回 true；仍在冷却期返回 false。 */
    public boolean tryConsume(UUID entityId, long gameTime) {
        Long previous = lastTeleport.get(entityId);
        if (previous != null && gameTime - previous < cooldownTicks) {
            return false;
        }
        lastTeleport.put(entityId, gameTime);
        return true;
    }

    public void forget(UUID entityId) {
        lastTeleport.remove(entityId);
    }
}

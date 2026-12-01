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

    /** 是否正处于冷却期内（不修改状态）。 */
    public boolean isOnCooldown(UUID entityId, long gameTime) {
        Long previous = lastTeleport.get(entityId);
        return previous != null && gameTime - previous < cooldownTicks;
    }

    /** 在传送完成后记录本轮冷却起点。 */
    public void record(UUID entityId, long gameTime) {
        lastTeleport.put(entityId, gameTime);
    }

    /** 冷却已过则记录本次并返回 true；仍在冷却期返回 false。 */
    public boolean tryConsume(UUID entityId, long gameTime) {
        if (isOnCooldown(entityId, gameTime)) {
            return false;
        }
        record(entityId, gameTime);
        return true;
    }

    public void forget(UUID entityId) {
        lastTeleport.remove(entityId);
    }

    /** 清理已过期的冷却记录，防止实体销毁/离开后映射表无限增长。 */
    public void prune(long gameTime) {
        lastTeleport.entrySet().removeIf(entry -> gameTime - entry.getValue() >= cooldownTicks);
    }

    public void clear() {
        lastTeleport.clear();
    }

    public int size() {
        return lastTeleport.size();
    }
}

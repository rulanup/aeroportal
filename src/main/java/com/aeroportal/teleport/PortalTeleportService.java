package com.aeroportal.teleport;

import com.aeroportal.portal.FrameVelocity;
import com.aeroportal.portal.PortalCrossingDetector;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.PortalLinkManager;
import com.aeroportal.portal.PortalTransform;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.portal.DimensionTransition;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import org.joml.Vector3d;

/** 服务端：扫描门附近的实体，判定跨越并执行传送。 */
public final class PortalTeleportService {

    private static final int SAMPLE_MAX_AGE = 40;
    private static final double SEARCH_MARGIN = 2.0;

    private final PortalLinkManager links;
    private final TeleportCooldown cooldown;
    private final Map<UUID, Sample> samples = new HashMap<>();

    private record Sample(Vector3d position, long tick) {
    }

    public PortalTeleportService(PortalLinkManager links, TeleportCooldown cooldown) {
        this.links = links;
        this.cooldown = cooldown;
    }

    @SubscribeEvent
    public void onServerTick(ServerTickEvent.Post event) {
        MinecraftServer server = event.getServer();
        for (PortalLink link : links.all()) {
            handleSide(server, link, true);
            handleSide(server, link, false);
        }
        prune(server);
    }

    private void handleSide(MinecraftServer server, PortalLink link, boolean sideA) {
        ServerLevel level = server.getLevel(sideA ? link.dimA() : link.dimB());
        if (level == null) {
            return;
        }
        PortalGeometry geometry = (sideA ? link.a() : link.b()).resolve(links.frameProvider());
        AABB search = boundingBox(geometry).inflate(SEARCH_MARGIN);

        for (Entity entity : level.getEntitiesOfClass(Entity.class, search)) {
            Vector3d current = new Vector3d(entity.getX(), entity.getY(), entity.getZ());
            Sample previous = samples.put(entity.getUUID(), new Sample(current, level.getGameTime()));
            if (previous == null) {
                // 首次采样：只记录，不判定（否则新生成实体会被 (0,0,0) 拉去传送）
                continue;
            }
            Optional<PortalCrossingDetector.Crossing> crossing =
                    PortalCrossingDetector.detect(geometry, previous.position(), current);
            if (crossing.isEmpty()) {
                continue;
            }
            if (!cooldown.tryConsume(entity.getUUID(), level.getGameTime())) {
                continue;
            }
            PortalGeometry destination = (sideA ? link.b() : link.a()).resolve(links.frameProvider());
            ResourceKey<Level> destinationDim = sideA ? link.dimB() : link.dimA();
            teleport(level, entity, geometry, destination, destinationDim);
        }
    }

    private void teleport(ServerLevel level, Entity entity, PortalGeometry src, PortalGeometry dst,
                          ResourceKey<Level> destinationDim) {
        Vector3d pos = new Vector3d(entity.getX(), entity.getY(), entity.getZ());
        Vector3d newPos = PortalTransform.mapPosition(src, dst, pos);

        Vec3 delta = entity.getDeltaMovement();
        Vector3d newVel = PortalTransform.mapVelocity(src, dst, pos,
                new Vector3d(delta.x, delta.y, delta.z), FrameVelocity.ZERO, FrameVelocity.ZERO);

        Vec3 look = entity.getLookAngle();
        Vector3d newLook = PortalTransform.rotateDirection(src, dst, new Vector3d(look.x, look.y, look.z));
        float yaw = (float) Math.toDegrees(Math.atan2(-newLook.x, newLook.z));
        float pitch = (float) Math.toDegrees(-Math.asin(Math.max(-1.0, Math.min(1.0, newLook.y))));

        if (destinationDim.equals(level.dimension())) {
            entity.teleportTo(newPos.x, newPos.y, newPos.z);
            entity.setDeltaMovement(newVel.x, newVel.y, newVel.z);
            entity.setYRot(yaw);
            entity.setXRot(pitch);
            if (entity instanceof LivingEntity living) {
                living.setYHeadRot(yaw);
                living.setYBodyRot(yaw);
            }
            // 立刻刷新采样，避免下一 tick 的线段横跨两扇门
            samples.put(entity.getUUID(), new Sample(newPos, level.getGameTime()));
            return;
        }

        ServerLevel target = level.getServer().getLevel(destinationDim);
        if (target == null) {
            return;
        }
        BlockPos anchor = BlockPos.containing(newPos.x, newPos.y, newPos.z);
        target.getChunkSource().addRegionTicket(TicketType.PORTAL, new ChunkPos(anchor), 3, anchor);
        entity.changeDimension(new DimensionTransition(target,
                new Vec3(newPos.x, newPos.y, newPos.z),
                new Vec3(newVel.x, newVel.y, newVel.z),
                yaw, pitch, DimensionTransition.DO_NOTHING));
        samples.remove(entity.getUUID());
    }

    private void prune(MinecraftServer server) {
        long now = server.overworld().getGameTime();
        samples.entrySet().removeIf(e -> now - e.getValue().tick() > SAMPLE_MAX_AGE);
    }

    private static AABB boundingBox(PortalGeometry g) {
        Vector3d n = g.normal();
        double minX = Double.MAX_VALUE, minY = Double.MAX_VALUE, minZ = Double.MAX_VALUE;
        double maxX = -Double.MAX_VALUE, maxY = -Double.MAX_VALUE, maxZ = -Double.MAX_VALUE;
        for (int i = 0; i < 4; i++) {
            double u = (i & 1) == 0 ? 0.0 : g.width();
            double v = (i & 2) == 0 ? 0.0 : g.height();
            Vector3d p = new Vector3d(g.origin())
                    .fma(u, g.axisW()).fma(v, g.axisH());
            minX = Math.min(minX, p.x); maxX = Math.max(maxX, p.x);
            minY = Math.min(minY, p.y); maxY = Math.max(maxY, p.y);
            minZ = Math.min(minZ, p.z); maxZ = Math.max(maxZ, p.z);
        }
        // 门是零厚度的，补一点厚度避免 AABB 退化
        return new AABB(minX, minY, minZ, maxX, maxY, maxZ).inflate(0.5);
    }
}

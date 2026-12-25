package com.aeroportal.mixin;

import com.aeroportal.portal.CrossPortalCollisionQuery;
import java.util.List;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 把"对侧地形的碰撞箱经门投影回源空间"接进原版碰撞求解。
 *
 * <p>为什么挂在 {@code Entity#collide} 而不是 {@code Level#getBlockCollisions}：
 * 后者同时被落点校验（{@code noCollision}）、寻路、生成规则使用，把投影塞进去会让
 * 出口吸附把自己的投影当成障碍，形成"刚穿门就被自己挡住"的死锁。挂在位移裁剪上，
 * 投影只影响"能不能走过去"这一件事，语义最小。
 */
@Mixin(Entity.class)
public abstract class EntityCollisionMixin {

    @org.spongepowered.asm.mixin.Unique
    private static volatile long aeroportal$lastCollisionWarnMs;

    @Inject(method = "collide", at = @At("RETURN"), cancellable = true)
    private void aeroportal$projectCrossPortalCollision(Vec3 movement, CallbackInfoReturnable<Vec3> cir) {
        Entity self = (Entity) (Object) this;
        if (movement == null || movement.lengthSqr() < 1.0e-12) {
            return;
        }
        if (com.aeroportal.compat.IpCompat.pipelineDelegated() || com.aeroportal.compat.IpCompat.isIpPortal(self)) {
            // IP 全权托管：IP 自己的跨门碰撞是「门外约束 + 门内约束合并」两段求解。
            // 这里再叠加一次投影就是双重约束（贴门抖动 / 被推回），所以托管期间整体跳过；
            // 同时 IP 的传送门实体本身也不参与我们的投影。
            return;
        }
        // 零传送门 O(1) 早退：linkView 服务端走缓存视图、客户端走 supplier，均不加载 client 类。
        // 先判空再进入 shapesFor，0 门时完全不碰 IN_QUERY ThreadLocal 或分配列表。
        java.util.Collection<com.aeroportal.portal.PortalLink> links =
                com.aeroportal.portal.CrossPortalCollisionSources.linkView(self.level().isClientSide());
        if (links == null || links.isEmpty()) {
            return;
        }
        List<VoxelShape> projected;
        try {
            projected = CrossPortalCollisionQuery.shapesFor(self, self.getBoundingBox(), movement);
        } catch (RuntimeException failure) {
            // 碰撞求解绝不能因为投影崩掉整帧：拿不到就退回原版结果；但保留限频完整堆栈，绝不静默吞错。
            long now = System.currentTimeMillis();
            if (now - aeroportal$lastCollisionWarnMs >= 10_000L || now < aeroportal$lastCollisionWarnMs) {
                aeroportal$lastCollisionWarnMs = now;
                com.aeroportal.AeroPortals.LOGGER.warn(
                        "cross-portal collision projection failed for {} in {}; using vanilla movement",
                        self.getUUID(), self.level().dimension().location(), failure);
            }
            return;
        }
        if (projected.isEmpty()) {
            return;
        }
        Vec3 vanilla = cir.getReturnValue();
        Vec3 clipped = Entity.collideBoundingBox(self, movement, self.getBoundingBox(), self.level(), projected);
        cir.setReturnValue(CrossPortalCollisionQuery.moreClipped(vanilla, clipped));
    }
}

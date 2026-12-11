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
        List<VoxelShape> projected;
        try {
            projected = CrossPortalCollisionQuery.shapesFor(self, self.getBoundingBox(), movement);
        } catch (RuntimeException ignored) {
            // 碰撞求解绝不能因为投影崩掉整帧：拿不到就退回原版结果。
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

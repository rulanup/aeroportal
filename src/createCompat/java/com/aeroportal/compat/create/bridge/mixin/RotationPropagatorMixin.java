package com.aeroportal.compat.create.bridge.mixin;

import com.aeroportal.compat.create.CreateCompat;
import com.simibubi.create.content.kinetics.base.KineticBlockEntity;
import java.util.List;
import net.minecraft.core.BlockPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 跨传送门动能耦合：只动 {@code RotationPropagator} 的两个私有静态方法。
 *
 * <h2>为什么注入这里，而不是 {@code KineticBlockEntity}</h2>
 *
 * <p>{@code addPropagationLocations} / {@code propagateRotationTo} 都在 {@code KineticBlockEntity} 上，
 * 但 {@code SimpleKineticBlockEntity}、{@code BracketedKineticBlockEntity} 等子类可能覆写且不调
 * {@code super}——注入基类会漏掉这些方块。{@code RotationPropagator} 的两个方法是<b>所有</b>
 * 动能方块（含第三方扩展）的唯一漏斗，注入点更少、覆盖面更全。
 *
 * <h2>两个注入点分别解决什么</h2>
 *
 * <ol>
 *   <li>{@code getPotentialNeighbourLocations}：Create 只把 6 邻（加小齿轮对角）放进候选表。
 *       这里把「对端格子」追加进去，后续的 {@code findConnectedNeighbour} 就能查到它。
 *       对端在另一个区块未加载时 {@code CreateBridge} 返回 null，不会污染候选表。</li>
 *   <li>{@code getRotationSpeedModifier}：这是速度倍率与连接判定的唯一入口
 *       （{@code isConnected} 也走它）。返回 ±1 即建立一条普通 Create 边，
 *       于是两侧落在<b>同一个 KineticNetwork</b> 里，应力/过载天然共享，不需要任何自写同步。</li>
 * </ol>
 *
 * <p>返回 0 的语义就是「不连接」：轴向不匹配（{@code dot ≈ 0}）时 Create 会继续走它自己的判定，
 * 对远距离格子必然全部落空，等价于「不强行传播」。
 */
// 目标必须用**字符串**形式（targets = "..."），不能用 {@code RotationPropagator.class}：
// 后者会让 Mixin 在"准备阶段"就去解析目标类，而准备阶段发生在 shouldApplyMixin 之前。
// 没装 Create 时那个类根本不存在，玩家会在启动时吃到 NoClassDefFoundError——
// 实测就是这样崩的。字符串形式把解析推迟到真正 apply，而 apply 已经被插件否掉了。
@Mixin(targets = "com.simibubi.create.content.kinetics.RotationPropagator")
public abstract class RotationPropagatorMixin {

    @Inject(method = "getPotentialNeighbourLocations", at = @At("RETURN"))
    private static void aeroportal$appendPortalPartner(KineticBlockEntity be,
                                                       CallbackInfoReturnable<List<BlockPos>> cir) {
        if (!CreateCompat.present()) {
            return;
        }
        BlockPos partner = CreateCompat.partnerOf(be.getLevel(), be.getBlockPos());
        if (partner == null) {
            return;
        }
        List<BlockPos> neighbours = cir.getReturnValue();
        if (!neighbours.contains(partner)) {
            neighbours.add(partner);
        }
    }

    @Inject(method = "getRotationSpeedModifier", at = @At("HEAD"), cancellable = true)
    private static void aeroportal$portalSpeedModifier(KineticBlockEntity from, KineticBlockEntity to,
                                                       CallbackInfoReturnable<Float> cir) {
        if (!CreateCompat.present()) {
            return;
        }
        float modifier = CreateCompat.modifier(from.getLevel(), from.getBlockPos(), to.getBlockPos());
        if (modifier != 0.0F) {
            cir.setReturnValue(modifier);
        }
    }
}

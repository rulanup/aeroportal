package com.aeroportal.mixin;

import com.aeroportal.server.CrossPortalContainerSession;
import net.minecraft.world.CompoundContainer;
import net.minecraft.world.Container;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 让「隔着传送门打开的**双箱**」不被原版的距离判定关掉。
 *
 * <h2>为什么 {@link ContainerStillValidMixin} 不够</h2>
 * <p>双箱的菜单持有一个 {@link CompoundContainer}（{@code ChestBlock#acceptDouble} 把两半
 * 包成一个 {@code CompoundContainer}），而它的 {@code stillValid} 是
 * <b>两半都必须为 true</b>：
 * <pre>
 * CompoundContainer#stillValid(player) = container1.stillValid(player) &amp;&amp; container2.stillValid(player)
 * </pre>
 * 而 {@link CrossPortalContainerSession} 只登记**玩家点的那一格**（
 * {@code CrossPortalInteractionService} 在 {@code openMenu} 之后按 {@code payload.pos()} 登记）。
 * 于是双箱命中一半、另一半落回原版的纯坐标 AABB 距离（阈值 8.5 格、**不看维度**），
 * 跨维度必超限 → {@code CompoundContainer} 返回 false → 下一 tick
 * {@code ServerPlayer#tick} 的 {@code if (!containerMenu.stillValid(this)) closeContainer()}
 * 把菜单换回 {@code inventoryMenu}——实机现象正是「箱子打开音效有、界面闪一下就关」。
 *
 * <h2>为什么注入 CompoundContainer 而不是去补登记另一格</h2>
 * <p>补登记需要自己算「伙伴格」（{@code ChestBlock#getConnectedDirection}）并处理
 * {@code TYPE} 的 FIRST/SECOND 互补，对模组双箱（木桶、潜影盒的变体、以及任何自己实现
 * 双格容器的模组）不通用。注入 {@code CompoundContainer} 则是**按语义**放行：
 * 「这个复合容器的任意一半是玩家正在交互的远端容器」即可，不依赖坐标关系。
 *
 * <h2>为什么是 HEAD 直接返回 true 而不是放行一半</h2>
 * <p>{@code &&} 的语义要求两半都为真。只要任意一半被证实是登记过的远端容器，
 * 整个复合容器就是「玩家正隔着门交互的那个」——另一半必然是它的配对半格
 * （原版 {@code DoubleBlockCombiner} 保证同 block、FIRST/SECOND 互补、FACING 相同），
 * 距离自然也该由两段触及预算来判，而不是 AABB。
 */
@Mixin(CompoundContainer.class)
public abstract class CompoundContainerStillValidMixin {

    @Shadow
    @Final
    private Container container1;

    @Shadow
    @Final
    private Container container2;

    /**
     * 在 {@code &&} 之前截住：任意一半命中登记过的远端容器时直接返回 {@code true}。
     *
     * <p>这是 common mixin，{@code stillValid} 双端共享；{@link CrossPortalContainerSession} 是
     * 服务端主线程独占的表，所以客户端直接早退——既避免跨线程读，也避免客户端凭一份不存在的
     * 会话去改写原版判定（客户端持 {@code SimpleContainer}，本来也不会自己关屏）。
     */
    @Inject(method = "stillValid(Lnet/minecraft/world/entity/player/Player;)Z",
            at = @At("HEAD"),
            cancellable = true)
    private void aeroportal$remoteCompoundStillValid(Player player, CallbackInfoReturnable<Boolean> cir) {
        if (player == null || player.level() == null || player.level().isClientSide) {
            return;
        }
        if (aeroportal$matches(player, container1) || aeroportal$matches(player, container2)) {
            cir.setReturnValue(Boolean.TRUE);
        }
    }

    /**
     * 某一半是否是「玩家正在交互的那个远端方块实体容器」。
     *
     * <p>必须取 {@code be.getLevel()}（容器所在维度）而不是 {@code player.level()}（源维度），
     * 否则跨维度永远不匹配——这是最容易写错的一行。
     */
    private static boolean aeroportal$matches(Player player, Container half) {
        if (!(half instanceof BlockEntity blockEntity)) {
            return false;
        }
        var level = blockEntity.getLevel();
        if (level == null) {
            return false;
        }
        return CrossPortalContainerSession.matches(player, level, blockEntity.getBlockPos());
    }
}

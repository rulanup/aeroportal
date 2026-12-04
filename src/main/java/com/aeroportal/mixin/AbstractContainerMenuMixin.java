package com.aeroportal.mixin;

import com.aeroportal.server.CrossPortalContainerSession;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerLevelAccess;
import net.minecraft.world.level.block.Block;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 让"隔着传送门打开的容器"不被原版的距离判定立刻关掉。
 *
 * <h2>为什么必须动这个 helper</h2>
 * <p>原版每个菜单的 {@code stillValid(Player)} 最终都调用
 * {@code AbstractContainerMenu#stillValid(ContainerLevelAccess, Player, Block)}
 * 这个 <b>protected static</b> 方法，实质是"玩家离这个方块不超过 4 格"
 * （{@code player.canInteractWithBlock(pos, 4.0)}）。跨门交互时玩家物理上站在另一侧、
 * 常常是另一个维度，这个距离必然超限，于是 {@code ServerPlayer#tick} 里的
 * {@code if (!this.containerMenu.stillValid(this)) closeContainer()} 会在下一 tick
 * 把菜单换回 {@code inventoryMenu}——玩家看到的就是"箱子刚打开就自己关了"，
 * 而且日志里没有任何痕迹。
 *
 * <h2>为什么注入这一个 helper 而不是各个菜单</h2>
 * <p>箱子、熔炉、工作台、漏斗、发射器……全部子类都调这一个静态方法，注入它等于一次覆盖所有菜单；
 * 反过来逐个菜单写 Mixin 既漏得快，也会在模组新增菜单时失效。
 *
 * <h2>为什么放行是"精确的一次"</h2>
 * <p>只有 {@link CrossPortalContainerSession} 里登记过的「玩家 + 维度 + 坐标」才会被放行，
 * 其它情况完全走原版判定。放行时不做任何距离计算：距离上限已经由
 * {@code CrossPortalInteractionService} 在交互那一刻用两段触及预算判过了，
 * 这里再算一次只会引入第二套口径。
 */
@Mixin(AbstractContainerMenu.class)
public abstract class AbstractContainerMenuMixin {

    /**
     * 在距离判定之前截住：命中登记过的远端容器时直接返回 {@code true}。
     *
     * <p>{@code access} 可能是 {@link ContainerLevelAccess#NULL}（不绑定具体方块），
     * 它的 {@code evaluate} 返回空 Optional，两个参数的重载会退回默认值 {@code false}，
     * 因此不需要额外判空。
     */
    @Inject(method = "stillValid(Lnet/minecraft/world/inventory/ContainerLevelAccess;Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/level/block/Block;)Z",
            at = @At("HEAD"),
            cancellable = true)
    private static void aeroportal$remoteStillValid(ContainerLevelAccess access, Player player, Block block,
                                                    CallbackInfoReturnable<Boolean> cir) {
        if (player == null || access == null) {
            return;
        }
        // 这是 common mixin，stillValid 双端共享：客户端也有一份菜单对象，
        // 而 CrossPortalContainerSession 是服务端主线程独占的表。客户端直接早退，
        // 既避免跨线程读，也避免客户端凭一份不存在的会话去改写原版判定。
        if (player.level() == null || player.level().isClientSide) {
            return;
        }
        boolean remote = access.evaluate(
                (level, pos) -> CrossPortalContainerSession.matches(player, level, pos), Boolean.FALSE);
        if (remote) {
            cir.setReturnValue(Boolean.TRUE);
        }
    }
}

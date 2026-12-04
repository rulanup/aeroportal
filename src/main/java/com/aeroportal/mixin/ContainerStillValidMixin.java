package com.aeroportal.mixin;

import com.aeroportal.server.CrossPortalContainerSession;
import net.minecraft.world.Container;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 让「隔着传送门打开的方块实体容器」不被原版的距离判定立刻关掉。
 *
 * <h2>为什么 {@link AbstractContainerMenuMixin} 不够</h2>
 * <p>那个 mixin 注入的是 {@code AbstractContainerMenu#stillValid(ContainerLevelAccess, Player, Block)}，
 * 只有<b>自己持有 access</b> 的菜单才会走到它（工作台、铁砧、织布机、切石机、信标、附魔台……）。
 * 而箱子、熔炉、漏斗、木桶、潜影盒、酿造台、发射器、讲台这些菜单走的是另一条路：
 * <pre>
 * ChestMenu#stillValid(player)        → this.container.stillValid(player)
 * BaseContainerBlockEntity#stillValid → Container#stillValidBlockEntity(be, player)   ← 就是这里
 * </pre>
 * 那条路径只判 {@code level.getBlockEntity(pos) == be} 与
 * {@code player.canInteractWithBlock(pos, 4.0)}，后者是<b>纯坐标 AABB 距离、不看维度</b>。
 * 跨门时玩家物理上站在另一侧（常常是另一个维度），4 格必然超限，于是
 * {@code ServerPlayer#tick} 里的 {@code if (!containerMenu.stillValid(this)) closeContainer()}
 * 会在下一 tick 把菜单换回 {@code inventoryMenu}——玩家看到的是「箱子刚开就自己关」，
 * 而且日志里没有任何痕迹。这就是「隔门开箱不可用」的根因。
 *
 * <h2>为什么注入静态方法而不是逐个菜单</h2>
 * <p>上面那 8 类菜单全部收敛到这一个静态方法，注入它等于一次覆盖；逐个菜单写 mixin 既漏得快，
 * 也会在模组新增容器时失效。
 *
 * <h2>为什么放行是「精确的一次」</h2>
 * <p>只有 {@link CrossPortalContainerSession} 里登记过的「玩家 + 维度 + 坐标」才会放行，
 * 其它情况完全走原版判定。放行时不再算距离：上限已经由
 * {@code CrossPortalInteractionService} 在交互那一刻用两段触及预算判过了，
 * 这里再算一次只会引入第二套口径。
 *
 * <h2>为什么取 {@code be.getLevel()} 而不是 {@code player.level()}</h2>
 * <p>会话登记的维度是<b>容器所在维度</b>（目标维度），而 {@code player.level()} 是源维度。
 * 拿后者去比会永远不匹配——这正是最容易写错的一行。
 */
@Mixin(Container.class)
public interface ContainerStillValidMixin {

    /**
     * 在距离判定之前截住：命中登记过的远端容器时直接返回 {@code true}。
     *
     * <p>两个重载都要覆盖：{@code stillValidBlockEntity(be, player)} 是 8 类菜单的公共入口，
     * 带 {@code float} 的那个由它内部转调，但模组/原版都有直接调三参版本的地方，漏了就有一半容器失效。
     */
    @Inject(method = "stillValidBlockEntity(Lnet/minecraft/world/level/block/entity/BlockEntity;"
            + "Lnet/minecraft/world/entity/player/Player;)Z",
            at = @At("HEAD"),
            cancellable = true)
    private static void aeroportal$remoteStillValidBlockEntity(BlockEntity blockEntity, Player player,
                                                               CallbackInfoReturnable<Boolean> cir) {
        if (aeroportal$remoteContainer(blockEntity, player)) {
            cir.setReturnValue(Boolean.TRUE);
        }
    }

    /** 三参重载（带距离上限）同样放行，理由见类注释。 */
    @Inject(method = "stillValidBlockEntity(Lnet/minecraft/world/level/block/entity/BlockEntity;"
            + "Lnet/minecraft/world/entity/player/Player;F)Z",
            at = @At("HEAD"),
            cancellable = true)
    private static void aeroportal$remoteStillValidBlockEntityWithDistance(BlockEntity blockEntity, Player player,
                                                                           float distance,
                                                                           CallbackInfoReturnable<Boolean> cir) {
        if (aeroportal$remoteContainer(blockEntity, player)) {
            cir.setReturnValue(Boolean.TRUE);
        }
    }

    /**
     * 两个重载共用的判定。
     *
     * <p>这是 common mixin，{@code stillValid} 双端共享；{@link CrossPortalContainerSession} 是
     * 服务端主线程独占的表，所以客户端直接早退，既避免跨线程读，也避免客户端凭一份不存在的会话
     * 去改写原版判定。
     */
    private static boolean aeroportal$remoteContainer(BlockEntity blockEntity, Player player) {
        if (blockEntity == null || player == null) {
            return false;
        }
        if (player.level() == null || player.level().isClientSide) {
            return false;
        }
        var level = blockEntity.getLevel();
        if (level == null) {
            return false;
        }
        return CrossPortalContainerSession.matches(player, level, blockEntity.getBlockPos());
    }
}

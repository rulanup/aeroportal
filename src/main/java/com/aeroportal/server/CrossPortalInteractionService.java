package com.aeroportal.server;

import com.aeroportal.AeroPortals;
import com.aeroportal.net.CrossPortalInteractPayload;
import com.aeroportal.portal.CrossPortalRay;
import com.aeroportal.portal.CrossPortalReach;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.PortalLinkManager;
import java.util.Optional;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.ItemInteractionResult;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3d;

/**
 * 「透过传送门右键对面的方块」的服务端唯一实现：校验可达性、判定交互还是放置、真正执行。
 *
 * <h2>为什么执行必须在服务端</h2>
 * <p>门内看到的那片世界对客户端是<b>只读副本</b>（{@code RemoteChunkStorage} 里那份快照），
 * 客户端既没有真实的方块实体也没有修改权限：{@code MultiPlayerGameMode#useItemOn} 打过去
 * 只会改到本地副本，下一包就被服务端的数据覆盖。所以客户端只上报"我点了哪一格、命中点在哪、
 * 这一下是交互还是放置"，真正的 {@code useItemOn} / {@code useOn} 只能在这里发生。
 *
 * <h2>为什么每条都要重新算一遍距离</h2>
 * <p>客户端上报的坐标与命中点全部不可信：一次伪造包就能隔着半张地图开箱子、放方块。
 * 这里的做法是「用服务端自己算的穿门射线反推目标」——
 * <ol>
 *   <li>射线必须真的穿过门洞（{@link CrossPortalRay}）；</li>
 *   <li>两段距离必须在同一个预算内（{@link CrossPortalReach}）：
 *       眼睛→源门面 与 出口门面→目标方块，任一段超限、或两段之和超限都拒绝。
 *       只卡一段会放行"贴着门、过门后伸到 8 格外"，只卡总距离会放行"每段 4.4、合计 8.8"；</li>
 *   <li>在目标维度里用原版方块射线再打一次，必须正好命中上报的那一格。
 *       少了这一步，"穿过门"只能证明视线穿过门洞，证明不了他想点的是哪一格。</li>
 * </ol>
 *
 * <h2>为什么交互与放置分成两条路</h2>
 * <p>原版 {@code ServerPlayerGameMode#useItemOn} 一条路里同时藏着"对已有方块调用
 * {@code useItemOn}"与"把手里方块放到相邻位置"两种结局，而两者的校验目标不同：
 * 交互看被点的方块，放置看相邻空位（门后可能是未加载区块，能不能放要单独判）。
 * 客户端在本地已经知道原版会走哪条（它手上有对侧方块的 BlockState），上报 {@code place} 让服务端
 * 只跑对应那一条，避免"服务端重跑一遍原版分支后得出不同结论"的静默分歧。
 *
 * <h2>为什么放置要用 {@link CrossPortalPlaceContext}</h2>
 * <p>放置时的朝向必须来自"穿过门之后"的视线，否则楼梯、箱子、活塞的方向会稳定地差一个门的旋转。
 * 注意 {@code BlockItem#useOn(UseOnContext)} 内部会执行
 * {@code place(new BlockPlaceContext(context))}——把上下文<b>重新包成普通实现</b>，
 * 我们的朝向覆写在那一刻全部丢失。因此方块物品必须直接调用
 * {@code BlockItem#place(BlockPlaceContext)}；代价是跳过 NeoForge 的
 * {@code BlockEvent.EntityPlaceEvent} 链路（保护类模组看不到这次放置），
 * 这是"朝向正确"与"事件完整"之间的取舍，取朝向。
 *
 * <h2>为什么交互后要登记容器会话</h2>
 * <p>原版每个菜单的 {@code stillValid} 都是"玩家离方块不超过 4 格"，跨门时必然超限，
 * {@code ServerPlayer#tick} 会在下一 tick 直接关掉菜单。见
 * {@link CrossPortalContainerSession}。
 *
 * <h2>线程模型</h2>
 * <p>只在服务端主线程调用（网络包处理已 enqueue 到主线程）。任何校验失败都<b>静默返回</b>：
 * 这是玩家每 tick 都可能触发的路径，刷日志既没用又会掩盖真正的问题；
 * 只有执行阶段抛出的异常才会记一条 warn，避免某个方块实现把玩家踢下线。
 */
public final class CrossPortalInteractionService {

    private CrossPortalInteractionService() {
    }

    /** 一次校验通过的目标：目标维度 + 穿门命中结果。 */
    private record Resolved(ServerLevel level, CrossPortalRay.Hit hit) {
    }

    /**
     * 网络包入口。
     *
     * <p>校验（第 1-7 条）全部通过才执行；任何一条不满足就静默 return。
     */
    public static void handle(ServerPlayer player, CrossPortalInteractPayload payload) {
        if (player == null || payload == null) {
            return;
        }
        if (player.isRemoved() || player.isSpectator()) {
            return;
        }
        Resolved resolved = resolve(player, payload);
        if (resolved == null) {
            return;
        }
        execute(player, payload, resolved);
    }

    /**
     * 全部服务端校验，通过则返回目标维度与命中结果，否则 {@code null}。
     *
     * <p>返回一个 record 而不是 {@code boolean}：调用方几乎总要在同一个维度上立刻取方块状态
     * 或执行交互，重复 {@code getLevel} 只会多一处可能不一致的入口。
     */
    private static Resolved resolve(ServerPlayer player, CrossPortalInteractPayload payload) {
        PortalLinkManager links = AeroPortals.links();
        if (links == null || payload.portalId() == null) {
            return null;
        }
        Optional<PortalLink> maybe = links.get(payload.portalId());
        if (maybe.isEmpty()) {
            // 门已被拆除/解链：客户端手里的门列表可能还没同步到
            return null;
        }
        PortalLink link = maybe.get();
        boolean fromSideA = payload.fromSideA();
        ResourceKey<Level> srcDim = fromSideA ? link.dimA() : link.dimB();
        ResourceKey<Level> dstDim = fromSideA ? link.dimB() : link.dimA();
        if (srcDim == null || dstDim == null) {
            return null;
        }
        // 玩家必须站在"上报的那一侧"：否则 A 侧的人可以声称自己在 B 侧，绕开视线与距离
        if (!player.level().dimension().equals(srcDim)) {
            return null;
        }
        ServerLevel target = player.server.getLevel(dstDim);
        if (target == null) {
            return null;
        }
        BlockPos pos = payload.pos();
        if (!target.isLoaded(pos)) {
            return null;
        }
        PortalGeometry srcGeometry;
        PortalGeometry dstGeometry;
        try {
            PortalGeometry a = link.a().resolve(links.frameProvider());
            PortalGeometry b = link.b().resolve(links.frameProvider());
            srcGeometry = fromSideA ? a : b;
            dstGeometry = fromSideA ? b : a;
        } catch (RuntimeException broken) {
            // 子层级姿态缺失/坏存档时 resolve 会抛：这时门几何未知，宁可什么都不做
            return null;
        }
        Vector3d eye = toVector(player.getEyePosition());
        Vector3d look = toVector(player.getLookAngle());
        // 触及上限取玩家**真实的**方块交互距离（默认 4.5），而不是写死的常量：
        // 客户端 CrossPortalPick 用的就是 blockInteractionRange()，两侧必须同一把尺子。
        // 一旦这里用常量、那边用属性值，带触及修饰符的玩家会「客户端认为能点、服务端认为够不着」，
        // 表现为右键毫无反应且日志空白。
        double reach = CrossPortalReach.clampLimit(player.blockInteractionRange());
        Optional<CrossPortalRay.Hit> maybeHit = CrossPortalRay.find(link, fromSideA, srcGeometry, dstGeometry,
                eye, look, reach);
        if (maybeHit.isEmpty()) {
            return null;
        }
        CrossPortalRay.Hit hit = maybeHit.get();
        if (hit.entryPoint() == null || hit.exitPoint() == null || hit.exitDirection() == null) {
            return null;
        }
        CrossPortalReach.Budget budget = CrossPortalReach.evaluate(eye, hit.entryPoint(), hit.exitPoint(),
                toVector(Vec3.atCenterOf(pos)), reach);
        if (!budget.ok()) {
            return null;
        }
        if (!targetsPos(target, player, hit, pos, payload.face())) {
            return null;
        }
        return new Resolved(target, hit);
    }

    /**
     * 出口侧再用一次原版方块射线：上报的坐标必须正好是这条射线打中的那一格。
     *
     * <p>射线长度取 {@code remainingReach}（= 触及上限 − 眼睛到门面的距离）。这样它与
     * {@link CrossPortalReach} 的判定是同一把尺子：预算说"够得着"，这条射线就一定能打到；
     * 若预算通过而这里打不到，说明玩家瞄的其实是门框外的空地，或是另一格被遮挡的方块。
     */
    private static boolean targetsPos(ServerLevel level, ServerPlayer player, CrossPortalRay.Hit hit, BlockPos pos,
                                       Direction face) {
        Vec3 from = toVec(hit.exitPoint());
        Vec3 to = from.add(toVec(hit.exitDirection()).scale(Math.max(0.0, hit.remainingReach())));
        BlockHitResult real = level.clip(new ClipContext(from, to, ClipContext.Block.OUTLINE,
                ClipContext.Fluid.NONE, player));
        if (real.getType() != HitResult.Type.BLOCK || !real.getBlockPos().equals(pos)) {
            return false;
        }
        // 朝向也要校验，不能只校验坐标。命中面完全由客户端决定，而它决定的是「楼梯朝哪转、
        // 箱子/活塞/拉杆/告示牌朝哪边、火把贴哪一面」——只卡坐标等于把这几件事的裁决权交给客户端，
        // 而它们正是「过门后朝向错」类缺陷的唯一来源。这里用同一条服务端射线复核，代价是每次交互多一次 clip。
        return real.getDirection() == face;
    }

    /**
     * 执行一次已经通过校验的交互。
     *
     * <p>外层 try/catch 兜住第三方方块/物品实现抛出的运行时异常：这条路径由网络包驱动，
     * 异常一旦冒到包处理层，轻则这次交互丢失，重则把玩家踢下线。
     */
    private static void execute(ServerPlayer player, CrossPortalInteractPayload payload, Resolved resolved) {
        ServerLevel target = resolved.level();
        BlockPos pos = payload.pos();
        // 命中点来自 payload（已夹到 [0,1]）：方块内部位置决定半砖朝向、告示牌贴哪一面等细节，
        // 只用方块坐标会让服务端永远按"方块中心"处理，表现为过门后放置朝向偏一格。
        BlockHitResult hitResult = new BlockHitResult(
                new Vec3(pos.getX() + payload.hitX(), pos.getY() + payload.hitY(), pos.getZ() + payload.hitZ()),
                payload.face(), pos, false);
        InteractionHand hand = payload.offhand() ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
        ItemStack stack = player.getItemInHand(hand);
        int beforeMenu = player.containerMenu.containerId;
        boolean acted;
        try {
            acted = payload.place()
                    ? place(target, player, hand, stack, hitResult, resolved.hit().exitDirection())
                    : interact(target, player, hand, stack, hitResult, resolved.hit().exitDirection());
        } catch (RuntimeException failure) {
            AeroPortals.LOGGER.warn("{} cross-portal interaction failed at {} in {}: {}",
                    AeroPortals.MODID, pos, target.dimension().location(), failure.toString());
            return;
        }
        boolean menuOpened = player.containerMenu.containerId != beforeMenu;
        if (menuOpened) {
            // 400 tick ≈ 20 秒；每次 stillValid 命中都会续期，见 CrossPortalContainerSession
            CrossPortalContainerSession.remember(player, target.dimension(), pos,
                    CrossPortalContainerSession.DEFAULT_TICKS);
        }
        // 挥手是给<b>其他玩家</b>看的表现：原版只在 consumesAction 时挥，
        // 这里把"打开了容器"也算上，否则隔门开箱子在别人眼里完全没有动作。
        if (acted || menuOpened) {
            player.swing(hand, true);
        }
    }

    /**
     * 放置分支。
     *
     * <p>顺序与原版一致（方块物品先走 {@code place}，非方块物品走 {@code useOn}），
     * 差别只在"传进去的是哪个上下文"：方块物品必须直接调
     * {@code BlockItem#place(BlockPlaceContext)}，因为 {@code BlockItem#useOn} 会把上下文
     * 重新包成一个普通 {@link BlockPlaceContext}，{@link CrossPortalPlaceContext} 的朝向覆写
     * 会在那一瞬间全部丢失（类注释里有详细说明）。
     *
     * @return 是否真的做了事（决定要不要挥手）
     */
    private static boolean place(ServerLevel level, ServerPlayer player, InteractionHand hand, ItemStack stack,
                                 BlockHitResult hitResult, Vector3d rotatedLook) {
        if (stack.isEmpty()) {
            return false;
        }
        BlockPos pos = hitResult.getBlockPos();
        BlockState before = level.getBlockState(pos);
        // 创造模式下原版会先记下数量再复原（ServerPlayerGameMode#useItemOn 的做法）：
        // 不复原的话，隔着门放方块会真的消耗掉物品，而创造背包不会自动补回来。
        int creativeCount = player.isCreative() ? stack.getCount() : -1;
        InteractionResult result = useOnBlock(level, player, hand, stack, hitResult, rotatedLook);
        if (creativeCount >= 0) {
            stack.setCount(creativeCount);
        }
        BlockState after = level.getBlockState(pos);
        if (!after.equals(before)) {
            // 交给原版广播（ServerLevel 会发 ClientboundBlockUpdatePacket，同时喂给
            // RemoteViewBlockWatcher 的 setBlockState 注入点）。不手动 setBlock。
            level.sendBlockUpdated(pos, before, after, 3);
        }
        return result.consumesAction();
    }

    /**
     * 「把手里的物品用在这一格上」的唯一入口（放置分支与交互分支的最后一步共用）。
     *
     * <p>两个理由让它必须传 {@link CrossPortalPlaceContext}：
     * <ul>
     *   <li>方块物品：只有直接调 {@code BlockItem#place(BlockPlaceContext)} 才能保住我们的朝向覆写
     *       ——{@code BlockItem#useOn} 会执行 {@code place(new BlockPlaceContext(context))}，
     *       把上下文换回普通实现；</li>
     *   <li>普通物品：{@code UseOnContext} 的 {@code getHorizontalDirection()} / {@code getRotation()}
     *       会被告示牌、床、刷子这类实现读走，同样需要"过门之后"的朝向。</li>
     * </ul>
     * 非方块物品再兜一次 {@code Item#useOn}：{@code ItemStack#useOn} 在服务端会转进 NeoForge 的
     * {@code onPlaceItemIntoWorld}，正常路径已经覆盖；这一行只防"某个实现只覆写了 Item 侧"。
     * {@code PASS} 的语义是"什么都没发生"，重复调用不会产生副作用。
     */
    private static InteractionResult useOnBlock(ServerLevel level, ServerPlayer player, InteractionHand hand,
                                                ItemStack stack, BlockHitResult hitResult, Vector3d rotatedLook) {
        CrossPortalPlaceContext context =
                new CrossPortalPlaceContext(level, player, hand, stack, hitResult, rotatedLook);
        Item item = stack.getItem();
        if (item instanceof BlockItem blockItem) {
            return blockItem.place(context);
        }
        InteractionResult result = stack.useOn(context);
        if (result == InteractionResult.PASS) {
            result = item.useOn(context);
        }
        return result;
    }

    /**
     * 交互分支：完整照搬原版 {@code ServerPlayerGameMode#useItemOn} 的四步顺序。
     *
     * <p>顺序不能改：
     * <ol>
     *   <li>{@code onItemUseFirst}：物品优先（打火石、桶这类"先于方块"的物品）；</li>
     *   <li>{@code BlockState#useItemOn}：方块自己的右键逻辑（工作台、熔炉、拉杆、门）；</li>
     *   <li>{@code useWithoutItem}：只在主手且方块把上一步"让回默认交互"时（箱子、告示牌）；</li>
     *   <li>{@code useOn}：方块没接住时交给物品（骨粉、锄头、刷子、方块物品的贴面放置）。</li>
     * </ol>
     * 漏掉第 4 步的后果是"隔着门用打火石点不着火、用桶舀不到水"——这类交互全都落在物品侧。
     *
     * @return 是否真的做了事（决定要不要挥手）
     */
    private static boolean interact(ServerLevel level, ServerPlayer player, InteractionHand hand, ItemStack stack,
                                    BlockHitResult hitResult, Vector3d rotatedLook) {
        UseOnContext context = new UseOnContext(player, hand, hitResult);
        InteractionResult first = stack.onItemUseFirst(context);
        if (first != InteractionResult.PASS) {
            return first.consumesAction();
        }
        BlockPos pos = hitResult.getBlockPos();
        BlockState state = level.getBlockState(pos);
        ItemInteractionResult blockResult = state.useItemOn(stack, level, player, hand, hitResult);
        if (blockResult.consumesAction()) {
            return true;
        }
        if (blockResult == ItemInteractionResult.PASS_TO_DEFAULT_BLOCK_INTERACTION && hand == InteractionHand.MAIN_HAND) {
            InteractionResult withoutItem = state.useWithoutItem(level, player, hitResult);
            if (withoutItem.consumesAction()) {
                return true;
            }
        }
        if (stack.isEmpty() || player.getCooldowns().isOnCooldown(stack.getItem())) {
            return false;
        }
        // 第 4 步与放置分支共用同一个入口：方块物品在这里也要拿到"过门之后"的朝向，
        // 否则"贴着箱子隔门放方块"的朝向会与"对着空气隔门放方块"不一致。
        return useOnBlock(level, player, hand, stack, hitResult, rotatedLook).consumesAction();
    }

    private static Vector3d toVector(Vec3 vec) {
        return new Vector3d(vec.x, vec.y, vec.z);
    }

    private static Vec3 toVec(Vector3d vec) {
        return new Vec3(vec.x, vec.y, vec.z);
    }
}

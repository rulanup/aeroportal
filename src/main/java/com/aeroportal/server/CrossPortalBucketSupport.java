package com.aeroportal.server;

import com.aeroportal.AeroPortals;
import com.aeroportal.portal.CrossPortalRay;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundSource;
import net.minecraft.stats.Stats;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.BucketItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ItemUtils;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.BucketPickup;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3d;

/**
 * 「隔着门用桶」的服务端执行器：在<b>目标维度</b>里替 {@link BucketItem} 重算一次射线，再逐条重放
 * {@code BucketItem#use} 的语义。
 *
 * <h2>为什么不能直接调 {@code BucketItem#use}</h2>
 * <p>{@code BucketItem} 在 1.21.1 <b>没有 {@code useOn}</b>（它只覆写 {@code use(Level, Player,
 * InteractionHand)}），因此隔门交互的第 4 步（{@code Item#useOn}）根本碰不到它。而 {@code use} 内部
 * 完全依赖 {@code Item#getPlayerPOVHitResult(level, player, ClipContext.Fluid)}——那个静态方法按
 * <b>玩家真实眼位与真实朝向</b>在<b>传入的 level</b> 里做 clip。跨门时玩家站在源维度、眼睛盯着源门面，
 * 于是这条射线要么打在源维度门口的空气上（{@code MISS}），要么打中源侧自己的方块：
 * 无论哪种都与"门后那格水/那面墙"无关。实机表现就是「隔着门用水桶舀水、倒水，毫无反应」。
 *
 * <h2>为什么也不能把玩家搬过去，或用假 Player</h2>
 * <ul>
 *   <li>搬玩家：改 {@code position}/{@code level} 会撞服务端移动校验（单次位移超 3 格被拉回）、
 *       作废已登记的容器会话，并让本 tick 的射线重算推翻刚刚通过的 payload 校验——一次右键换来
 *       一次瞬移与一堆副作用；</li>
 *   <li>假 Player：{@code BucketItem#use} 的空桶分支里有
 *       {@code CriteriaTriggers.FILLED_BUCKET.trigger((ServerPlayer) player, ...)} 这种<b>硬强转</b>，
 *       任何非 {@code ServerPlayer} 的替身在那一行直接 {@code ClassCastException}；而 {@code ServerPlayer}
 *       不可能被凭空造出来。何况权限（{@code mayInteract}/{@code mayUseItemAt}）、统计
 *       （{@code Stats.ITEM_USED}）、背包写回全都必须落到真玩家身上。</li>
 * </ul>
 * <p>所以唯一可行的做法是：<b>只搬射线，不搬人</b>。用穿门命中的出口点/出口方向/剩余触及额度在
 * 目标维度里重新 clip 一次，得到"玩家真的站在对侧看过来时会点中的那一格"，然后在这里逐条重放
 * {@code use} 里与射线无关的部分。
 *
 * <h2>为什么创造模式不由本类自己判</h2>
 * <p>两条分支的"物品变成什么"都交给原版工具方法：空桶舀起用
 * {@link ItemUtils#createFilledResult(ItemStack, net.minecraft.world.entity.player.Player, ItemStack)}
 * （它内部按 {@code player.hasInfiniteMaterials()} 决定是"替换手里这一桶"还是"把新桶塞进背包并
 * 保留原桶"），倒空用 {@link BucketItem#getEmptySuccessItem(ItemStack,
 * net.minecraft.world.entity.player.Player)}（无限材料时返回原栈、否则返回一个空桶）。
 * 自己写 {@code player.isCreative()} 判断会与这两处的判据分叉：原版判的是
 * {@code hasInfiniteMaterials()}（可被命令/其它模组单独授予，不等价于游戏模式），一旦分叉，
 * 创造模式玩家会真的"用掉"手里的桶，而生存玩家可能白得一个桶。
 *
 * <h2>为什么 {@code emptyContents} 可以放心跨维度调用</h2>
 * <p>它是 1.21.1 里的 public 重载，只读传入的 {@code Level} 与 {@code BlockPos}，
 * <b>不读玩家位置、不读玩家维度</b>（玩家只作为"是谁倒的"传给流体类型与权限回调），
 * 因此传目标维度 + 目标格就是它在原版里该拿到的全部输入。
 *
 * <h2>线程模型</h2>
 * <p>只在服务端主线程、由 {@code CrossPortalInteractionService} 的执行阶段调用。整段包
 * {@code try/catch(RuntimeException)}：第三方方块/物品实现（{@code BucketPickup} 与
 * {@code FluidType} 都可以被模组覆写）抛出的异常一旦冒到网络包处理层，轻则这次交互丢失、
 * 重则把玩家踢下线。异常只落 {@code debug}——这条路径每 tick 都可能被调到。
 */
public final class CrossPortalBucketSupport {

    /** 射线的退化阈值（格）：剩余触及额度或方向长度小于它就没有可用的射线。 */
    private static final double MIN_RAY_LENGTH = 1.0e-6;

    private CrossPortalBucketSupport() {
    }

    /**
     * 尝试在目标维度里执行一次"用桶"。
     *
     * @param player        真实玩家（只用于权限/统计/背包写回，位置与维度<b>绝不</b>改动）
     * @param hand          使用的手
     * @param stack         手里的物品（必须是 {@link BucketItem}，否则立即返回 {@code false}）
     * @param target        目标方块所在的维度（<b>对侧</b>，不是玩家所在维度）
     * @param hit           穿门命中结果：提供出口点、出口方向与剩余触及额度
     * @param exitDirection 出口视线方向（已归一化）；{@code null} 时退回 {@code hit.exitDirection()}
     * @return 是否真的做了事（决定调用方要不要挥手）
     */
    public static boolean tryUse(ServerPlayer player, InteractionHand hand, ItemStack stack,
                                 ServerLevel target, CrossPortalRay.Hit hit, Vector3d exitDirection) {
        if (player == null || hand == null || stack == null || target == null || hit == null) {
            return false;
        }
        // 非桶物品一律让位：别的物品有各自的 useOn/useOnFirst 路径，由交互服务按原版四步顺序处理。
        if (!(stack.getItem() instanceof BucketItem bucket)) {
            return false;
        }
        try {
            // 流体模式必须与 BucketItem#use 完全一致：舀水时 SOURCE_ONLY（只认液体源，
            // 否则流动水也会被"舀"），倒水时 NONE（要打中方块轮廓，比如对着墙倒水）。
            // 用别的模式会让"门后那格水"从可命中变成不可命中，表现为隔门舀水永远失败。
            ClipContext.Fluid fluid = bucket.content == Fluids.EMPTY
                    ? ClipContext.Fluid.SOURCE_ONLY : ClipContext.Fluid.NONE;
            BlockHitResult clip = clipInTarget(player, target, hit, exitDirection, fluid);
            if (clip == null) {
                return false;
            }
            BlockPos pos = clip.getBlockPos();
            Direction direction = clip.getDirection();
            BlockPos adjacent = pos.relative(direction);
            // 权限判据逐条照抄 BucketItem#use：mayInteract 看被点的方块（领地/出生点保护），
            // mayUseItemAt 看"要往哪一格倒/从哪一格舀"的相邻格。两者缺一都会被别的模组绕过。
            if (!target.mayInteract(player, pos) || !player.mayUseItemAt(adjacent, direction, stack)) {
                return false;
            }
            return bucket.content == Fluids.EMPTY
                    ? scoop(player, hand, stack, bucket, target, pos)
                    : pour(player, hand, stack, bucket, target, pos, direction);
        } catch (RuntimeException failure) {
            // 见类注释「线程模型」：这里绝不能把异常放回服务端 tick。
            AeroPortals.LOGGER.debug("{} cross-portal bucket use failed at {} in {}: {}", AeroPortals.MODID,
                    hit.exitPoint(), target.dimension().location(), failure.toString());
            return false;
        }
    }

    /**
     * 在目标维度里按"过门之后的视线"重新做一次方块射线。
     *
     * <p>长度取 {@link CrossPortalRay.Hit#remainingReach()}（= 触及上限 − 眼睛到门面的距离），
     * 与 {@link CrossPortalInteractionService} 里复核目标格用的那条射线是<b>同一把尺子</b>：
     * 只要那边通过了，这里就一定能打到玩家瞄的那一格，不会出现"校验说够得着、执行说打空了"。
     *
     * <p>方向优先用调用方传进来的 {@code exitDirection}（它与 {@code hit.exitDirection()} 在正常
     * 链路上是同一个值，但前者是本次交互统一使用的"过门视线"），并在退化时退回命中结果里那一份。
     * 长度不足、非有限值时返回 {@code null}——宁可什么都不做，也不要拿零长度射线去 clip
     * （那会退化成"眼睛正好在方块表面"，命中结果与玩家意图无关）。
     */
    private static BlockHitResult clipInTarget(ServerPlayer player, ServerLevel target, CrossPortalRay.Hit hit,
                                               Vector3d exitDirection, ClipContext.Fluid fluid) {
        Vector3d exitPoint = hit.exitPoint();
        Vector3d direction = exitDirection != null ? exitDirection : hit.exitDirection();
        double length = hit.remainingReach();
        if (exitPoint == null || direction == null) {
            return null;
        }
        if (!isFinite(exitPoint) || !isFinite(direction)) {
            return null;
        }
        if (!(length > MIN_RAY_LENGTH) || !Double.isFinite(length)) {
            return null;
        }
        double norm = direction.length();
        if (!(norm > MIN_RAY_LENGTH) || !Double.isFinite(norm)) {
            return null;
        }
        Vec3 from = new Vec3(exitPoint.x, exitPoint.y, exitPoint.z);
        Vec3 unit = new Vec3(direction.x / norm, direction.y / norm, direction.z / norm);
        BlockHitResult result = target.clip(new ClipContext(from, from.add(unit.scale(length)),
                ClipContext.Block.OUTLINE, fluid, player));
        return result.getType() == HitResult.Type.BLOCK ? result : null;
    }

    /**
     * 空桶：把目标格里的液体源舀进桶里。
     *
     * <p>顺序与 {@code BucketItem#use} 的空桶分支一致：先 {@code pickupBlock}（方块自己决定舀出什么、
     * 以及要不要真的移除），拿到非空结果才算成功；再改手里的物品、放声音、发游戏事件、记统计。
     *
     * <p>音效刻意用 {@code target.playSound(null, pos, ...)} 而不是原版的
     * {@code player.playSound(...)}：原版那一行是<b>在玩家脚下</b>（源维度）响，跨门场景里玩家根本
     * 不知道声音来自门后那一格；改在目标格播、由 {@code CrossPortalSoundForwarder} 映射回源侧坐标，
     * 听感才是"门后那桶水被舀起"。第一个参数传 {@code null}（不排除任何听众）：
     * 源侧玩家本来就不在目标维度的听众表里，排除他没有意义。
     */
    private static boolean scoop(ServerPlayer player, InteractionHand hand, ItemStack stack, BucketItem bucket,
                                 ServerLevel target, BlockPos pos) {
        BlockState state = target.getBlockState(pos);
        if (!(state.getBlock() instanceof BucketPickup pickup)) {
            return false;
        }
        ItemStack picked = pickup.pickupBlock(player, target, pos, state);
        if (picked.isEmpty()) {
            // 空结果 = 这一格舀不出东西（流动水、已被别的逻辑拒绝）：原版此时返回 FAIL，
            // 不消耗物品、不记统计。这里保持一致，只让调用方知道"没做事"。
            return false;
        }
        // 创造/无限材料的分支由原版工具方法内部处理，见类注释。
        player.setItemInHand(hand, ItemUtils.createFilledResult(stack, player, picked));
        // NeoForge 的 IBucketPickupExtension 提供 BlockState 敏感重载（默认转调无参版本），
        // 用它才能让模组方块按"这一格的状态"给出不同音效。
        pickup.getPickupSound(state)
                .ifPresent(sound -> target.playSound(null, pos, sound, SoundSource.BLOCKS, 1.0F, 1.0F));
        // 游戏事件走目标维度：监听了 FLUID_PICKUP 的幽匿感测器/守卫者之类，应该在门后那一侧被触发。
        target.gameEvent(player, GameEvent.FLUID_PICKUP, pos);
        player.awardStat(Stats.ITEM_USED.get(bucket));
        return true;
    }

    /**
     * 液桶：把桶里的液体倒进目标格（或它的相邻格）。
     *
     * <p>落点判据：被点的那一格可以被替换（空气、水、草、雪层……）就直接倒在那里，否则倒进
     * 贴着命中面的相邻格——与"对着墙面倒水"的直觉一致。
     *
     * <p>{@code emptyContents} 内部还有一层兜底：落点不可替换时它会用同一个
     * {@link BlockHitResult} 的 {@code pos.relative(direction)} 再试一次。这里传的命中结果
     * 以落点为中心构造，因此兜底算出来的仍然是"贴着命中面的相邻格"，不会绕回别处。
     *
     * <p>倒空之后手里要换成空桶（无限材料时保持原桶），这一步同样交给
     * {@link BucketItem#getEmptySuccessItem(ItemStack, net.minecraft.world.entity.player.Player)}
     * 与 {@link ItemUtils#createFilledResult(ItemStack, net.minecraft.world.entity.player.Player, ItemStack)}，
     * 理由见类注释。
     */
    private static boolean pour(ServerPlayer player, InteractionHand hand, ItemStack stack, BucketItem bucket,
                                ServerLevel target, BlockPos pos, Direction direction) {
        BlockState state = target.getBlockState(pos);
        BlockPos placePos = state.canBeReplaced() ? pos : pos.relative(direction);
        // 命中点取落点方块中心：流体本身不读方块内部位置，但保持与 InteractionService 里
        // 构造 BlockHitResult 的方式一致，避免两个入口对同一格给出不同的上下文。
        BlockHitResult placeHit = new BlockHitResult(Vec3.atCenterOf(placePos), direction, placePos, false);
        if (!bucket.emptyContents(player, target, placePos, placeHit, stack)) {
            // 倒不进去（落点被占、炼药锅满了、流体类型拒绝……）：原版返回 FAIL，不换物品。
            return false;
        }
        // 岩浆桶进炼药锅之类"额外内容"由物品自己处理（原版 checkExtraContent 默认空实现）。
        bucket.checkExtraContent(player, target, stack, placePos);
        player.awardStat(Stats.ITEM_USED.get(bucket));
        player.setItemInHand(hand,
                ItemUtils.createFilledResult(stack, player, BucketItem.getEmptySuccessItem(stack, player)));
        return true;
    }

    private static boolean isFinite(Vector3d vector) {
        return Double.isFinite(vector.x) && Double.isFinite(vector.y) && Double.isFinite(vector.z);
    }
}

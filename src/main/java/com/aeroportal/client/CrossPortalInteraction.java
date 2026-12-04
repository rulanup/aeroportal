package com.aeroportal.client;

import com.aeroportal.AeroPortalsNetwork;
import com.aeroportal.net.CrossPortalInteractPayload;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * 隔门右键：把"透过门看到的对侧方块"变成一次真正的交互 / 放置请求。
 *
 * <h2>为什么必须在客户端拦截，而不是等原版发包</h2>
 * <p>原版 {@code Minecraft#startUseItem} 只认 {@code hitResult}——那是同一维度里的拾取结果。
 * 玩家站在门前瞄准门洞时，原版拾取会穿过门面继续往后找，命中的是<b>本维度门后那堵墙</b>；
 * 若门后什么都没有则是 MISS。两种结果都不是玩家看到的东西（门里显示的是对侧世界的方块），
 * 于是"右键门内那块石头"要么去点了本维度的墙，要么变成空挥。
 * 服务端也不能自己发现这件事：它拿不到玩家的视线，只有客户端知道"视线先穿过哪扇门"。
 *
 * <h2>为什么这里只负责"决定 + 上报"，不负责"执行"</h2>
 * <p>真正的方块修改必须发生在目标方块所在的维度里，而那个维度不一定在当前客户端世界里
 * （甚至可能根本没加载）。因此客户端只做三件事：判定意图（交互还是放置）、
 * 决定用哪只手、把<b>命中点</b>一起发出去；几何是否可达、目标是否仍然有效，
 * 由服务端 {@code CrossPortalInteractionService} 用同一份 {@code CrossPortalRay} /
 * {@code CrossPortalReach} 数学独立复核。客户端算错最多"这次交互被拒绝"，
 * 不会变成"隔门刷方块"。
 *
 * <h2>为什么 {@code place} 由客户端算</h2>
 * <p>原版服务端的 {@code ServerPlayerGameMode#useItemOn} 一条路里同时藏着"使用方块"与
 * "贴面放置"两种结局，而两者校验的目标不同：交互看被点方块，放置看相邻空位
 * （门后可能是未加载区块，能不能放要单独判）。客户端此刻手上有对侧方块的 BlockState，
 * 是唯一能廉价判断"这是不是个能放东西的位置"的一方；把结论发过去，
 * 服务端就只需跑其中一条分支，不会出现"两端各判一次、结论不同"的静默分歧。
 */
public final class CrossPortalInteraction {

    /**
     * 同一目标两次发包的最小间隔（tick）。
     *
     * <p>为什么要节流：本类在 {@code startUseItem} 的 HEAD 处取消原版流程，
     * 而原版是靠方法体第一行的 {@code rightClickDelay = 4} 来限制重复触发的——
     * 那行代码被取消掉之后就不再执行，按住右键会变成每 tick 触发一次。
     * 用 tick 间隔把速率拉回来，既压住连点刷包，也不必去 {@code @Shadow} 一个
     * 无法在本地反编译源里核对的私有字段（字段名一旦不符就是客户端启动崩溃）。
     *
     * <p>取 2 而不是 4：一次物理点击可能被原版按键循环触发多次，2 tick 足够吃掉
     * "同一次点击的重复上报"；若实测按住右键放置过快，把它调成 4 即与原版节奏一致。
     */
    private static final int MIN_SEND_INTERVAL_TICKS = 2;

    /** 距离比较容差：浮点误差不该让"恰好贴着门面"的方块在两条分支间抖动。 */
    private static final double DISTANCE_EPS = 1.0e-4;

    private static long lastSendTick = Long.MIN_VALUE;
    private static UUID lastPortalId;
    private static BlockPos lastPos;
    private static Direction lastFace;
    private static boolean lastPlace;

    private CrossPortalInteraction() {
    }

    /**
     * 尝试接管一次右键。
     *
     * @return {@code true} 表示"已经处理过"，调用方必须取消原版 {@code startUseItem}；
     *         {@code false} 表示交还给原版
     */
    public static boolean onUseItem(Minecraft mc) {
        if (mc == null || mc.player == null || mc.gameMode == null || mc.level == null) {
            return false;
        }
        // 原版 startUseItem 自己的两道前置闸门：正在使用物品（吃/喝/拉弓）、正在挖掘时它什么都不做。
        // 这里必须跟着一起退让，否则"边挖边右键"会额外冒出一串交互包。
        // 另外，跨门挖掘进行中也不接管：原版 handleKeybinds 在同一 tick 里先 startAttack
        // 再 startUseItem，于是「按住左键再点右键」会让 START 与 INTERACT 同 tick 发出——
        // 隔门放下的方块会被同一 tick 开始的挖掘在 FINISH 时挖掉，对着箱子则是「边开边裂」。
        if (CrossPortalDigging.isActive() || mc.player.isUsingItem() || mc.gameMode.isDestroying()) {
            return false;
        }
        // PacketDistributor.sendToServer 在无连接时会抛异常：加载期/断线后的余帧不该炸客户端。
        if (mc.getConnection() == null) {
            return false;
        }
        // 让拾取结果跟上"此刻"的视线。CrossPortalPick 是在 tick 末尾重算的，而一次右键
        // 可能发生在随后的鼠标微调之后；这里重算一次还有第二个好处：下面那句"原版拾取是否更近"
        // 用的是每帧都在更新的 mc.hitResult，两边若取自不同时刻，遮挡判定会在边界上来回翻。
        // 重算失败时 tick 内部已经把缓存置空，于是这次右键干净地交还原版。
        CrossPortalPick.tick(mc);
        Optional<CrossPortalPick.Target> picked = CrossPortalPick.current();
        if (picked == null || picked.isEmpty()) {
            return false;
        }
        CrossPortalPick.Target target = picked.get();
        if (target == null || target.remotePos() == null || target.remoteFace() == null
                || target.remoteState() == null || target.remoteHitLocation() == null) {
            return false;
        }
        // 门前面就有实体/方块挡着时，原版拾取更近——那说明玩家瞄的不是门里的东西，交还原版。
        if (vanillaPickIsCloser(mc, target)) {
            return false;
        }
        // 手必须先定，再据此取 stack：payload 里的 offhand 与 place 必须描述同一只手的同一件物品，
        // 否则服务端会"用副手物品 + 主手的放置意图"去做事。
        InteractionHand hand = chooseHand(mc);
        ItemStack stack = mc.player.getItemInHand(hand);
        boolean place = isPlacement(stack, target.remoteState());
        BlockPos pos = target.remotePos();
        Vec3 hit = target.remoteHitLocation();
        float hitX = relativeHit(hit.x, pos.getX());
        float hitY = relativeHit(hit.y, pos.getY());
        float hitZ = relativeHit(hit.z, pos.getZ());
        long now = mc.level.getGameTime();
        if (isRepeat(now, target.portalId(), pos, target.remoteFace(), place)) {
            // 已经报过了：照样吃掉这次输入，否则原版会再对着门后那堵墙交互一次。
            return true;
        }
        remember(now, target.portalId(), pos, target.remoteFace(), place);
        AeroPortalsNetwork.sendCrossPortalInteract(new CrossPortalInteractPayload(
                target.portalId(), target.fromSideA(), pos, target.remoteFace(),
                hitX, hitY, hitZ, hand == InteractionHand.OFF_HAND, place));
        // 挥手是纯客户端表现：服务端那边由它自己的 useItemOn 决定要不要再广播，
        // 这里不挥手就会出现"右键门里的方块完全没反馈"的观感缺陷。
        mc.player.swing(hand);
        return true;
    }

    /**
     * 选一只"原版会先试"的手。
     *
     * <p>与原版 {@code startUseItem} 的遍历顺序对齐：主手非空就先用主手；
     * 主手空、副手也空时仍报主手（空手右键＝使用方块，原版同样先试主手）；
     * 只有"主手空 + 副手非空"才落到副手（盾牌、副手食物这类玩法）。
     */
    private static InteractionHand chooseHand(Minecraft mc) {
        boolean mainHas = !mc.player.getMainHandItem().isEmpty();
        boolean offHas = !mc.player.getOffhandItem().isEmpty();
        return mainHas || !offHas ? InteractionHand.MAIN_HAND : InteractionHand.OFF_HAND;
    }

    /**
     * 这次右键的语义是"放置"还是"使用方块"。
     *
     * <p>判据只看两件事：手里是不是方块物品、对侧那一格能不能被替换。
     * 刻意<b>不</b>构造 {@code BlockPlaceContext} 来问"能不能放在这"：
     * 那个构造器会顺着视线枚举相邻位置并可能触碰世界状态，在一帧里被调用几十次
     * （按住右键）纯属浪费；而"空位 / 不可遮挡"这两个条件已经覆盖了
     * 放置的全部合法入口——真正能不能放，服务端还会自己再判一次。
     */
    private static boolean isPlacement(ItemStack stack, BlockState state) {
        if (stack == null || !(stack.getItem() instanceof BlockItem)) {
            return false;
        }
        // 三个条件缺一不可：
        // - 空气 / 不遮挡：直接往这一格放；
        // - canBeReplaced：高草、雪层、水、火把这类「不遮挡但也不可整格替换」的方块，
        //   原版 BlockItem#place 会按 replaceClicked 判定落在**同一格**。
        //   少了这一条，对着门内一片高草右键会被当成「使用方块」而不是「放置」，
        //   表现是「明明有格子却放不下去」，而服务端其实两种语义都能处理。
        return state.isAir() || !state.canOcclude() || state.canBeReplaced();
    }

    /**
     * 原版拾取命中的东西是否比"透过门看到的目标"更近。
     *
     * <p>为什么需要这一条：{@code CrossPortalPick} 判断的是"视线是否先穿过门面"，
     * 而原版拾取是另一套独立结果（它不看门）。当门前面横着一堵墙或一只生物时，
     * 两条链路会同时给出"有目标"，此时玩家的真实意图是眼前那个东西——
     * 用眼睛到命中点的欧氏距离做一次比较，就能把这种情况干净地交还原版。
     *
     * <p>缺失/非有限的距离一律视为"不比门近"（放行穿门分支）：
     * 坏数据不该让玩家在门前彻底失去交互能力，而服务端仍会复核可达性。
     */
    private static boolean vanillaPickIsCloser(Minecraft mc, CrossPortalPick.Target target) {
        HitResult pick = mc.hitResult;
        if (pick == null || pick.getType() == HitResult.Type.MISS) {
            return false;
        }
        double entry = target.entryDistance();
        Vec3 location = pick.getLocation();
        if (!Double.isFinite(entry) || location == null) {
            return false;
        }
        double vanilla = mc.player.getEyePosition().distanceTo(location);
        return Double.isFinite(vanilla) && vanilla < entry - DISTANCE_EPS;
    }

    /**
     * 命中点在方块内的相对坐标，夹到 {@code [0,1]}。
     *
     * <p>NaN 会先被 {@code !(local > 0.0)} 拦下（NaN 的比较恒为 false），
     * 因为它能一路穿过 {@code Math.max/Math.min} 流进服务端的
     * {@code BlockPos.containing}，抛出的异常极难定位。
     */
    private static float relativeHit(double coordinate, int origin) {
        double local = coordinate - origin;
        if (!(local > 0.0)) {
            return 0.0F;
        }
        return local >= 1.0 ? 1.0F : (float) local;
    }

    /**
     * 是否是同一次点击的重复上报。
     *
     * <p>{@code delta < 0} 单独放行：换世界/换维度后 {@code gameTime} 从头计时，
     * 否则上一个世界的 tick 会让新世界的第一次交互被误判成重复而静默丢失。
     */
    private static boolean isRepeat(long tick, UUID portalId, BlockPos pos, Direction face, boolean place) {
        if (lastPortalId == null || lastPos == null) {
            return false;
        }
        if (!lastPortalId.equals(portalId) || !lastPos.equals(pos) || lastFace != face || lastPlace != place) {
            return false;
        }
        long delta = tick - lastSendTick;
        return delta >= 0L && delta < MIN_SEND_INTERVAL_TICKS;
    }

    private static void remember(long tick, UUID portalId, BlockPos pos, Direction face, boolean place) {
        lastSendTick = tick;
        lastPortalId = portalId;
        // 方块坐标一律存不可变副本：BlockPos 虽是值语义，但缓存住调用方的可变引用没有好处。
        lastPos = pos == null ? null : pos.immutable();
        lastFace = face;
        lastPlace = place;
    }
}

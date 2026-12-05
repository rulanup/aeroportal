package com.aeroportal.server;

import com.aeroportal.AeroPortals;
import com.aeroportal.net.CrossPortalInteractPayload;
import com.aeroportal.portal.CrossPortalRay;
import com.aeroportal.portal.CrossPortalReach;
import com.aeroportal.portal.CrossPortalUsePolicy;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.PortalLinkManager;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.ItemInteractionResult;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.BucketItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.BlockPlaceContext;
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
 * <h2>为什么交互要按 MAIN → OFF 顺序试两只手</h2>
 * <p>原版 {@code Minecraft#startUseItem} 是一个 {@code for (InteractionHand : values())} 循环：
 * {@code useItemOn} 返回 {@code PASS} 时<b>不 return</b>，继续用另一只手再试一次；只有 {@code FAIL} 才终止。
 * 我们每次只收到一只手（客户端上报 {@code offhand}），少了这一圈回退，
 * 「主手拿方块、副手拿骨粉」这类常见组合隔门时就会完全没有反应。
 * 换手只发生在 {@code PASS} 上（判据见 {@link CrossPortalUsePolicy#shouldTryOffHand}）——
 * {@code FAIL} 表示"这个世界拒绝这次交互"，换手重试只会把一次明确的拒绝变成一次静默的越权尝试。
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
 * <h2>为什么非方块物品反而<b>不能</b>用放置上下文</h2>
 * <p>{@code BlockPlaceContext#getClickedPos()} 在 {@code replaceClicked == false} 时返回
 * {@code hit.getBlockPos().relative(hit.getDirection())}，而原版第 4 步传的是 plain
 * {@link UseOnContext}（{@code getClickedPos()} = 命中格本身）。两者差一格：
 * 骨粉会撒到相邻的草方块上、斧头给相邻原木去皮、锹去灭相邻的火、刷怪蛋生成在相邻格——
 * 全部失败或落在错误位置。所以第 4 步的上下文选择必须<b>按物品类型分流</b>：
 * 方块物品要 {@code relativePos} 语义（"往这一格的哪一面放"），其余物品要命中格语义。
 *
 * <h2>为什么交互后要登记容器会话</h2>
 * <p>原版每个菜单的 {@code stillValid} 都是"玩家离方块不超过 4 格"，跨门时必然超限，
 * {@code ServerPlayer#tick} 会在下一 tick 直接关掉菜单。见
 * {@link CrossPortalContainerSession}。
 *
 * <h2>为什么放置要有两道幂等闸</h2>
 * <p>客户端一次短促点击可能在同一个 tick 里连发两个放置包：原版 {@code Minecraft#handleKeybinds}
 * 在按下的那一 tick 会从 {@code while (keyUse.consumeClick())} 与
 * {@code keyUse.isDown() && rightClickDelay == 0} 两条路径各调一次 {@code startUseItem}，
 * 原版靠刚置的 {@code rightClickDelay = 4} 挡掉第二条。第一个包落地后目标格已经实心，
 * 第二个包到达时 {@link net.minecraft.world.item.context.BlockPlaceContext} 构造期算出的
 * {@code replaceClicked} 为 {@code false}，{@code getClickedPos()} 于是变成 {@code pos.relative(face)}，
 * {@code canPlace()} 为真——<b>它会在相邻格再放一块，看上去就是「一次点击多放一块、还往前一格」</b>。
 * 本类原有的 {@code targetsPos} 只比对坐标与朝向，射线仍然命中同一格同一面，拦不住这种情况。
 *
 * <p>所以放置分支在真正 {@code place} 之前加两道闸：<b>客户端说「往这一格放」，服务端却看到这一格
 * 已不可替换</b>（说明这个包是过期/重复的），以及<b>这一格的真实落点在静默期内刚被我们改过</b>
 * （{@link #PLACE_DEDUPE_TICKS}），两者都直接丢弃。
 * 去重键必须是<b>真实落点</b>而不是上报的 {@code (pos, face)}：同一次右键的两个包常常因为命中面不同
 * 而算出不同的 {@code (pos, face)}，落点却相同或只差一格（见 {@link #isDuplicatePlacement}）。
 * 两道闸都只作用于 {@code payload.place() == true}：开箱子/按按钮/拉拉杆走的是交互分支，行为不变。
 *
 * <h2>线程模型</h2>
 * <p>只在服务端主线程调用（网络包处理已 enqueue 到主线程）。任何校验失败都<b>静默返回</b>：
 * 这是玩家每 tick 都可能触发的路径，刷日志既没用又会掩盖真正的问题；
 * 要定位「到底是哪一条闸挡住的」，开 {@link #DEBUG}（{@code -Daeroportal.crossPortalDebug=true}）——
 * 每个 {@code return null} 都带一个短 reason 标识。只有执行阶段抛出的异常才会记一条 warn，
 * 避免某个方块实现把玩家踢下线。
 */
public final class CrossPortalInteractionService {

    /**
     * 诊断开关：{@code -Daeroportal.crossPortalDebug=true}。
     *
     * <p>隔门右键"毫无反应"至少有三类完全不同的成因：包在 {@link #resolve} 里被某一条校验拒了、
     * 落点被幂等闸判成重复、或者执行阶段抛了异常。光看代码判断不出是哪一条，而这条链路每 tick
     * 都可能被调到——常态打开 info 只会淹没日志。所以只在这个开关打开时落 info，且每个拒绝点都带
     * 一个短 reason 标识（{@code no-links} / {@code chunk-not-loaded} / {@code reach-exceeded} …）。
     * 开关名与语义和 {@code CrossPortalDiggingService} 完全一致：一次排查只看一条链路。
     */
    private static final boolean DEBUG = Boolean.getBoolean("aeroportal.crossPortalDebug");

    /**
     * 同一玩家对同一<b>真实落点</b>的放置静默期（tick）。
     *
     * <p>取 4 与原版 {@code rightClickDelay} 同节奏，也与客户端节流
     * （{@code CrossPortalInteraction#MIN_SEND_INTERVAL_TICKS}）逐 tick 对齐：
     * 正常操作里静默期内不可能对同一目标合法地再放一次，出现即是重复。
     */
    private static final int PLACE_DEDUPE_TICKS = 4;

    /** {@link #RECENT} 的清理阈值：只有超过它才做一次全表过期扫描，常态下零开销。 */
    private static final int RECENT_PURGE_THRESHOLD = 64;

    /**
     * 最近一次<b>真的放下了方块</b>的放置：真实落点 + 发生时的游戏刻。
     *
     * <p>不记命中面：重复包常常因为命中面不同而算出不同的 {@code (pos, face)}，真实落点却是同一格
     * （理由见 {@link #isDuplicatePlacement}）。
     */
    private record RecentPlacement(BlockPos pos, long tick) {
    }

    /**
     * 每个玩家最近一次成功放置（同一玩家只保留一条）。
     *
     * <p>只记「真的放下了方块」的，不记「收到过」的：被 {@link #resolve} 拒掉的包（超距、瞄歪、
     * 区块未加载）与被 {@code canPlace}/碰撞挡回来的失败点击，都必须允许玩家挪一下位置立刻重试，
     * 否则一次失败的点击会静默吃掉接下来 4 tick 的合法操作。
     * 键用 UUID 而不是实体 id——跨维度/重生后实体 id 会变，UUID 不会。
     *
     * <p>过期条目按 tick 惰性清理（见 {@link #PLACE_DEDUPE_TICKS}），不额外挂 tick 钩子：
     * 玩家自己的那一条在他下次放置时必然被覆盖，历史玩家的残条由
     * {@link #purgeExpired} 在表变大时一并扫掉。因此这张表的上限是「历史放置过的玩家数 × 一条记录」，
     * 而不是「放置次数」。
     */
    private static final Map<UUID, RecentPlacement> RECENT = new HashMap<>();

    private CrossPortalInteractionService() {
    }

    /**
     * 诊断日志的唯一出口：只有 {@link #DEBUG} 打开时才真正写 info。
     *
     * <p>用系统属性而不是 {@code LOGGER.debug}：日志级别归玩家的日志配置管，排查时常常被别的模组
     * 一起淹没；这里要的是"开关一开就只看跨门交互这一条链路"。参数是 {@code Object...} 而非预先
     * 拼接的字符串——开关关着时不做字符串拼接，只在参数数组上有一点可忽略的分配。
     */
    private static void debug(String format, Object... args) {
        if (DEBUG) {
            AeroPortals.LOGGER.info(format, args);
        }
    }

    /** 一次校验通过的目标：目标维度 + 穿门命中结果。 */
    private record Resolved(ServerLevel level, CrossPortalRay.Hit hit) {
    }

    /**
     * 网络包入口。
     *
     * <p>先过放置去重（第二道防线），再走全部校验（第 1-7 条）；全部通过才执行，
     * 任何一条不满足就静默 return。
     */
    public static void handle(ServerPlayer player, CrossPortalInteractPayload payload) {
        if (player == null || payload == null) {
            return;
        }
        if (player.isRemoved() || player.isSpectator()) {
            debug("{} cross-portal interact dropped: player-unavailable player={} removed={} spectator={}",
                    AeroPortals.MODID, player.getUUID(), player.isRemoved(), player.isSpectator());
            return;
        }
        // 第二道防线放在 resolve 之前：去重是纯记忆判断，不必为注定被丢的包再算一遍
        // 穿门射线与两次 clip（这条路径每 tick 都可能被调到）。
        // 这里只能拿上报的命中格粗筛（真实落点要等上下文建出来才知道），精确比对在 execute 里。
        if (payload.place() && isDuplicatePlacement(player, payload.pos())) {
            return;
        }
        Resolved resolved = resolve(player, payload);
        if (resolved == null) {
            return;
        }
        execute(player, payload, resolved);
    }

    /**
     * 这一格是否就是「刚刚真的放下去的那一块」。
     *
     * <p>只与<b>成功放下过</b>的那一次比较（见 {@link #RECENT}）：被拒或失败的包必须允许立刻重试。
     * 静默期外的旧记录一律视为过期并顺手删掉——这样过期清理不必挂 tick 钩子。
     *
     * <p>比较键是<b>真实落点</b>（{@code BlockPlaceContext#getClickedPos()}），既不是上报的命中格，
     * 也不再包含命中面。理由是「一次右键多放一块」的真实形状：第一个包把方块放进世界后，
     * 客户端本地预测也改了那一格，于是第二个包重新算出的命中面（甚至命中格）与第一个包不同，
     * {@code (pos, face)} 键因此被绕过；但两个包真正写进世界的格子相同或只相邻一格——
     * 按落点比对才拦得住。反过来，玩家按住右键连续放置时每放下一块落点就前移一格，键自然不同，
     * 不会被误杀。
     *
     * <p>调用方有两处，{@code pos} 的含义略有差别：{@link #handle} 在 {@link #resolve} 之前只能拿到
     * 上报的命中格（真实落点要等上下文建出来才知道），那一处是粗筛；真正的裁决在 {@link #execute}
     * 里用 {@code context.getClickedPos()} 做的那一次。
     */
    private static boolean isDuplicatePlacement(ServerPlayer player, BlockPos pos) {
        UUID id = player.getUUID();
        RecentPlacement previous = RECENT.get(id);
        if (previous == null) {
            return false;
        }
        long now = player.level().getGameTime();
        // 边界必须用 >= 而不是 >：客户端节流与 rightClickDelay 恰好都是 4 tick 一拍，
        // 延迟稳定时 delta 正好等于 PLACE_DEDUPE_TICKS；用 > 会让「合法的下一次放置」被判成重放，
        // 表现为雪层叠加这类同格可重复放置约一半被吞。
        // delta < 0（换世界后 gameTime 回退）同样视为过期，否则旧记录会永久拦住新世界的首次放置。
        long delta = now - previous.tick();
        if (delta < 0L || delta >= PLACE_DEDUPE_TICKS) {
            RECENT.remove(id);
            return false;
        }
        if (!previous.pos().equals(pos)) {
            return false;
        }
        debug("{} cross-portal place deduped: player={} landing={} tick={} (previous tick={})",
                AeroPortals.MODID, id, pos, now, previous.tick());
        return true;
    }

    /**
     * 记下「刚刚真的放下了一块」，供 {@link #isDuplicatePlacement} 在随后几 tick 内识别重放包。
     *
     * <p>记的是<b>真实落点</b>（{@code context.getClickedPos()}），不是 payload 里的命中格：
     * 命中格永远是被点的那一格，而 {@code replaceClicked} 为 {@code false} 时落点是
     * {@code pos.relative(face)}。拿命中格做键，重复包的真实落点与它永远对不上，闸就形同虚设。
     *
     * <p>时机是 {@code place} 成功之后，而不是收包那一刻、也不是即将调用的那一刻：
     * 那两种记法都会让一次被拒/失败的点击把接下来 4 tick 的合法重试一起吃掉
     * （{@code CrossPortalInteractionGameTest#rejectsPlacementBeyondReach} 的对照组
     * 就是「同一份 payload 连发两次、第一次超距被拒、第二次必须成功」，记早了它会红）。
     */
    private static void rememberPlacement(ServerPlayer player, BlockPos landing) {
        long now = player.level().getGameTime();
        purgeExpired(now);
        RECENT.put(player.getUUID(), new RecentPlacement(landing, now));
    }

    /**
     * 清掉已经过期的记录。
     *
     * <p>只有表变大时才扫一遍：常态下每个在线玩家一条，扫描没有意义；而离服玩家的残条
     * 会一直留在表里，没有这一步就成了「历史玩家数」规模的泄漏。
     */
    private static void purgeExpired(long now) {
        if (RECENT.size() < RECENT_PURGE_THRESHOLD) {
            return;
        }
        RECENT.values().removeIf(entry -> now - entry.tick() > PLACE_DEDUPE_TICKS);
    }

    /**
     * 全部服务端校验，通过则返回目标维度与命中结果，否则 {@code null}。
     *
     * <p>返回一个 record 而不是 {@code boolean}：调用方几乎总要在同一个维度上立刻取方块状态
     * 或执行交互，重复 {@code getLevel} 只会多一处可能不一致的入口。
     *
     * <p>每个 {@code return null} 都带一个短 reason 标识，且只在 {@link #DEBUG} 打开时落 info：
     * 实机排查"隔着门右键没反应"时，第一件事就是分清是"根本没拿到门"还是"拿到了但被某一条校验拒了"。
     * 判定语义与 reason 无关——加日志不改任何一条分支的通过/拒绝条件。
     */
    private static Resolved resolve(ServerPlayer player, CrossPortalInteractPayload payload) {
        PortalLinkManager links = AeroPortals.links();
        if (links == null || payload.portalId() == null) {
            debug("{} cross-portal resolve rejected: no-links player={} linkId={}", AeroPortals.MODID,
                    player.getUUID(), payload.portalId());
            return null;
        }
        Optional<PortalLink> maybe = links.get(payload.portalId());
        if (maybe.isEmpty()) {
            // 门已被拆除/解链：客户端手里的门列表可能还没同步到
            debug("{} cross-portal resolve rejected: no-link player={} linkId={}", AeroPortals.MODID,
                    player.getUUID(), payload.portalId());
            return null;
        }
        PortalLink link = maybe.get();
        boolean fromSideA = payload.fromSideA();
        ResourceKey<Level> srcDim = fromSideA ? link.dimA() : link.dimB();
        ResourceKey<Level> dstDim = fromSideA ? link.dimB() : link.dimA();
        if (srcDim == null || dstDim == null) {
            debug("{} cross-portal resolve rejected: dim-null player={} linkId={} fromSideA={}",
                    AeroPortals.MODID, player.getUUID(), payload.portalId(), fromSideA);
            return null;
        }
        // 玩家必须站在"上报的那一侧"：否则 A 侧的人可以声称自己在 B 侧，绕开视线与距离
        if (!player.level().dimension().equals(srcDim)) {
            debug("{} cross-portal resolve rejected: wrong-side player={} here={} expected={}",
                    AeroPortals.MODID, player.getUUID(), player.level().dimension().location(),
                    srcDim.location());
            return null;
        }
        ServerLevel target = player.server.getLevel(dstDim);
        if (target == null) {
            debug("{} cross-portal resolve rejected: target-dim-null player={} dim={}", AeroPortals.MODID,
                    player.getUUID(), dstDim.location());
            return null;
        }
        BlockPos pos = payload.pos();
        // 跨维度时目标格是否驻留完全靠 PortalChunkWarmer 的票据（ACTIVATION_RANGE=24 / TICKET_RADIUS=2 /
        // 60 tick 超时）：票据一过期区块就被卸掉，而 {@code Level#isLoaded} 只判"区块是否驻留"、
        // <b>不会触发加载</b>。直接判 isLoaded 的后果是「票据空窗期里隔着门点远处那一格 → 客户端准星
        // 有框、右键全无反应」——这是最难归因的一类失效（服务端什么都不做，客户端也收不到拒绝原因）。
        // 所以先要一次区块、再判驻留；这与原版交互路径一致（ServerLevel#getBlockState 本身也会触发加载）。
        // 必须与 CrossPortalDiggingService.validate 一样包 try/catch：区块加载/生成在坏存档或
        // 生成器异常时会抛，而这个方法由网络包 handler 直接调用——异常穿出去轻则丢包、重则踢人。
        // 两条链路的行为必须一致（那边早就包了，这里漏了）。
        try {
            target.getChunk(pos.getX() >> 4, pos.getZ() >> 4);
        } catch (RuntimeException broken) {
            debug("{} cross-portal resolve rejected: chunk-load-failed player={} pos={} dim={} error={}",
                    AeroPortals.MODID, player.getUUID(), pos, dstDim.location(), broken.toString());
            return null;
        }
        if (!target.isLoaded(pos)) {
            debug("{} cross-portal resolve rejected: chunk-not-loaded player={} pos={} dim={}",
                    AeroPortals.MODID, player.getUUID(), pos, dstDim.location());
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
            debug("{} cross-portal resolve rejected: geometry-broken player={} linkId={} error={}",
                    AeroPortals.MODID, player.getUUID(), payload.portalId(), broken.toString());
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
            debug("{} cross-portal resolve rejected: ray-miss player={} pos={} reach={} eye={} look={}",
                    AeroPortals.MODID, player.getUUID(), pos, reach, eye, look);
            return null;
        }
        CrossPortalRay.Hit hit = maybeHit.get();
        if (hit.entryPoint() == null || hit.exitPoint() == null || hit.exitDirection() == null) {
            debug("{} cross-portal resolve rejected: degenerate player={} pos={} hit={}", AeroPortals.MODID,
                    player.getUUID(), pos, hit);
            return null;
        }
        CrossPortalReach.Budget budget = CrossPortalReach.evaluate(eye, hit.entryPoint(), hit.exitPoint(),
                toVector(Vec3.atCenterOf(pos)), reach);
        if (!budget.ok()) {
            debug("{} cross-portal resolve rejected: reach-exceeded player={} pos={} entry={} exit={} limit={}",
                    AeroPortals.MODID, player.getUUID(), pos, budget.entryDistance(), budget.exitDistance(),
                    budget.limit());
            return null;
        }
        if (!targetsPos(target, player, hit, pos, payload.face())) {
            debug("{} cross-portal resolve rejected: ray-target-mismatch player={} pos={} face={} remaining={}",
                    AeroPortals.MODID, player.getUUID(), pos, payload.face(), hit.remainingReach());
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
        // 第一遍必须仍然是 NONE：绝大多数物品的语义就是它，而且「水下方块」能被选中也靠它
        // （液体方块的 outline 是空形状，NONE 时射线直接穿过去打到水底）。
        BlockHitResult real = level.clip(new ClipContext(from, to, ClipContext.Block.OUTLINE,
                ClipContext.Fluid.NONE, player));
        if (real.getType() != HitResult.Type.BLOCK || !real.getBlockPos().equals(pos)) {
            // **水面宽容：第二遍只在第一遍没落在上报格时才跑。**
            //
            // 手持空桶时客户端 `CrossPortalPick` 会用 `SOURCE_ONLY` 拾取液体源，上报的是水面那一格；
            // 服务端若只按 NONE 复核，这条射线会穿过水打到水底 → realPos != pos → 整条交互被
            // 静默丢弃（实机表现：隔着门舀水毫无反应，只有开 crossPortalDebug 才看得到
            // ray-target-mismatch）。
            //
            // 但**不能**把第一遍直接换成 SOURCE_ONLY：那样「瞄着水底那格沙」会变成命中水，
            // 把现在已经可用的浅水舀取一起打断。所以只能是**追加**一个候选，不是替换模式。
            //
            // 安全性：第二遍仍是同一条射线（同 from/to/长度），SOURCE_ONLY 只在「射线最先遇到的
            // 就是液体源」时才返回它；中间隔着任何实心方块时两遍给出的都是那个实心方块。
            // 换句话说接受面是原来那个集合的**超集**，新增的部分只可能是液体源方块。
            BlockHitResult fluid = level.clip(new ClipContext(from, to, ClipContext.Block.OUTLINE,
                    ClipContext.Fluid.SOURCE_ONLY, player));
            if (fluid.getType() == HitResult.Type.BLOCK && fluid.getBlockPos().equals(pos)) {
                real = fluid;
            }
        }
        if (real.getType() != HitResult.Type.BLOCK) {
            return false;
        }
        BlockPos realPos = real.getBlockPos();
        if (!realPos.equals(pos)) {
            // **多格方块（门）的上下半格宽容。**
            //
            // 门有两格高，客户端远端快照与服务端各算一次 clip，可能一个命中下半格、
            // 一个命中上半格（尤其门刚被打开、远端快照还差一 tick 时，outline 盒子本身都不同）。
            // 严格相等会把这类交互整条丢掉——而 `DoorBlock#useWithoutItem` 本来就是
            // 用 `HALF` 反查另一半、对整扇门生效，命中哪一半没有语义差别。
            // 所以只要「同一方块类型 + 同 X/Z + Y 相差 1」就接受，交给下面继续校验面。
            var claimed = level.getBlockState(pos);
            var actual = level.getBlockState(realPos);
            if (claimed.getBlock() != actual.getBlock()
                    || !claimed.hasProperty(net.minecraft.world.level.block.state.properties.BlockStateProperties.HALF)
                    || realPos.getX() != pos.getX() || realPos.getZ() != pos.getZ()
                    || Math.abs(realPos.getY() - pos.getY()) != 1) {
                return false;
            }
        }
        // 朝向也要校验，不能只校验坐标。命中面完全由客户端决定，而它决定的是「楼梯朝哪转、
        // 箱子/活塞/拉杆/告示牌朝哪边、火把贴哪一面」——只卡坐标等于把这几件事的裁决权交给客户端，
        // 而它们正是「过门后朝向错」类缺陷的唯一来源。这里用同一条服务端射线复核，代价是每次交互多一次 clip。
        if (real.getDirection() == face) {
            return true;
        }
        // 面不一致时的宽容**只给「useWithoutItem 完全不读命中面」的方块**。
        //
        // 门 / 活板门 / 栅栏门被右键时只是切换 OPEN/POWERED，
        // `DoorBlock#useWithoutItem`、`TrapDoorBlock#useWithoutItem`、
        // `FenceGateBlock#useWithoutItem` 的实现里都没有读过 hit 的 Direction。
        // 它们的 outline 又随 OPEN/FACING/HINGE 变化（且门还分上下半格），
        // 客户端远端快照与服务端各算一次 clip 时最容易在这一类方块上分歧——
        // 而分歧的代价是整条交互被静默丢弃（实机表现：拉杆按钮有声音、门类完全没有）。
        //
        // 反过来说，楼梯/箱子/活塞/拉杆/告示牌/火把这些**朝向由命中面决定**的方块
        // 仍然必须严格匹配，否则就是把「过门后朝向错」的裁决权交回客户端。
        var state = level.getBlockState(pos);
        return state.getBlock() instanceof net.minecraft.world.level.block.DoorBlock
                || state.getBlock() instanceof net.minecraft.world.level.block.TrapDoorBlock
                || state.getBlock() instanceof net.minecraft.world.level.block.FenceGateBlock;
    }

    /**
     * 执行一次已经通过校验的交互。
     *
     * <p>外层 try/catch 兜住第三方方块/物品实现抛出的运行时异常：这条路径由网络包驱动，
     * 异常一旦冒到包处理层，轻则这次交互丢失，重则把玩家踢下线。
     */
    private static void execute(ServerPlayer player, CrossPortalInteractPayload payload, Resolved resolved) {
        ServerLevel target = resolved.level();
        CrossPortalRay.Hit hit = resolved.hit();
        // 出口方向只取一次：CrossPortalRay.Hit 的访问器每次返回副本，
        // 这条路径每 tick 都可能被调到，反复取会在热路径上白分配。
        // 它同时充当"过门之后"的朝向来源与桶支持类重算视线的输入。
        Vector3d exitDirection = hit.exitDirection();
        BlockPos pos = payload.pos();
        // 命中点来自 payload（已夹到 [0,1]）：方块内部位置决定半砖朝向、告示牌贴哪一面等细节，
        // 只用方块坐标会让服务端永远按"方块中心"处理，表现为过门后放置朝向偏一格。
        BlockHitResult hitResult = new BlockHitResult(
                new Vec3(pos.getX() + payload.hitX(), pos.getY() + payload.hitY(), pos.getZ() + payload.hitZ()),
                payload.face(), pos, false);
        InteractionHand hand = payload.offhand() ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
        ItemStack stack = player.getItemInHand(hand);
        int beforeMenu = player.containerMenu.containerId;
        boolean acted = false;
        try {
            if (payload.place()) {
                // 上下文必须在这里建：幂等闸要读的 replaceClicked 就是构造期算出来的那一个，
                // 而下面 place(...) 用的也正是同一份上下文（真实落点与朝向都取自它）。
                CrossPortalPlaceContext context = new CrossPortalPlaceContext(target, player, hand, stack,
                        hitResult, exitDirection);
                // 真实落点：replaceClicked 为 false 时它是 pos.relative(face)，与 payload.pos() 不是同一格。
                BlockPos landing = context.getClickedPos();
                // 幂等闸 1：客户端以为「往这一格放」，服务端却看到这一格**已经被实心方块占住** ——
                // 这个包是过期/重复的（第一次放置已经落下去了）。放行会让 BlockItem#place 顺延到
                // pos.relative(face)，表现为「一次点击多放一块、还往前一格」。
                //
                // 判据刻意用 canOcclude() 而不是只判 replacingClickedOnBlock()：后者对
                // .noOcclusion() 的方块（玻璃板、铁栏杆、锁链、梯子、活板门、灯笼、炼药锅等）也返回 false，
                // 而「贴着玻璃板的面放一块」在原版是合法且常用的——那样收窄会把正常玩法一起挡掉。
                // 真正要挡的只有「这一格已经站着一个实心方块」，那时相邻格落块才是 bug。
                // 空手不判：那时 place 本来就什么都不做，记一条「被丢弃」只会污染日志。
                if (!stack.isEmpty() && !context.replacingClickedOnBlock()
                        && target.getBlockState(pos).canOcclude()) {
                    debug("{} cross-portal place dropped: player={} pos={} face={} landing={} tick={} "
                                    + "(target no longer replaceable)",
                            AeroPortals.MODID, player.getUUID(), pos, payload.face(), landing,
                            target.getGameTime());
                    return;
                }
                // 幂等闸 2：真实落点这一格刚被我们自己改过 —— 同一个右键的第二个包（或网络重放）
                // 无论把命中面算成什么，落点都会回到这一格，按落点去重才拦得住。
                if (!stack.isEmpty() && isDuplicatePlacement(player, landing)) {
                    debug("{} cross-portal place dropped: player={} landing={} tick={} (duplicate landing)",
                            AeroPortals.MODID, player.getUUID(), landing, target.getGameTime());
                    return;
                }
                boolean placed = place(target, stack, context);
                if (placed) {
                    // 只记「真的放下去了」的那一次：被 canPlace / 碰撞 / 附着条件挡回来的失败点击
                    // （火把贴不住、花种在石头上）必须允许玩家立刻重试同一格同一面。
                    rememberPlacement(player, landing);
                    debug("{} cross-portal place ok: player={} clicked={} landing={} face={} stack={} dim={} tick={}",
                            AeroPortals.MODID, player.getUUID(), pos, landing, payload.face(), stack.getItem(),
                            target.dimension().location(), target.getGameTime());
                }
                acted = placed;
            } else {
                InteractionResult result = interact(target, player, hand, stack, hitResult, hit, exitDirection);
                // **双手回退**（原版 Minecraft#startUseItem 的 for 循环）。
                //
                // 原版对两只手各调一次 useItemOn：返回 PASS 时**不 return**，继续试另一只手；
                // 只有 FAIL 才终止。我们每次只收到一只手（客户端上报 offhand），
                // 少了这一圈，「主手拿方块、副手拿骨粉」这类组合隔门时就是完全没反应。
                // 放置分支刻意不换手：BlockItem#place 只返回 FAIL 或 sidedSuccess，
                // 原版在那条路上也不会换手重试。
                if (CrossPortalUsePolicy.shouldTryOffHand(result,
                        !player.getItemInHand(InteractionHand.OFF_HAND).isEmpty())) {
                    InteractionHand offHand = InteractionHand.OFF_HAND;
                    ItemStack offStack = player.getItemInHand(offHand);
                    InteractionResult offResult = interact(target, player, offHand, offStack, hitResult, hit,
                            exitDirection);
                    debug("{} cross-portal offhand-fallback: player={} item={} mainResult={} offResult={}",
                            AeroPortals.MODID, player.getUUID(), offStack.getItem(), result, offResult);
                    if (offResult.consumesAction()) {
                        // 只有副手真的做成了才换：挥手要挥"真正成功的那只手"，
                        // 副手 PASS 时 acted 本来就是 false，换不换都不挥手。
                        result = offResult;
                        hand = offHand;
                        stack = offStack;
                    }
                }
                acted = result.consumesAction();
                if (acted) {
                    debug("{} cross-portal interact ok: player={} pos={} face={} stack={} hand={} dim={} tick={}",
                            AeroPortals.MODID, player.getUUID(), pos, payload.face(), stack.getItem(), hand,
                            target.dimension().location(), target.getGameTime());
                }
            }
        } catch (RuntimeException failure) {
            AeroPortals.LOGGER.warn("{} cross-portal interaction failed at {} in {}: {}",
                    AeroPortals.MODID, pos, target.dimension().location(), failure.toString());
        } finally {
            // **容器会话登记必须在 finally 里，不能放在 try 之后。**
            //
            // 原因：`useWithoutItem` 内部 `ServerPlayer#openMenu` 的执行顺序是
            // `createMenu`（箱子音在这里响）→ 发 `ClientboundOpenScreenPacket` → `initMenu`
            // → `containerMenu = menu` → 抛 `PlayerContainerEvent.Open`。
            // 最后那一步是**外部监听器**，加上 `ChestBlock` 自己的 `awardStat` /
            // `angerNearbyPiglins`，都可能抛 RuntimeException。
            // 一旦在 `containerMenu` 已经换成新菜单之后抛出，原先的 `catch` 会直接 return、
            // 跳过登记 → 下一 tick `ServerPlayer#tick` 的 `!containerMenu.stillValid(this)`
            // 立刻 `closeContainer()`。实机表现就是「箱子打开音效有、界面闪一下就关」，
            // 而且日志里只有一条 warn —— 极难归因。
            //
            // `containerMenu.containerId != beforeMenu` 这个判据本身是可靠的：
            // `containerCounter` 只在 1..100 循环，而 `inventoryMenu` 的 id 恒为 0。
            boolean menuOpened = player.containerMenu.containerId != beforeMenu;
            if (menuOpened) {
                // 400 tick ≈ 20 秒；每次 stillValid 命中都会续期，见 CrossPortalContainerSession
                CrossPortalContainerSession.remember(player, target.dimension(), pos,
                        CrossPortalContainerSession.DEFAULT_TICKS);
                debug("{} cross-portal container session registered: player={} pos={} dim={} "
                                + "containerId={} before={} tick={}",
                        AeroPortals.MODID, player.getUUID(), pos, target.dimension().location(),
                        player.containerMenu.containerId, beforeMenu, target.getGameTime());
            }
            // 挥手是给<b>其他玩家</b>看的表现：原版只在 consumesAction 时挥，
            // 这里把"打开了容器"也算上，否则隔门开箱子在别人眼里完全没有动作。
            // 用的是**真正做成事的那只手**（可能是副手）。
            if (acted || menuOpened) {
                player.swing(hand, true);
            }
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
     * <p>落点必须问上下文（{@link CrossPortalPlaceContext#getClickedPos()}），不能问命中坐标：
     * 命中坐标永远是被点的那一格，而 {@code replaceClicked} 为 {@code false} 时上下文给出的落点是
     * {@code pos.relative(face)}。用命中坐标做 before/after 比较，真实落点那次变化就比不出来，
     * {@code sendBlockUpdated} 也不会发，表现为「门内画面里那一格没变」。
     * 上下文由调用方建好传进来，是为了让幂等闸与真正的 {@code place} 读同一份 {@code replaceClicked}。
     *
     * <p>创造模式的数量复原<b>不在本方法里</b>：{@link #useOnBlock} 的 try/finally 已经覆盖了整段，
     * 两处都写会在嵌套调用里互相覆盖上一层的复原值，反而更脆。
     *
     * @return 是否真的做了事（决定要不要挥手）
     */
    private static boolean place(ServerLevel level, ItemStack stack, CrossPortalPlaceContext context) {
        if (stack.isEmpty()) {
            return false;
        }
        BlockPos pos = context.getClickedPos();
        BlockState before = level.getBlockState(pos);
        // 消耗前先记下物品：`consume`/`shrink` 之后 `stack.getItem()` 会变成 AIR。
        Item itemBefore = stack.getItem();
        InteractionResult result = useOnBlock(context, stack);
        swapSolidBucketIfNeeded(context, stack, itemBefore, result);
        BlockState after = level.getBlockState(pos);
        if (!after.equals(before)) {
            // 交给原版广播（ServerLevel 会发 ClientboundBlockUpdatePacket，同时喂给
            // RemoteViewBlockWatcher 的 setBlockState 注入点）。不手动 setBlock。
            level.sendBlockUpdated(pos, before, after, 3);
        }
        return result.consumesAction();
    }

    /**
     * 「把手里的物品用在这一格上」的唯一入口（放置分支与交互分支的第 4 步共用）。
     *
     * <h2>为什么参数类型是 {@link UseOnContext} 而不是放置上下文</h2>
     * <p>两条分支需要的上下文语义<b>相反</b>：方块物品要 {@link BlockPlaceContext}
     * （{@code getClickedPos()} 在 {@code replaceClicked == false} 时是命中格的相邻格，即真实落点），
     * 其余物品要 plain {@link UseOnContext}（{@code getClickedPos()} = 命中格本身）。
     * 用父类型接住两者、再在方法内按 {@code instanceof} 分流，可以让"创造模式数量复原"这一段只写一次，
     * 而不是在每个调用点各抄一份 try/finally。
     *
     * <h2>为什么不再兜一次 {@code Item#useOn}</h2>
     * <p>旧实现里 {@code stack.useOn} 返回 {@code PASS} 之后又调了一次 {@code item.useOn}，
     * 理由是"某个实现只覆写了 Item 侧"。但原版从不重复调用，而重复会让 PASS 型实现被求值<b>两次</b>：
     * PASS 型实现内部通常要先做判定（读方块状态、试生成实体、算流体范围），
     * 求值两次最坏的结果是"第一次已经改了一半、第二次再改一遍"。
     * 而 {@code ItemStack#useOn} 在服务端本来就会转进 NeoForge 的
     * {@code CommonHooks#onPlaceItemIntoWorld}，那里最终调用的就是 {@code item.useOn(context)}——
     * 这层覆盖早就存在，兜底那一行是纯粹的重复。
     *
     * <h2>为什么数量复原用 hasInfiniteMaterials</h2>
     * <p>原版 {@code ServerPlayerGameMode#useItemOn} 在创造模式下会先记数量再复原
     * （{@code int i = stack.getCount(); ...; stack.setCount(i);}），否则隔门放置会真的消耗物品，
     * 而创造背包不会自动补回来。判据取 {@code hasInfiniteMaterials()} 而不是 {@code isCreative()}：
     * 前者是原版"无限材料"的统一判据，后者只是它的一种常见来源。
     *
     * <p>耐久<b>不</b>在这里复原，调用方也绝不该复原：{@code ItemStack#hurtAndBreak} 内部
     * 已经用 {@code hasInfiniteMaterials()} 挡住了伤害值累加，外层再"补"一次会把玩家
     * 本来就该掉的耐久一并抹掉。真正需要外层兜的只有 {@code count}
     * （{@code BoneMealItem} / {@code HoneycombItem} / {@code SpawnEggItem} 用的是裸 {@code shrink(1)}）。
     */
    private static InteractionResult useOnBlock(UseOnContext context, ItemStack stack) {
        ServerPlayer player = context.getPlayer() instanceof ServerPlayer serverPlayer ? serverPlayer : null;
        int infiniteCount = player != null && player.hasInfiniteMaterials() ? stack.getCount() : -1;
        try {
            if (context instanceof BlockPlaceContext placeContext && stack.getItem() instanceof BlockItem blockItem) {
                return blockItem.place(placeContext);
            }
            // 非方块物品走原版 ItemStack#useOn：服务端会转进 onPlaceItemIntoWorld，
            // 顺带保住 UseItemOnBlockEvent 与冒险模式的 CAN_PLACE_ON 判定。
            // 方块物品却拿到非放置上下文时也落在这里：不会崩，只是朝向退回原版语义。
            return stack.useOn(context);
        } finally {
            if (infiniteCount >= 0) {
                stack.setCount(infiniteCount);
            }
        }
    }

    /**
     * **SolidBucketItem 的「换空桶」要在这里补一次。**
     *
     * <p>那段逻辑写在 {@code SolidBucketItem#useOn} 里（{@code super.useOn(ctx)} 之后调
     * {@code BucketItem.getEmptySuccessItem}），而我们两条分支调的都是 {@code BlockItem#place}
     * 或 {@code ItemStack#useOn}（对 BlockItem 会走 {@code place}）——那段被绕过。
     * 生存模式的后果是「细雪放出去了、桶凭空消失、手上没有空桶」。
     *
     * <p><b>为什么放在这里而不是某一条分支里</b>：{@code payload.place()} 为 true 时走
     * {@code place(...)}，为 false 时走 {@code interact(...)} 的第 ④ 步——对着<b>实心面</b>
     * 右键细雪桶时恰恰是后者（那一格不可替换，{@code isPlacement} 为 false）。
     * 只补在 {@code place(...)} 里会漏掉实心面这一半。
     *
     * <p><b>为什么必须在 {@code useOnBlock} 之外</b>：它内部的 finally 会 {@code setCount}
     * 复原创造模式的数量，而换桶会把 {@code stack} 换成一个新堆——两者作用在同一对象上会互相踩。
     * 也不能放进 finally：那样 FAIL 时也会换桶。
     *
     * <p>创造模式不需要特判：{@code getEmptySuccessItem} 在 {@code hasInfiniteMaterials()} 时
     * 原样返回手里的堆，{@code setItemInHand} 是同一对象的空操作。
     */
    private static void swapSolidBucketIfNeeded(UseOnContext context, ItemStack stack,
                                               Item itemBefore, InteractionResult result) {
        // **必须用调用前捕获的 item，不能读 stack.getItem()。**
        // 生存模式下 `BlockItem#place` 已经 `consume(1)` 把 count 打到 0，
        // 而 `ItemStack#getItem()` 对空栈返回 `Items.AIR` —— 那时判 `instanceof SolidBucketItem`
        // 恒为 false，于是「生存丢桶」这条根本没被修掉（创造模式因为 count 被复原才看起来正常）。
        if (!result.consumesAction()
                || !(itemBefore instanceof net.minecraft.world.item.SolidBucketItem)) {
            return;
        }
        var contextPlayer = context.getPlayer();
        if (contextPlayer != null) {
            contextPlayer.setItemInHand(context.getHand(),
                    net.minecraft.world.item.BucketItem.getEmptySuccessItem(stack, contextPlayer));
        }
    }

    /**
     * 交互分支：完整照搬原版 {@code ServerPlayerGameMode#useItemOn} 的四步顺序。
     *
     * <p>顺序不能改：
     * <ol>
     *   <li>{@code onItemUseFirst}：物品优先（打火石、扳手这类"先于方块"的物品）；</li>
     *   <li>{@code BlockState#useItemOn}：方块自己的右键逻辑（工作台、熔炉、拉杆、门）；</li>
     *   <li>{@code useWithoutItem}：只在主手且方块把上一步"让回默认交互"时（箱子、告示牌）；</li>
     *   <li>{@code useOn}：方块没接住时交给物品（骨粉、锄头、刷子、方块物品的贴面放置）。</li>
     * </ol>
     * 漏掉第 4 步的后果是"隔着门用打火石点不着火"——这类交互全都落在物品侧。
     *
     * <h2>为什么第 1 步必须换成目标维度上下文</h2>
     * <p>{@link UseOnContext} 的 3 参构造器把 {@code level} 写死成 {@code player.level()}，
     * 也就是<b>源维度</b>。第三方模组的 {@code onItemUseFirst} 普遍会拿 {@code context.getLevel()}
     * 去读方块、取方块实体、生成实体——传源维度等于让它在<b>错误的世界</b>里操作同一组坐标：
     * 读到的方块是门这边的，写下去的也落在门这边，而且不报错。所以第 1 步起就必须是
     * {@link CrossPortalUseOnContext}（5 参，level = 目标维度）。
     *
     * <h2>为什么第 4 步对非方块物品反而不能用放置上下文</h2>
     * <p>{@link BlockPlaceContext#getClickedPos()} 在 {@code replaceClicked == false} 时返回
     * {@code relativePos = hit.getBlockPos().relative(hit.getDirection())}，而原版第 4 步传的是
     * plain {@link UseOnContext}（{@code getClickedPos()} = 命中格本身）。两者<b>差一格</b>：
     * 骨粉会撒到相邻的草方块上、斧头给相邻原木去皮、锹去灭相邻的火、刷怪蛋生成在相邻格——
     * 全部失败或落在错误位置。方块物品相反，它要的正是 {@code relativePos} 语义
     * （"往这一格的哪一面放"），所以只有它走 {@link CrossPortalPlaceContext}。
     *
     * <h2>为什么要有潜行让渡</h2>
     * <p>原版 {@code ServerPlayerGameMode} 在「潜行 + 手上有物品 + 手上物品不声明
     * {@code doesSneakBypassUse}」时跳过第 2/3 步，直接进第 4 步。少了它，
     * 「隔门潜行右键箱子」会变成开箱，而不是"贴着箱子放方块"——
     * 而潜行右键正是玩家表达"我要放置、不要交互"的唯一手势。
     * 判定逐字照抄原版：{@code flag = 主手非空 || 副手非空}，
     * {@code skip = isSecondaryUseActive() && flag && !(主手 bypass && 副手 bypass)}。
     * 两只手都要看：原版读的是玩家<b>整副手</b>而不是"这次传入的那只手"。
     *
     * <h2>为什么桶要单独处理</h2>
     * <p>{@code BucketItem} 在 1.21.1 <b>没有</b> {@code useOn}：它的全部逻辑在
     * {@code use(Level, Player, InteractionHand)} 里，内部用
     * {@code Item#getPlayerPOVHitResult} 按<b>玩家真实眼位</b>在<b>传入的 level</b> 里重新 clip。
     * 也就是说：传源维度它舀门这边的水，传目标维度它按源维度眼位去 clip 目标维度——
     * 两边都不对。真正的做法是按出口射线在目标维度重建一次命中（见 {@link CrossPortalBucketSupport}），
     * 所以它既不属于第 4 步（{@code useOn} 对它恒为 PASS），也不能走原版 {@code useItem} 兜底。
     *
     * @return 原版语义的交互结果；调用方据此决定是否换手、是否挥手
     */
    private static InteractionResult interact(ServerLevel level, ServerPlayer player, InteractionHand hand,
                                             ItemStack stack, BlockHitResult hitResult, CrossPortalRay.Hit hit,
                                             Vector3d rotatedLook) {
        // ① 目标维度上下文：第 1 步与第 4 步共用同一份，避免两处算出不同的 clickedPos。
        CrossPortalUseOnContext useCtx = new CrossPortalUseOnContext(level, player, hand, stack, hitResult, rotatedLook);
        InteractionResult first = stack.onItemUseFirst(useCtx);
        if (first != InteractionResult.PASS) {
            return first;
        }
        BlockPos pos = hitResult.getBlockPos();
        BlockState state = level.getBlockState(pos);
        // ② 潜行让渡：与原版逐字一致（主手/副手都要看，bypass 判定两只手都成立才让渡）。
        boolean mainEmpty = player.getMainHandItem().isEmpty();
        boolean offEmpty = player.getOffhandItem().isEmpty();
        boolean skipBlockSteps = player.isSecondaryUseActive()
                && (!mainEmpty || !offEmpty)
                && !(player.getMainHandItem().doesSneakBypassUse(level, pos, player)
                        && player.getOffhandItem().doesSneakBypassUse(level, pos, player));
        if (!skipBlockSteps) {
            ItemInteractionResult blockResult = state.useItemOn(stack, level, player, hand, hitResult);
            if (blockResult.consumesAction()) {
                // 用 result() 而不是硬写 SUCCESS：CONSUME / CONSUME_PARTIAL 的"不挥手"语义
                // 也要一起带出去，否则调用方会把一次消耗型交互当成成功挥手。
                return blockResult.result();
            }
            if (blockResult == ItemInteractionResult.PASS_TO_DEFAULT_BLOCK_INTERACTION
                    && hand == InteractionHand.MAIN_HAND) {
                InteractionResult withoutItem = state.useWithoutItem(level, player, hitResult);
                if (withoutItem.consumesAction()) {
                    return withoutItem;
                }
            }
        }
        if (stack.isEmpty() || player.getCooldowns().isOnCooldown(stack.getItem())) {
            return InteractionResult.PASS;
        }
        // ③ 桶：没有 useOn，必须在目标维度按出口射线重算一次命中。
        if (stack.getItem() instanceof BucketItem) {
            // 记下用之前的物品：桶的两种结局恰好可以靠它区分——
            // 装水/装岩浆是 bucket → water_bucket（picked），倒水是 water_bucket → bucket（emptied）。
            Item before = stack.getItem();
            boolean used = CrossPortalBucketSupport.tryUse(player, hand, stack, level, hit, rotatedLook);
            debug("{} cross-portal bucket: player={} hand={} item={} after={} hitPos={} face={} used={}",
                    AeroPortals.MODID, player.getUUID(), hand, before, stack.getItem(), pos,
                    hitResult.getDirection(), used);
            if (used) {
                return InteractionResult.SUCCESS;
            }
        }
        // ④ 第 4 步：方块物品要放置上下文（relativePos 语义），其余物品要命中格语义。
        UseOnContext itemCtx = stack.getItem() instanceof BlockItem
                ? new CrossPortalPlaceContext(level, player, hand, stack, hitResult, rotatedLook)
                : useCtx;
        Item itemBefore = stack.getItem();
        InteractionResult result = useOnBlock(itemCtx, stack);
        swapSolidBucketIfNeeded(itemCtx, stack, itemBefore, result);
        debug("{} cross-portal useOn: player={} item={} hand={} hitPos={} face={} ctx={} result={}",
                AeroPortals.MODID, player.getUUID(), stack.getItem(), hand, pos, hitResult.getDirection(),
                itemCtx.getClass().getSimpleName(), result);
        // ⑤ 骨粉 / 蜜脾的反馈**只**由 `levelEvent` 产生（粒子和音效都在那一个包里），
        //
        // 而 `ServerLevel#levelEvent` 的 broadcast 既排除操作者本人、又要求同维度
        //（`PlayerList#broadcast` 的两条过滤）→ 跨维度时源侧声音带粒子全丢，
        // 实机表现就是「隔门右键骨粉毫无反应」。`CrossPortalSoundForwarder` 挂的是
        // `PlayLevelSoundEvent`，这条路根本不经过它，所以必须显式补发。
        //
        // 只在 `consumesAction()` 时发：骨粉/蜜脾都只在**真正成功**时返回 CONSUME/SUCCESS，
        // 所以不会给「这一下没用上」凭空配音。
        //
        // 刻意**不**处理锹的 1009：压路和灭火返回同一种结果，无法从返回值区分，
        // 补发会在压路时多出一声「灭火」，比缺一声更糟。
        if (result.consumesAction()) {
            // 同样必须用消耗前捕获的物品：生存模式下骨粉/蜜脾此刻已是空栈（getItem() 返回 AIR）。
            int levelEvent = levelEventFor(itemBefore);
            if (levelEvent >= 0) {
                CrossPortalSoundForwarder.forwardLevelEvent(level, player, levelEvent, pos,
                        levelEvent == 1505 ? 15 : 0);
            }
        }
        return result;
    }

    /**
     * 哪些物品的反馈走 {@code levelEvent}（而不是 {@code playSound}），需要显式补发。
     *
     * <p>数值与 data 均抄自原版调用点，不是猜的：
     * <ul>
     *   <li>1505 + data 15：{@code BoneMealItem}（粒子数与音效都在客户端 {@code LevelRenderer} 的 case 1505 里）；</li>
     *   <li>3003 + data 0：{@code HoneycombItem}（涂蜡/除蜡，音效在 case 3003）。</li>
     * </ul>
     *
     * @return 事件 id；{@code -1} 表示这个物品不需要补发
     */
    private static int levelEventFor(Item item) {
        if (item instanceof net.minecraft.world.item.BoneMealItem) {
            return 1505;
        }
        if (item instanceof net.minecraft.world.item.HoneycombItem) {
            return 3003;
        }
        return -1;
    }

    private static Vector3d toVector(Vec3 vec) {
        return new Vector3d(vec.x, vec.y, vec.z);
    }

    private static Vec3 toVec(Vector3d vec) {
        return new Vec3(vec.x, vec.y, vec.z);
    }
}

package com.aeroportal.block;

import com.aeroportal.item.PortalConnectorItem;
import com.aeroportal.item.PortalConnectorState;
import com.aeroportal.portal.PortalDoorGeometry;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalLinkBuilder;
import com.aeroportal.portal.PortalLinkManager;
import com.aeroportal.portal.PortalRemovalService;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.ItemInteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3d;

/**
 * 传送门门框方块。
 *
 * <p>职责：配合「传送门连接器」采集角点、校验它们能围出一个竖直矩形，
 * 再把两扇门框翻译成两侧 {@link PortalEndpoint} 交给 {@link PortalLinkManager} 建门。
 *
 * <p>本类只覆盖"按方块内腔开洞"这一条路径（几何对齐方块、必然是竖直平面）。
 * 任意平面、任意位置的门靠自由点路径（三个点 + 视线定平面），见
 * {@link com.aeroportal.portal.PortalPlaneMath}；那条路径不需要任何方块。
 *
 * <p>建门本身不在这里实现：{@code PortalLinkManager} 持有服务器实例和存档数据
 * （{@code PortalSavedData}），方块只负责把"玩家选中的几何"翻译成端点。
 *
 * <h2>为什么是"每个维度各一扇门框，再配对"，而不是"两个角点跨维度"</h2>
 *
 * <p>一个角点是<b>一个方块</b>，它单独无法定义矩形：宽、高、竖直平面的朝向都要靠第二个角点才确定。
 * 所以"主世界选 A、下界选 B"这种两角点跨维度的模型在几何上不成立——两点的差值在下界没有意义。
 * 能成立的模型只有一种：<b>每个维度各自选一对角点，得到一扇门框；再把两扇门框配对</b>。
 * 因此每把连接器最多持有一扇"已记录待配对"的门（{@link PortalDoorGeometry}）和一扇"刚完成、等确认"的门。
 *
 * <h2>状态机（门框路径；全部由「手持连接器 + 右键门框方块」驱动）</h2>
 *
 * <pre>
 * 每个维度内：右键 1 次 → 角点 A；右键对角位置 → 该维度的门框完成（几何在此刻算好并记住）
 * 第一扇完成 → awaiting（提示去另一个维度）
 * 第二扇完成（维度不同于 awaiting）→ fresh（提示潜行右键配对）
 * 同一维度重选 → 覆盖 awaiting 并作废 fresh（否则下次配对的会是新门 + 一张过期门）
 * 潜行右键（任意位置）→ awaiting + fresh 都在则建门；只有一半则提示缺什么（状态保留）
 * </pre>
 *
 * <p>已知取舍：同一维度里完成第二扇门会被当成"重选"覆盖掉前一扇，所以<b>两扇门必须分属两个不同维度</b>。
 * 同维度内无法用一个右键区分"重选"与"建第二扇门"，硬区分只会让误操作变得不可预测；
 * 将来若要支持同维度两地点相连，应当加显式的第三个槽位，而不是复用这两个槽位的语义。
 *
 * <p>潜行右键之所以承担"确认配对"而不是"取消选择"，是因为建门是一次不可撤销的副作用，
 * 值得多一次显式确认；取消的入口是左键（撤销一步）与潜行左键（清空）。
 *
 * <p><b>注意潜行右键不会进到本类</b>：原版在潜行时会跳过方块的 {@code useItemOn}
 * 直接调用物品的 {@code Item#useOn}（{@code doesSneakBypassUse} 对普通物品返回 false）。
 * 因此"确认配对"的实现不在这个方块里，而在 {@code PortalConnectorItem#useOn} →
 * {@link com.aeroportal.portal.PortalLinkBuilder#confirm}；本类只负责"非潜行点方块"这条路径。
 *
 * <h2>与自由点路径的关系</h2>
 *
 * <p>不依赖门框方块的三点路径在 {@link com.aeroportal.item.PortalPointSelection}（客户端发点、
 * 服务端推进状态），两条路径在"一扇门完成"之后完全合流：
 * 都写进同一份 {@link PortalConnectorState}，都用 {@link PortalLinkBuilder} 配对建门。
 * 因此门框方块<b>不再是唯一入口</b>，它只是"按方块内腔精确切矩形"的那条快捷路径。
 *
 * <p>失败一律保留已选状态：玩家重试的最小代价是"再点一次对角位置"或"再潜行一次"，
 * 而不是重选两个维度的四个角点。真正清空只发生在建门成功之后。
 *
 * <h2>状态存在哪里：物品自己的数据组件</h2>
 *
 * <p>选择状态<b>不在本类里</b>，也不在任何静态表里，而是写在玩家手里那一个
 * {@code ItemStack} 的数据组件上（{@link com.aeroportal.registry.ModDataComponents#CONNECTOR_STATE}）。
 * 旧实现按玩家 UUID 存一张静态 {@code Map}，于是同一个人的两把连接器共用一份选点；
 * 还必须在玩家登出时手工回收那条 UUID 记录，否则服务端内存随登出玩家数线性增长。
 * 现在这两个问题都不存在：状态的键是物品实例，物品的存活由物品栏/掉落物/存档负责。
 *
 * <p>本类因此每次右键只做三件事：从 {@code stack} 读状态、跑状态机、把新状态整份写回 {@code stack}。
 * 状态类型是不可变的 record，且每次整份覆盖，"改了内存却忘了落盘"这类漏写不会发生
 * （旧实现里状态是共享引用，反而不会有这种错；换存储方式才需要防的正是它）。
 */
public class PortalFrameBlock extends Block {

    /** 门宽按含两端方块计，1 宽对应只有一列门框方块的窄门。 */
    public static final int MIN_WIDTH = 1;
    public static final int MAX_WIDTH = 21;

    /** 门高按含两端方块计；1 高的"门"没有可站立的通道，所以下限是 2。 */
    public static final int MIN_HEIGHT = 2;
    public static final int MAX_HEIGHT = 21;

    public PortalFrameBlock(BlockBehaviour.Properties properties) {
        super(properties);
    }

    /**
     * 门框方块被破坏时联动注销传送门。
     *
     * <p><b>为什么挂在 {@code playerWillDestroy} 而不是 {@code onRemove}：</b>后者会在区块卸载、
     * 结构覆盖、世界编辑等所有"方块消失"的路径上触发，而那些路径并不意味着玩家拆了这扇门；
     * 前者只在玩家（含创造模式）真正破坏方块时调用，语义正好是"这扇门被拆了"。
     *
     * <p><b>为什么删整组而不是单侧：</b>方块没了，这扇门的实体门框就不存在了。
     * 只删一侧会留下一条"能进去、但对面没有门"的单向通道，玩家会以为门没拆干净。
     *
     * <p>判定口径见 {@link PortalRemovalService#removeTouching}：门面矩形（外扩半格）覆盖到这一格即算命中，
     * 因此门框上的任意一块都算"核心方块"——门框本身就是由这些方块围出来的，拆掉任何一块都不再闭合。
     */
    @Override
    public BlockState playerWillDestroy(Level level, BlockPos pos, BlockState state, Player player) {
        BlockState result = super.playerWillDestroy(level, pos, state, player);
        if (!level.isClientSide) {
            int removed = PortalRemovalService.removeTouching(level, pos);
            if (removed > 0) {
                com.aeroportal.AeroPortals.LOGGER.info(
                        "portal frame block broken at {}: deregistered {} portal(s)", pos, removed);
            }
        }
        return result;
    }

    @Override
    protected ItemInteractionResult useItemOn(ItemStack stack, BlockState state, Level level, BlockPos pos,
                                              Player player, InteractionHand hand, BlockHitResult hit) {
        // 1.21.1 的方块交互拆成 useItemOn（带物品）与 useWithoutItem；这里只在手持连接器时接管。
        // 用 instanceof 判定而不是比较注册实例：这里要知道的只是"它是不是连接器"，
        // 不必为此去碰 DeferredItem，也不必在客户端注册尚未就绪时依赖它。
        if (!(stack.getItem() instanceof PortalConnectorItem)) {
            // 不是连接器就交回原版：玩家手里拿着门框方块时应当照常放置新方块
            return ItemInteractionResult.PASS_TO_DEFAULT_BLOCK_INTERACTION;
        }
        // 客户端只负责摆手反馈，全部判定留在服务端，否则两边各弹一条提示会重影
        if (level.isClientSide) {
            return ItemInteractionResult.SUCCESS;
        }
        if (!(player instanceof ServerPlayer serverPlayer)) {
            return ItemInteractionResult.PASS_TO_DEFAULT_BLOCK_INTERACTION;
        }

        // 状态从**这一只手**的 stack 读：useItemOn 收到的 stack 就是被点击的那只手的物品，
        // 所以主手、副手、背包里另一把连接器各记各的。
        // 不要改成 player.getMainHandItem() 再取一次：玩家用副手点方块时会读到主手那把，
        // 表现为"副手选的点跑到主手去了"，而且两边状态会互相覆盖。
        PortalConnectorState selection = PortalConnectorItem.stateOf(stack);

        // 这里**没有**"潜行右键 = 确认配对"分支，不是因为不需要，而是因为它永远到不了这里：
        // 原版 MultiPlayerGameMode#performUseItemOn / ServerPlayerGameMode#useItemOn 里，
        // 潜行时会跳过方块的 useItemOn 直接调用物品的 Item#useOn
        // （flag1 = isSecondaryUseActive() && flag，flag 来自 Item#doesSneakBypassUse，
        // 而连接器是普通 Item，该方法的默认实现返回 false）。
        // 旧代码把配对写在这个分支里，于是"潜行右键配对"这条路径一次都不会被执行。
        // 现在潜行入口在 PortalConnectorItem#useOn（按潜行状态发 confirm 包）。
        return selectCorner(serverPlayer, level.dimension(), pos, stack, selection);
    }

    /**
     * 非潜行右键：登记角点 / 完成本维度的那扇门。
     *
     * <p>失败分支一律保留已登记的内容：角点不清、已完成的门框不动，
     * 玩家换个对角点或换个维度就能继续，不用从零开始。
     *
     * <p>状态以参数传入、以整份写回结束（而不是就地修改），因为 {@code PortalConnectorState} 是不可变 record：
     * 忘了写回就等价于"什么都没发生"，不会留下改了一半的中间态。
     */
    private static ItemInteractionResult selectCorner(ServerPlayer player, ResourceKey<Level> dimension,
                                                      BlockPos pos, ItemStack stack,
                                                      PortalConnectorState selection) {
        // 换了维度：本维度的选点重新开始。已完成的门框故意保留——跨维度配对正是靠它。
        // 只在"确实登记过角点"时才需要作废：没角点时换维度不会留下任何过期数据。
        if (selection.cornerA() != null && !dimension.equals(selection.cornerDimension())) {
            selection = selection.withoutCorner();
        }

        // 状态 1：当前维度还没有角点 → 这一下成为角点 A
        if (selection.cornerA() == null) {
            PortalConnectorItem.setState(stack, selection.withCorner(dimension, pos));
            PortalLinkBuilder.tell(player, ChatFormatting.YELLOW,
                    "message.aeroportal.frame.first_corner", pos.toShortString());
            return ItemInteractionResult.SUCCESS;
        }

        // 同一个方块点两次：两个角点重合，宽高都会算成 0 或负数，永远围不出矩形。
        // 单独给一条提示，比让它掉进"尺寸不合法"里更好懂（那里会打印 0 宽 0 高，玩家会以为是 bug）。
        if (pos.equals(selection.cornerA())) {
            PortalLinkBuilder.tell(player, ChatFormatting.RED, "message.aeroportal.frame.same_point");
            return ItemInteractionResult.SUCCESS;
        }

        PortalDoorGeometry door = deriveDoor(player, dimension, selection.cornerA(), pos);
        if (door == null) {
            // 校验失败：角点保留、门框不登记，玩家换个对角点再点一次即可
            return ItemInteractionResult.SUCCESS;
        }

        // 本维度选点完成：状态推进（把半成品交接给门）+ 两条提示都在 PortalLinkBuilder 里，
        // 与自由点路径共用同一段逻辑。复制一份的话，第一次"只改了一边的提示文案"
        // 就会让两条入口的行为悄悄分叉。
        PortalLinkBuilder.recordDoor(player, stack, selection, door);
        return ItemInteractionResult.SUCCESS;
    }

    /**
     * 由同一维度内的两个对角角点推导一扇门框的几何；校验失败返回 {@code null}（并已向玩家发提示）。
     *
     * <p>几何在<b>这里</b>一次性算完并冻结：法向符号要用"建门那一刻玩家站哪一侧"，
     * 而配对时玩家已经跑到另一个维度，那个信息就丢了。
     */
    private static PortalDoorGeometry deriveDoor(ServerPlayer player, ResourceKey<Level> dimension,
                                                 BlockPos posA, BlockPos posB) {
        int dx = Math.abs(posB.getX() - posA.getX());
        int dy = Math.abs(posB.getY() - posA.getY());
        int dz = Math.abs(posB.getZ() - posA.getZ());

        // 门是竖直平面上的矩形：两个对角点若同时沿 X 和 Z 错开，矩形就没有唯一朝向，
        // 后续 PortalEndpoint 的 axisW/axisH 无法确定，所以这里直接拒绝。
        if (dx > 0 && dz > 0) {
            PortalLinkBuilder.tell(player, ChatFormatting.RED, "message.aeroportal.frame.not_coplanar");
            return null;
        }

        int outerWidth = Math.max(dx, dz) + 1; // 差值 +1 才是含两端的方块数
        int outerHeight = dy + 1;

        // 门面取门框的**内腔**，不是门框本身。
        // 门框方块是实心的，如果门面矩形覆盖了门框，实体永远走不过那面墙，
        // PortalCrossingDetector 一次都不会触发——门建出来是"看得见但进不去"。
        int width = outerWidth - 2;
        int height = outerHeight - 2;

        if (outerWidth < MIN_WIDTH || outerWidth > MAX_WIDTH
                || outerHeight < MIN_HEIGHT || outerHeight > MAX_HEIGHT
                || width < 1 || height < 2) {
            PortalLinkBuilder.tell(player, ChatFormatting.RED, "message.aeroportal.frame.size_out_of_range",
                    outerWidth, MIN_WIDTH, MAX_WIDTH, outerHeight, MIN_HEIGHT, MAX_HEIGHT);
            return null;
        }

        return geometryFor(dimension, posA, posB,
                new Vector3d(player.getX(), player.getY(), player.getZ()), player.getLookAngle());
    }

    /**
     * 由两个<b>已通过校验</b>的角点与建门时玩家所在位置推导门面几何（纯函数，供单测直接调用）。
     *
     * <p>从 {@link #deriveDoor} 里拆出来的唯一理由是<b>可测</b>：{@code deriveDoor} 需要
     * {@code ServerPlayer}，纯 JUnit 里造不出来，而"门平面落在门框层哪一面"恰恰是本类最容易
     * 悄悄写错、又最难靠肉眼发现的一处几何决策（见下面 {@code playerOnPositiveSide} 那段）。
     *
     * @param playerPos 建门那一刻玩家的位置；只用来定法向符号与门平面落面
     * @param look      玩家视线，仅用于 {@code dx == dz == 0} 的退化分支（正常路径已被尺寸校验拦住）；
     *                  可为 {@code null}
     */
    static PortalDoorGeometry geometryFor(ResourceKey<Level> dimension, BlockPos posA, BlockPos posB,
                                          Vector3d playerPos, Vec3 look) {
        int dx = Math.abs(posB.getX() - posA.getX());
        int dy = Math.abs(posB.getY() - posA.getY());
        int dz = Math.abs(posB.getZ() - posA.getZ());

        int width = Math.max(dx, dz) - 1;
        int height = dy - 1;

        // 矩形最小角：BlockPos 指向方块最小角（方块中心是 +0.5），
        // 所以取 min x/y/z 就是矩形的最小角，不需要再补偏移。
        // 内腔的最小角 = 门框最小角向内缩一格（水平方向缩在"铺开的那一轴"，竖直方向缩在 Y）
        boolean spansXForInset = dx > 0 || (dx == 0 && dz == 0);
        int minX = Math.min(posA.getX(), posB.getX()) + (spansXForInset ? 1 : 0);
        int minY = Math.min(posA.getY(), posB.getY()) + 1;
        int minZ = Math.min(posA.getZ(), posB.getZ()) + (spansXForInset ? 0 : 1);

        // 矩形沿哪个水平轴铺开：dx>0 说明它沿 X 展开，所在竖直平面就垂直于 Z，法向沿 ±Z；
        // dz>0 时同理法向沿 ±X。
        // 两个都为 0（只有一列门框方块）时平面上没有任何信息，退化成"门面正对玩家"：
        // 那种情况已被上面的尺寸校验挡住，这里保留分支只是防止将来放宽下限时算出 NaN 法向。
        boolean spansX;
        if (dx > 0) {
            spansX = true;
        } else if (dz > 0) {
            spansX = false;
        } else {
            spansX = look == null || Math.abs(look.z) >= Math.abs(look.x);
        }

        Vector3d axisH = new Vector3d(0.0, 1.0, 0.0);
        // axisW 先取「从最小侧指向最大侧」的正方向：这样 origin 落在最小角，
        // origin + width*axisW 正好到另一端，矩形和方块覆盖范围一一对应。
        Vector3d axisW = spansX ? new Vector3d(1.0, 0.0, 0.0) : new Vector3d(0.0, 0.0, 1.0);
        // 法向必须和 PortalGeometry#normal() 用同一个叉积顺序（axisW × axisH），
        // 否则两端算出来的"进入侧"会互相矛盾。保持这个顺序还有一条代数性质：
        // axisH × normal == axisW，局部坐标 (u,v) 才能原样还原回世界坐标。
        // 注意：法向<b>不再存进 PortalDoorGeometry</b>（它由 axisW × axisH 派生），
        // 这里算它只是为了判断玩家站在哪一侧。
        Vector3d normal = new Vector3d(axisW).cross(axisH).normalize();

        // 法向符号：翻到"建门时玩家所站的那一侧"，让 normal 指向进入侧（PortalGeometry 的约定）。
        // 不按玩家翻转的话，符号只由坐标轴决定，与玩家从哪边来无关；
        // 而渲染端的虚拟相机与斜裁剪都靠 normal 选边，方向反了会把门内的景象裁掉。
        // 翻转必须同时反 axisW 并换锚点：矩形本身不动，只是改成从另一端开始量。
        Vector3d cornerMin = new Vector3d(minX, minY, minZ);
        Vector3d cornerMax = new Vector3d(cornerMin).fma(width, axisW).fma(height, axisH);
        Vector3d center = new Vector3d(cornerMin).add(cornerMax).mul(0.5);
        boolean flip = normal.dot(new Vector3d(playerPos).sub(center)) < 0.0;
        if (flip) {
            // 只反 axisW：法向是派生量，反了 axisW 之后叉积出来的法向自然一起反
            axisW.negate();
        }

        // 翻转之后必须重新叉乘：下面要拿新法向判断"玩家在正侧还是负侧"，
        // 用翻转前的旧法向会把结论判反，进而把门平面放到错误的那一面。
        normal = new Vector3d(axisW).cross(axisH).normalize();

        // 端点 origin：最小角；翻转后矩形从另一端量起，水平锚点换成最大侧
        double originX = minX;
        double originZ = minZ;
        if (flip) {
            if (spansX) {
                originX = minX + width;
            } else {
                originZ = minZ + width;
            }
        }

        // 门平面必须落在门框层**靠近玩家**的那一面。
        //
        // <p>门框层沿法向轴占据 {@code [min, min+1]}，而上面两种锚点给出的法向轴坐标都是
        // {@code min}。于是"门框整体在背面"（{@code d ∈ [-1, 0]}，渲染侧注释与斜裁剪前推量
        // 都按这个前提推导）只在玩家站<b>负侧</b>时成立；站正侧时门框整体落在
        // {@code d ∈ [0, +1]}——观察者与门平面之间多出整整一格厚的门洞内壁（jamb）。
        // 斜看时那格内壁挡在门面之前，实机上就是"门框很厚、门洞像一条隧道"。
        // 把平面推到 {@code min+1} 之后，两种朝向都满足 {@code d ∈ [-1, 0]}。
        //
        // <p>这条不改变内腔矩形（水平/竖直锚点都不动），只沿法向轴平移 1 格；
        // 因此门的可视范围、穿越判定与几何形状都保持一致，变的只是"平面贴在哪一面"。
        boolean playerOnPositiveSide = spansX ? normal.z > 0.0 : normal.x > 0.0;
        if (playerOnPositiveSide) {
            if (spansX) {
                originZ = minZ + 1;
            } else {
                originX = minX + 1;
            }
        }

        return new PortalDoorGeometry(dimension, posA.immutable(), posB.immutable(),
                new Vector3d(originX, minY, originZ), axisW, axisH, width, height);
    }

}
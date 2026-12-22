package com.aeroportal.block;

import com.aeroportal.item.PortalConnectorItem;
import com.aeroportal.portal.PortalDoorGeometry;
import com.aeroportal.portal.PortalRemovalService;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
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
 * 门框的方块行为和开口推导。V3 由 AnchorSteps 在预览与服务器确认时共用 geometryFor，
 * 按两个外框对角点计算内孔。实际放置输入统一由 AnchorRequest 分派，避免方块和物品各推进一次。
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
        // The connector sends exactly one revisioned edit through AnchorRequest.
        return ItemInteractionResult.SUCCESS;
    }

    public static PortalDoorGeometry geometryFor(ResourceKey<Level> dimension, BlockPos posA, BlockPos posB,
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

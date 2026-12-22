package com.aeroportal.server;

import java.util.Arrays;
import java.util.Comparator;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.BlockHitResult;
import org.joml.Vector3d;

/**
 * 隔门放置方块时用的放置上下文：把「朝向」换成<b>穿过门之后</b>的视线方向。
 *
 * <h2>为什么原版上下文一定是错的</h2>
 * <p>{@link BlockPlaceContext} 的所有朝向方法（{@code getHorizontalDirection} /
 * {@code getNearestLookingDirection(s)} / {@code getNearestLookingVerticalDirection} /
 * {@code getRotation}）都直接读 {@code getPlayer()} 的<b>真实</b>朝向。
 * 隔门放置时玩家站在门的这一侧，真实视线指着门面，而方块要放到对侧世界里去——
 * 于是楼梯会朝着玩家这一侧、箱子口对着墙、活塞推错方向。
 * 这个偏差不是"差一点"，而是稳定地差一个门的旋转（常见是 180°）。
 *
 * <p>所以这里把「出口方向」（{@link com.aeroportal.portal.CrossPortalRay.Hit#exitDirection()}，
 * 即视线经 {@code PortalTransform} 刚体旋转后的方向）作为唯一的朝向来源，
 * 依照原版分别计算单一视线方向和附着面的尝试顺序。Create 红石接触器读取前者，
 * 若误用后者，点地板时会固定朝上，无法与井道的水平楼层接触器对齐。
 *
 * <h2>为什么不覆写 {@code getPlayer()}</h2>
 * <p>{@code canPlace()}、{@code Item#useOn}、权限与统计都依赖真实玩家对象；
 * 换成一个伪造实体会让这些判定全部失真。这里只改"朝向"，玩家身份保持原样。
 *
 * <h2>为什么所有覆写都要先判空</h2>
 * <p>{@code BlockPlaceContext} 的构造器会调用
 * {@code level.getBlockState(hit.getBlockPos()).canBeReplaced(this)}——
 * 也就是在 {@code super(...)} 期间就可能回调到本类的方法，而那时
 * {@link #rotatedLook} 还没赋值（final 字段在 super() 里读到的是 null）。
 * 因此每个覆写都写成"字段为空就交还父类"，构造期与退化输入（零向量/NaN）共用同一条安全路径。
 */
public class CrossPortalPlaceContext extends BlockPlaceContext {

    /** 水平分量退化阈值：低于它视为"没有水平朝向"，交还原版按玩家朝向处理。 */
    private static final double HORIZONTAL_EPS = 1.0e-6;

    /** 出口视线方向（已归一化）；构造期与非法输入时为 {@code null}。 */
    private final Vector3d rotatedLook;

    /**
     * @param level       目标方块所在的维度（<b>对侧</b>，不是玩家所在维度）
     * @param player      真实玩家（只用于身份/权限，不用于朝向）
     * @param hand        使用的手
     * @param stack       手里的物品
     * @param hit         目标方块上的命中结果（命中点决定方块内部位置）
     * @param rotatedLook 穿过门之后的视线方向；{@code null}/零向量/非有限值时退回原版朝向
     */
    public CrossPortalPlaceContext(Level level, Player player, InteractionHand hand, ItemStack stack,
                                   BlockHitResult hit, Vector3d rotatedLook) {
        super(level, player, hand, stack, hit);
        this.rotatedLook = normalize(rotatedLook);
    }

    /** 归一化；无法得到单位向量时返回 {@code null}，让所有覆写退回父类实现。 */
    private static Vector3d normalize(Vector3d look) {
        if (look == null) {
            return null;
        }
        if (!Double.isFinite(look.x) || !Double.isFinite(look.y) || !Double.isFinite(look.z)) {
            return null;
        }
        double length = look.length();
        if (!(length > HORIZONTAL_EPS) || !Double.isFinite(length)) {
            return null;
        }
        return new Vector3d(look).div(length);
    }

    /**
     * 水平朝向（箱子/熔炉/楼梯/告示牌的正面）：只看 XZ 平面，与原版 {@code player.getDirection()} 同语义。
     *
     * <p>水平分量退化（正上/正下看）时交还父类：{@code Direction.getNearest} 在这种输入下
     * 会退化成固定值 NORTH，而原版对"仰头放置"另有一套兜底，硬套会让朝向随机偏一格。
     */
    @Override
    public Direction getHorizontalDirection() {
        Vector3d look = this.rotatedLook;
        if (look == null) {
            return super.getHorizontalDirection();
        }
        if (Math.abs(look.x) < HORIZONTAL_EPS && Math.abs(look.z) < HORIZONTAL_EPS) {
            return super.getHorizontalDirection();
        }
        return Direction.getNearest(look.x, 0.0, look.z);
    }

    /** 单一朝向只取出口视线。命中面优先只适用于下方的附着方向列表。 */
    @Override
    public Direction getNearestLookingDirection() {
        Vector3d look = rotatedLook;
        return look == null ? super.getNearestLookingDirection() : Direction.getNearest(look.x, look.y, look.z);
    }

    /**
     * 六个方向按与出口视线的点积降序排列。
     *
     * <p>逐条照抄 {@link BlockPlaceContext#getNearestLookingDirections()} 的结构：
     * 先得到"离视线最近 → 最远"的六项，再在<b>非替换</b>（点击的方块不可被替换）时
     * 把 {@code getClickedFace().getOpposite()} 提到首位——这一条决定了"贴着脸放置"时
     * 方块朝谁，漏掉它会让贴墙放置的朝向整体偏 90°。
     *
     * <p>排序用 {@link Arrays#sort(Object[], Comparator)}（稳定排序）：点积相等时保持
     * {@link Direction#values()} 的声明顺序，结果可复现，不依赖 JVM 实现细节。
     */
    @Override
    public Direction[] getNearestLookingDirections() {
        Vector3d look = this.rotatedLook;
        if (look == null) {
            return super.getNearestLookingDirections();
        }
        // values() 每次都返回新数组，可以安全地原地重排。
        Direction[] sorted = Direction.values();
        Arrays.sort(sorted, Comparator.comparingDouble((Direction direction) -> -dot(direction, look)));
        if (!this.replaceClicked) {
            Direction clicked = this.getClickedFace();
            int index = 0;
            while (index < sorted.length && sorted[index] != clicked.getOpposite()) {
                index++;
            }
            if (index > 0) {
                System.arraycopy(sorted, 0, sorted, 1, index);
                sorted[0] = clicked.getOpposite();
            }
        }
        return sorted;
    }

    /**
     * 竖直朝向（半砖上下、楼梯倒置）：只比 UP/DOWN。
     *
     * <p>点积相等（视线水平）时取 DOWN，与 {@link Direction#values()} 的声明顺序一致；
     * 原版 {@code Direction.getFacingAxis} 在这一边界上同样是 {@code xRot < 0 ? UP : DOWN}。
     */
    @Override
    public Direction getNearestLookingVerticalDirection() {
        Vector3d look = this.rotatedLook;
        if (look == null) {
            return super.getNearestLookingVerticalDirection();
        }
        return look.y > 0.0 ? Direction.UP : Direction.DOWN;
    }

    /**
     * 旋转角（告示牌 16 向、盔甲架等）：与原版 {@code player.getYRot()} 同制。
     *
     * <p>原版 yaw 的定义就是 {@code atan2(-dx, dz)}（度）：朝 -Z（北）时得 180°，
     * 朝 +Z（南）时得 0°。用同一个公式才能让 {@code ((int)(rot * 16 / 360) + 8) & 15}
     * 这类把 yaw 换成 16 向的代码得到正确朝向。
     */
    @Override
    public float getRotation() {
        Vector3d look = this.rotatedLook;
        if (look == null) {
            return super.getRotation();
        }
        return (float) Math.toDegrees(Math.atan2(-look.x, look.z));
    }

    private static double dot(Direction direction, Vector3d look) {
        return direction.getStepX() * look.x + direction.getStepY() * look.y + direction.getStepZ() * look.z;
    }
}

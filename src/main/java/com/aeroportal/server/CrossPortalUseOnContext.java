package com.aeroportal.server;

import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.BlockHitResult;
import org.joml.Vector3d;

/**
 * 隔门「对已放置方块使用物品」时用的上下文（原版 {@code ServerPlayerGameMode#useItemOn}
 * 第 4 步 {@code itemStack.useOn(context)} 的那份 context），把<b>朝向</b>换成穿过门之后的视线方向。
 *
 * <h2>为什么不复用 {@link CrossPortalPlaceContext}</h2>
 * <p>两者长得像，但 {@code getClickedPos()} 的语义<b>根本不同</b>，混用会让整条链路恒失败：
 * <ul>
 *   <li>原版第 4 步传的是 plain {@link UseOnContext}，它的 {@code getClickedPos()} 就是
 *       {@code hitResult.getBlockPos()}——<b>被点击的那一格</b>。打火石、骨粉、斧/锄/锹、
 *       刷怪蛋全部依赖这一点：它们要对准"脚下/面前这一格"生效。</li>
 *   <li>{@link CrossPortalPlaceContext} 继承 {@code BlockPlaceContext}，其
 *       {@code getClickedPos()} 在 {@code replaceClicked == false}（点击的方块不可被替换，
 *       例如草方块、原木）时返回 {@code relativePos = hit.getBlockPos().relative(hit.getDirection())}，
 *       即<b>相邻的那一格</b>。</li>
 * </ul>
 * <p>于是把放置上下文塞进 {@code useOn} 时，所有工具都会作用到相邻格：打火石点不燃、骨粉催不动、
 * 去皮削到空气、刷怪蛋生成在错误的格子上——而且恒失败、与朝向无关，看起来像"隔门交互整体不工作"。
 * 本类存在的<b>全部理由</b>就是：让 {@code getClickedPos()} 保持 {@code UseOnContext} 的原语义，
 * 因此<b>绝不能覆写它</b>（父类实现正是我们要的）。
 *
 * <h2>为什么只需要覆写两个方法</h2>
 * <p>{@code getClickedPos()} / {@code getClickedFace()} / {@code getClickLocation()} /
 * {@code isInside()} 全部由 {@code getHitResult()} 派生，而 {@code getHitResult()} 是
 * {@code protected final}——子类改不了也不该改，命中结果原样来自远端射线，语义天然正确。
 * 唯一被"玩家真实朝向"污染的入口只有 {@link #getHorizontalDirection()} 与 {@link #getRotation()}：
 * 玩家站在门的这一侧，真实视线指着门面，而物品要作用在对侧世界里，
 * 于是告示牌转向、盔甲架朝向、床/门这类按 yaw 摆放的判定都会稳定偏一个门的旋转（常见 180°）。
 *
 * <h2>为什么不覆写 {@code isSecondaryUseActive()}</h2>
 * <p>潜行让渡（原版 {@code ServerPlayerGameMode} 在潜行时把交互让给方块自身）判的是
 * <b>真实玩家有没有按潜行</b>，与"物品作用在哪个世界"无关；覆写成常量会让隔门时潜行
 * 彻底失效或永久生效。父类读真实玩家，正是需要的语义。
 *
 * <h2>为什么所有覆写都要先判空</h2>
 * <p>与 {@link CrossPortalPlaceContext} 同因：{@code super(...)} 期间 final 字段
 * {@link #rotatedLook} 尚未赋值（读到的是 {@code null}），且退化输入（零向量/NaN）也要有安全路径。
 * 两者共用"字段为空就交还父类"这一条路径，不需要额外分支。
 */
public class CrossPortalUseOnContext extends UseOnContext {

    /** 水平分量退化阈值：低于它视为"没有水平朝向"，交还原版按玩家朝向处理。 */
    private static final double HORIZONTAL_EPS = 1.0e-6;

    /** 出口视线方向（已归一化）；构造期与非法输入时为 {@code null}。 */
    private final Vector3d rotatedLook;

    /**
     * @param targetLevel 目标方块所在的维度（<b>对侧</b>，不是玩家所在维度）——必须走 5 参构造器，
     *                    3 参那个会把 level 写死成 {@code player.level()}（源维度），
     *                    物品逻辑就会去源维度找方块，命中结果对不上
     * @param player      真实玩家（只用于身份/权限/潜行，不用于朝向）
     * @param hand        使用的手
     * @param stack       手里的物品
     * @param remoteHit   目标方块上的命中结果（原样来自远端射线，决定 clickedPos/Face/Location）
     * @param rotatedLook 穿过门之后的视线方向；{@code null}/零向量/非有限值时退回原版朝向
     */
    public CrossPortalUseOnContext(Level targetLevel, Player player, InteractionHand hand,
                                   ItemStack stack, BlockHitResult remoteHit, Vector3d rotatedLook) {
        super(targetLevel, player, hand, stack, remoteHit);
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
     * 水平朝向（箱子/告示牌/床等按 {@code getHorizontalDirection} 摆向的物品）：只看 XZ 平面，
     * 与原版 {@code player.getDirection()} 同语义。
     *
     * <p>水平分量退化（正上/正下看）时交还父类：{@code Direction.getNearest} 在这种输入下
     * 会退化成固定值 NORTH，而原版对"仰头使用"另有一套兜底，硬套会让朝向随机偏一格。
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

    /**
     * 旋转角（告示牌 16 向、盔甲架、床/门朝向等）：与原版 {@code player.getYRot()} 同制。
     *
     * <p>原版 yaw 的定义就是 {@code atan2(-dx, dz)}（度）：朝 -Z（北）时得 180°，
     * 朝 +Z（南）时得 0°。必须用同一个公式，否则 {@code ((int)(rot * 16 / 360) + 8) & 15}
     * 这类把 yaw 换成 16 向的代码会把告示牌转到隔壁一格。
     */
    @Override
    public float getRotation() {
        Vector3d look = this.rotatedLook;
        if (look == null) {
            return super.getRotation();
        }
        return (float) Math.toDegrees(Math.atan2(-look.x, look.z));
    }
}

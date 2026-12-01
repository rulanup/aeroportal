package com.aeroportal.frame;

import com.aeroportal.portal.FrameVelocity;
import java.util.Optional;
import java.util.UUID;

/**
 * 子层级（飞船）参考系速度场的来源。
 *
 * <p><b>取不到速度的语义是"零速度"，不是"失败"。</b>调用方应当无分支地写
 * {@code source.velocityOf(id).orElse(FrameVelocity.ZERO)}，与"根本没装 Sable"
 * 或"这是个世界坐标系端点"完全同一条路径。用异常表达"不知道"会让一次取不到速度
 * 就把服务端 tick 带崩——而"不知道"在整合包里是常态（Sable 版本不符、船刚加载、
 * 第一次采样），不是异常情况。
 *
 * <p>实现约定：
 * <ul>
 *   <li><b>null-safe</b>：{@code subLevelId == null} 必须返回 {@link Optional#empty()}，
 *       因为 id 来自存档 NBT 与网络 payload，缺失/损坏的值会原样传进来。</li>
 *   <li><b>无副作用</b>：不要做同步区块加载、不要碰 GL 状态、不要触发其他 mod 的静态初始化。
 *       本方法会在服务端每 tick 每端点被调用一次，热路径上只允许取值。</li>
 *   <li><b>线程安全由实现方负责</b>：当前唯一的调用方是服务端主线程（{@code ServerTickEvent.Post}），
 *       但客户端渲染路径将来也可能读同一份数据；实现应返回不可变快照
 *       （{@link FrameVelocity} 在构造时已做防御性拷贝）。</li>
 *   <li><b>单位</b>：返回的线速度是"每 tick 格"、角速度是"每 tick 弧度"，与
 *       {@code Entity#getDeltaMovement()} 同一套单位。若底层来源用别的单位，转换必须在实现里做完，
 *       不要把换算泄漏给调用方（调用方一旦假设了单位，换 tick 率的整合包就会静默错 2 倍）。</li>
 *   <li><b>参考点</b>：{@code FrameVelocity.center()} 必须是速度场公式
 *       {@code v(p) = linear + angular x (p - center)} 的原点，即"linear 是 center 这一点的速度"。
 *       选错参考点不会立刻报错，只会让远离中心的门在过门时出现固定偏移。</li>
 * </ul>
 *
 * <p>为什么是 {@link FunctionalInterface}：让将来的单测与接线代码都能用一个 lambda 冒充一条船
 * （{@code id -> Optional.of(shipVelocity)}），不需要构造任何 Minecraft 对象，也不需要 Sable 在场。
 *
 * <p>与 {@link SubLevelPoseSource} 的分工：那个接口给"门在哪"，本接口给"门在以多快的速度动"。
 * 姿态不足以推出速度，速度也不足以推出姿态，两者不能互相替代。
 */
@FunctionalInterface
public interface SubLevelVelocitySource {

    /** 永远取不到速度的实现：等价于"这个参考系不动"。用于没有 Sable、或还没接线的场景。 */
    SubLevelVelocitySource NONE = id -> Optional.empty();

    /**
     * 取某个子层级当前的速度场。
     *
     * @param subLevelId 端点持久化的子层级 UUID；可能为 {@code null}（损坏存档/恶意 payload），
     *                   实现必须安全返回 {@link Optional#empty()}
     * @return 该参考系的速度场；取不到时为空（调用方按零速度处理）
     */
    Optional<FrameVelocity> velocityOf(UUID subLevelId);
}

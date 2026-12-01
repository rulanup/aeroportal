package com.aeroportal.frame;

import com.aeroportal.portal.Pose;
import java.util.Optional;
import java.util.UUID;

/**
 * 子层级（飞船）姿态的来源。
 *
 * <p><b>这是一个给未来实现留的扩展点，当前没有任何调用方。</b>
 * {@code frame/WorldFrameProvider} 仍然直接静态调用 {@code compat/SableCompat#poseOfSubLevel}，
 * 本接口既没有被它引用，也没有被注入到 {@code PortalLinkManager}。刻意如此：真实的姿态语义
 * （位置代表原点还是质心、旋转的表示与符号、服务端 tick 还是渲染帧插值）还没有实测答案，
 * 见 {@code docs/SABLE-INTEGRATION.md}。在语义确定之前把猜测固化进构造器与调用链，
 * 一旦猜错就要对着一圈已经接好的调用方改动；先把签名定型、实现留空，代价只是多一个空文件。
 *
 * <p><b>将来怎么接：</b>给 {@code WorldFrameProvider} 增加一个接收本接口的构造器（或让
 * {@code SableCompat} 实现它），由 {@code AeroPortals} 在 {@code ServerStartedEvent} 里选择
 * "Sable 在场就用真实来源、不在场就用返回 empty 的默认实现"。上层（{@code PortalEndpoint#resolve}、
 * {@code PortalTeleportService}）不需要任何改动，因为它们只依赖 {@code PortalFrameProvider}。
 *
 * <p><b>实现约定（这些是 {@code Pose} 已成立的数学约定，不是对 Sable 的假设）：</b>
 * <ul>
 *   <li>返回的位姿把<b>子层级的局部坐标系</b>映射到世界坐标系：
 *       {@code worldPoint = pose.rotate(localPoint) + pose.position()}。
 *       因此 {@code position} 必须与 {@code PortalEndpoint#localOrigin} 参照同一个原点，
 *       否则每扇门都会整体偏移。</li>
 *   <li>{@code rotation} 是<b>局部 → 世界</b>的旋转，且应接近单位四元数；JOML 的
 *       {@code Quaterniond#transform} 会把非单位长度当成缩放带进结果。</li>
 *   <li>查不到、或 Sable 不在场时必须返回 {@link Optional#empty()}，<b>绝不能抛异常</b>。
 *       调用方对 empty 的处理是"按恒等姿态降级"，异常则会把服务端 tick 或渲染帧带崩。</li>
 *   <li>必须是无副作用、可重复调用的纯查询：实现里不要做同步区块加载、不要碰 GL 状态、
 *       不要在 {@code Class.forName} 之外触发其他 mod 的静态初始化。</li>
 *   <li>可能被服务端主线程与客户端渲染线程调用。实现方自己负责线程安全（快照或不可变值），
 *       {@link Pose} 在构造时已做防御性拷贝。</li>
 *   <li>调用频度是"服务端每 tick 每端点一次 / 客户端每帧每门一次"，实现内部应把反射查找
 *       的结果缓存起来，热路径上只做取值。</li>
 * </ul>
 *
 * <p>把它写成 {@link FunctionalInterface} 是为了让将来的单测能用一个 lambda 直接冒充"船"，
 * 不需要构造任何 Minecraft 对象。
 */
@FunctionalInterface
public interface SubLevelPoseSource {

    /**
     * 取某个子层级当前的世界姿态。
     *
     * @param subLevelId 端点持久化的子层级 UUID；可能为 {@code null}（损坏的存档/恶意 payload），
     *                   实现必须安全返回 {@link Optional#empty()}
     * @return 局部 → 世界的位姿；查不到时为空
     */
    Optional<Pose> poseOf(UUID subLevelId);
}

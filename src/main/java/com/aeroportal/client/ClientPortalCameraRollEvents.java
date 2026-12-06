package com.aeroportal.client;

import com.aeroportal.AeroPortals;
import com.aeroportal.config.AeroPortalsConfig;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ViewportEvent;

/**
 * 穿门瞬间的相机侧倾（roll）接入点：把 {@link PortalCameraRollController} 的包络读数写进
 * {@link ViewportEvent.ComputeCameraAngles}。
 *
 * <h2>为什么挂在 ComputeCameraAngles 而不是自己改相机</h2>
 * <p>NeoForge 在 {@code Camera#setup(BlockGetter, Entity, boolean, boolean, float)} 的<b>开头</b>无条件
 * post 本事件，随后用 {@code event.getYaw()/getPitch()/getRoll()} 调 {@code setRotation}。也就是说
 * roll 的"合法写入点"只有这一个：任何绕开它直接写相机字段的做法，都会被下一次 {@code setup} 覆盖。
 * 该事件不可取消、无 result，因此这里只做"加一笔"，不承担任何"是否允许渲染"的裁决。
 *
 * <h2>为什么必须先判离屏通道</h2>
 * <p>{@code setup} 在门内透视的重入渲染里也会被调用（虚拟相机），而且离屏通道的相机是由主相机姿态
 * 派生出来的。若不排除，主画面加一次、门内每个递归层再加一次，虚拟相机会被二次改写，画面与
 * 主相机不再共享同一套角度，门内外的地平线会错开。{@link PortalRenderHook#isRenderingPortalView()}
 * 是仓库里既有的唯一判据（{@code renderDepth > 0}），与 Mixin 侧用的是同一个。
 *
 * <h2>单位</h2>
 * <p>两边单位不同，这里必须换算：{@link PortalCameraRollController} 用<b>弧度</b>
 * （{@code MAX_ROLL = toRadians(18)}），而 {@code Camera.roll} 用<b>度</b>——
 * {@code Camera#setRotation(float,float,float)} 内部会乘 {@code 0.017453292f} 再喂给
 * {@code Quaternionf.rotationYXZ}。直接把弧度加上去会得到约 1000° 的侧倾。
 *
 * <h2>默认关闭不了什么</h2>
 * <p>本类只动 roll 这一个角度分量：yaw/pitch 一律原样透传（不 set 即不变），位置、命中、
 * 传送判定、碰撞都不经过这里。配置关掉时 {@code roll()} 恒为 0，事件里连 {@code setRoll} 都不会调，
 * 于是相机角度与不装本模组时逐位相同。
 */
@EventBusSubscriber(modid = AeroPortals.MODID, value = Dist.CLIENT)
public final class ClientPortalCameraRollEvents {

    /**
     * 小于该弧度（约 0.0057°）的读数直接丢弃：这是 {@link PortalCameraRollController} 自己的
     * {@code SETTLE_EPS} 量级，属于包络收尾的残量。为看不见的角度调 {@code setRoll} 没有意义，
     * 而"一次都不调"能让"关掉配置 == 完全不动相机"这件事成立。
     */
    private static final float ROLL_EPSILON = 1.0e-4F;

    /** 弧度→度：{@code Camera.roll} 的单位是度（见类注释"单位"一节）。 */
    private static final float RADIANS_TO_DEGREES = (float) (180.0 / Math.PI);

    private ClientPortalCameraRollEvents() {
    }

    /**
     * 把当前帧的包络读数叠加到相机 roll 上。
     *
     * <p>三个前置条件缺一不可，且顺序按"最便宜/最强"排：
     * <ol>
     *   <li>不在离屏通道里（否则虚拟相机被二次改写）；</li>
     *   <li>配置开着（关掉时连控制器都不必读）；</li>
     *   <li>包络读数足够大（见 {@link #ROLL_EPSILON}）。</li>
     * </ol>
     */
    @SubscribeEvent
    public static void onComputeCameraAngles(ViewportEvent.ComputeCameraAngles event) {
        if (PortalRenderHook.isRenderingPortalView()) {
            return;
        }
        if (!cameraRollEnabled()) {
            return;
        }
        float rollRadians = PortalCameraRollController.roll(System.nanoTime());
        if (Math.abs(rollRadians) <= ROLL_EPSILON) {
            return;
        }
        // 只加不覆盖：event.getRoll() 是原版/其它模组已经定好的值（通常是 0），
        // 直接 setRoll(roll) 会把别人写的侧倾抹掉。
        event.setRoll(event.getRoll() + rollRadians * RADIANS_TO_DEGREES);
    }

    /**
     * 穿门落地时起一段侧倾包络。
     *
     * <p>由客户端预测的落地处调用（当前是 {@code ClientPortalPredictionV3} 的穿越分支）：
     * 那里已经算出了"映射后的相对速度"，正是本方法需要的三个标量。刻意不在这里反向依赖预测类，
     * 是为了让"速度→角度"这段换算可以脱离真实客户端在单测里钉死。
     *
     * @param lateralSpeed 相对速度在门面横向（平行于门面）的分量，单位 格/tick
     * @param normalSpeed  相对速度在门法向上的分量，单位 格/tick
     * @param sideSign     侧别符号：{@code >= 0} 取正侧倾，其余取负
     */
    public static void beginFromCrossing(double lateralSpeed, double normalSpeed, double sideSign) {
        PortalCameraRollController.begin(
                PortalCameraRollController.rollForCrossing(lateralSpeed, normalSpeed, sideSign),
                System.nanoTime());
    }

    /**
     * 混合朝向门对（水平 ↔ 竖直 90° 旋转）落地时起一段侧倾包络：在速度分量上叠加保底基准脉冲。
     *
     * <p>与 {@link #beginFromCrossing} 的唯一区别是改走
     * {@link PortalCameraRollController#rollForMixedOrientationCrossing}：垂直自由落体穿过水平
     * 地板门时速度几乎全在法向上，速度分量本身给不出可感知的侧倾，但门对的 90° 朝向突变理应有感，
     * 所以只对"穿越前后朝向不同"（一端水平、一端竖直）的门对叠加这份保底量。平行/同朝向门对
     * 继续走 {@link #beginFromCrossing}，不叠加基准脉冲。
     *
     * @param sideSign 几何符号：传入"玩家水平朝向与出口门横向轴"的点积符号，不是速度符号——
     *                 该场景下横向速度趋近 0，其符号在浮点噪声里会随机抖动，用速度符号会让同一次
     *                 近乎相同的穿越在左右两个方向随机乱跳。
     */
    public static void beginFromMixedOrientationCrossing(double lateralSpeed, double normalSpeed, double sideSign) {
        PortalCameraRollController.begin(
                PortalCameraRollController.rollForMixedOrientationCrossing(lateralSpeed, normalSpeed, sideSign),
                System.nanoTime());
    }

    /**
     * 断线/换世界时清空包络。
     *
     * <p>为什么是 {@code LoggingOut} 而不是 {@code LoggingIn}：{@code Minecraft} 实例在换世界时是复用的，
     * 包络里的 {@code startNanos} 属于上一个世界的时间基；留着它，进新世界的头几帧会凭空歪一下。
     * {@code LoggingOut} 是"连接已断、世界还没换"的那个点，早一步清干净，与
     * {@link CrossPortalClientLifecycle} 选点一致。
     */
    @SubscribeEvent
    public static void onLoggingOut(ClientPlayerNetworkEvent.LoggingOut event) {
        PortalCameraRollController.reset();
    }

    /**
     * 侧倾开关的读取点。
     *
     * <p>{@code ModConfigSpec.ConfigValue.get()} 在配置未加载时会抛 {@code IllegalStateException}
     * （客户端可能在 config 落盘前就开始渲染），所以先做 {@code SPEC.isLoaded()} 守卫，
     * 与 {@code ClientPortalSubscription#viewRadiusChunks} 同款。
     *
     * <p>读不到配置时返回 {@code true}（配置项的默认值）：控制器没有包络时 {@code roll()} 恒为 0，
     * 兜底为"开"不会产生任何可见效果；反过来兜底为"关"会让开关在配置加载前后闪烁。
     */
    public static boolean cameraRollEnabled() {
        try {
            if (AeroPortalsConfig.SPEC != null && AeroPortalsConfig.SPEC.isLoaded()) {
                return AeroPortalsConfig.ENABLE_CAMERA_ROLL.get();
            }
        } catch (RuntimeException ignored) {
            // 见方法注释：读配置失败退默认值，不打断渲染。
        }
        return true;
    }
}

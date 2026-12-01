package com.aeroportal.client;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import net.minecraft.client.Camera;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 把**完整**姿态（位置 + 含 roll 的旋转）写进共享的 {@link Camera}。
 *
 * <p><b>为什么必须绕开 setup()</b>：{@code Camera#setPosition} / {@code #setRotation} 都是
 * {@code protected}，所以原实现只能借 {@code setup(level, entity, ...)} + 幽灵实体间接设定。那条路有两个
 * 结构性缺陷，不是调参能解决的：
 * <ol>
 *   <li><b>姿态只能到 yaw/pitch</b>：实体没有 roll 通道，斜门的虚拟相机会丢掉 roll
 *       （斜门两侧基底之间的相对旋转是任意旋转，roll 一般非零）。</li>
 *   <li><b>位置不精确</b>：{@code setup} 的位置 = 实体位置 + {@code Camera.eyeHeight} 插值
 *       （eyeHeight 由 {@code Camera#tick} 按<b>玩家</b>实体插值，不是我们传进去的幽灵），
 *       而且 {@code detached=true} 会走第三人称分支，把相机沿视线向后推最多 4 格
 *       （{@code move(-getMaxZoom(4.0))}）。虚拟相机必须**精确**落在 {@code virtual.position()}：
 *       斜裁剪面与视锥原点都是按那个点算的，差一格就是裁错。</li>
 * </ol>
 *
 * <p>NeoForge 21.1 的 {@code setRotation(float, float, float)} 本身已经支持 roll，
 * 缺的只是"它是 protected"。这里用一次缓存的 {@link MethodHandle} 调它（Minecraft 在
 * classpath 上、处于无名模块，{@code privateLookupIn} 可用），
 * <b>拿不到就返回 false</b>，调用方退回只有 yaw/pitch 的老行为——绝不因为反射失败而崩。
 */
final class PortalCameraPose {

    private static final Logger LOGGER = LoggerFactory.getLogger("aeroportal-render");

    private static final MethodHandle SET_POSITION = lookup("setPosition", Vec3.class);
    private static final MethodHandle SET_ROTATION =
            lookup("setRotation", float.class, float.class, float.class);

    private static boolean applyFailedLogged;

    private PortalCameraPose() {
    }

    /** 反射通道是否可用（诊断用）。 */
    static boolean available() {
        return SET_POSITION != null && SET_ROTATION != null;
    }

    /**
     * 用完整姿态覆盖相机。
     *
     * <p>顺序有意义：先位置后旋转——{@code setRotation} 会顺带刷新 {@code forwards/up/left}，
     * 而 {@code setPosition} 只动位置与 blockPosition，两者互不影响，但按这个顺序读起来与
     * {@code Camera#setup} 一致。
     *
     * @return true 表示姿态已精确写入；false 表示反射不可用或调用失败（相机保持 setup 的结果）
     */
    static boolean apply(Camera camera, Vec3 position, PortalCameraOrientation.YawPitchRoll angles) {
        if (!available()) {
            return false;
        }
        try {
            SET_POSITION.invoke(camera, position);
            SET_ROTATION.invoke(camera, angles.yaw(), angles.pitch(), angles.roll());
            return true;
        } catch (Throwable failure) {
            // 只记一次：每帧每门刷日志会把日志刷爆，反而看不到真正的问题
            if (!applyFailedLogged) {
                applyFailedLogged = true;
                LOGGER.warn("portal camera pose reflection failed; falling back to yaw/pitch only", failure);
            }
            return false;
        }
    }

    private static MethodHandle lookup(String name, Class<?>... parameterTypes) {
        try {
            MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(Camera.class, MethodHandles.lookup());
            return lookup.findVirtual(Camera.class, name, MethodType.methodType(void.class, parameterTypes));
        } catch (Throwable missing) {
            LOGGER.warn("cannot resolve Camera#{} — virtual camera will keep yaw/pitch only", name, missing);
            return null;
        }
    }
}

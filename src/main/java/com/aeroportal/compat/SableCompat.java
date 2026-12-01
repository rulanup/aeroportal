package com.aeroportal.compat;

import com.aeroportal.portal.Pose;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Sable / Create Aeronautics 子层级（飞船）的兼容探测层。
 *
 * <p><b>为什么整层都是反射：</b>Sable 只出现在部分整合包里，且它的 API 还在变。
 * 一旦在 build.gradle 里加编译期依赖，本 mod 在没有 Sable 的环境就直接装不上；
 * 而 NeoForge 又没有"编译期可选依赖"能保证方法签名稳定。所以这里只在运行时
 * 用 {@link Class#forName} 探测，探测不到就降级为"不在场"，上层
 * （{@code frame.WorldFrameProvider}）不需要任何 if 分支。
 *
 * <p><b>失败行为（重要）：</b>探测过程中的一切 {@link Throwable} 都被吞掉，并视为
 * "该候选类不存在"。这是刻意的——兼容层自己绝不允许因为另一个 mod 的类加载问题
 * 把主 mod 带崩。代价是错误细节被隐藏，所以 {@link #describe()} 会把探测结果
 * 原样吐出来，供日志与调试叠加层排查。
 */
public final class SableCompat {

    /**
     * Sable 侧的候选类名。
     *
     * <p>前两个来自已知线索（Sable 的入口类与 api 包的 SubLevel）；
     * 后两个是备选包布局，属于"没拿到官方文档前的猜测"，拿到真实 API 后应删掉多余的，
     * 免得每次启动都做无意义的类加载尝试。
     */
    private static final String[] SABLE_CANDIDATES = {
            "dev.ryanhcode.sable.api.SubLevel",
            "dev.ryanhcode.sable.Sable",
            "dev.ryanhcode.sable.sublevel.SubLevel",
            "dev.ryanhcode.sable.api.sublevel.SubLevel",
    };

    /**
     * Veil 侧的候选类名。
     *
     * <p>Veil 是 Sable 依赖的渲染库。它单独在场并不等于"能拿到子层级姿态"，
     * 所以它只参与 {@link #describe()}，不参与 {@link #isAvailable()}——
     * 否则会出现"装了 Veil 就以为船载门可用"的误判。
     */
    private static final String[] VEIL_CANDIDATES = {
            "foundry.veil.api.client.render.VeilRenderSystem",
            "foundry.veil.api.event.VeilRenderLevelStageEvent",
    };

    private SableCompat() {
    }

    /**
     * 惰性持有探测结果。
     *
     * <p>用 holder 类而不是静态字段直接初始化，有两个原因：
     * 一是类初始化本身线程安全、无锁；二是把探测推迟到第一次真正调用，
     * 避免本类在极早期（mod 构造阶段、类加载尚未稳定时）被碰到就提前下结论。
     */
    private static final class Probe {
        static final List<String> SABLE = collect(SABLE_CANDIDATES);
        static final List<String> VEIL = collect(VEIL_CANDIDATES);
    }

    /** Sable 的 api 是否可用（即至少有一个候选类能被解析）。 */
    public static boolean isAvailable() {
        return !Probe.SABLE.isEmpty();
    }

    /**
     * 探测结果的人类可读描述，供日志与调试叠加层显示。
     *
     * <p>不在场时返回 {@code "absent"}（若 Veil 在场会附加 {@code veil=...}），
     * 在场时返回 {@code "sable=<类名列表>"}。保证非空，调用方可以直接拼进日志。
     */
    public static String describe() {
        List<String> sable = Probe.SABLE;
        List<String> veil = Probe.VEIL;
        if (sable.isEmpty()) {
            // 用 startsWith("absent") 便于日志 grep；Veil 在场时补一句，说明"半套依赖"的状态
            return veil.isEmpty() ? "absent" : "absent (veil=" + String.join(",", veil) + ")";
        }
        StringBuilder sb = new StringBuilder("sable=").append(String.join(",", sable));
        if (!veil.isEmpty()) {
            sb.append(" veil=").append(String.join(",", veil));
        }
        return sb.toString();
    }

    /**
     * 取某个子层级（飞船）当前的世界姿态。
     *
     * <p><b>当前是占位实现，无条件返回 {@link Optional#empty()}。</b>
     * 真正实现需要 Sable 的 API 文档，至少要能回答三件事：
     * 子层级 id 与运行时对象的映射方式、姿态的单位与朝向约定（位置是中心还是原点、
     * 四元数是否已归一化）、以及姿态的插值语义（渲染帧里是否要按 partialTick 插值）。
     * 在这些问题有答案之前，任何实现都是猜的，猜错的表现是门整体错位或绕错轴。
     *
     * <p>返回空而不是抛异常，是为了让调用方无分支：拿到 empty 就走恒等姿态降级，
     * 行为与"根本没装 Sable"完全一致。
     */
    public static Optional<Pose> poseOfSubLevel(UUID id) {
        if (id == null) {
            // 端点 id 来自存档，缺失或损坏时不应该在渲染/传送路径上炸掉
            return Optional.empty();
        }
        return Optional.empty();
    }

    /** 逐个探测候选类，返回所有能被解析的类名。 */
    private static List<String> collect(String[] candidates) {
        List<String> found = new ArrayList<>(candidates.length);
        for (String candidate : candidates) {
            if (canLoad(candidate)) {
                found.add(candidate);
            }
        }
        return List.copyOf(found);
    }

    private static boolean canLoad(String className) {
        try {
            // initialize=false：只解析类，不执行静态初始化。
            // Sable/Veil 的静态块可能碰 GL 上下文或注册表，探测阶段绝不能触发。
            Class.forName(className, false, loader());
            return true;
        } catch (Throwable ignored) {
            // 刻意吞掉一切：ClassNotFoundException（没装）/
            // NoClassDefFoundError（装了但缺依赖）/
            // LinkageError（版本不匹配、签名变了）/ SecurityException，
            // 全都等价于"这个类现在用不了"。
            return false;
        }
    }

    private static ClassLoader loader() {
        ClassLoader loader = SableCompat.class.getClassLoader();
        // mod 类一定有 loader；这里只是防御性兜底，保证探测自身不会因为 loader 为空而抛 NPE
        return loader != null ? loader : ClassLoader.getSystemClassLoader();
    }
}

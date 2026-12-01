package com.aeroportal.gametest;

import com.aeroportal.AeroPortals;
import java.util.Locale;
import java.util.UUID;
import org.joml.Vector3d;

/**
 * 传送速度链路的<b>可开关</b>诊断日志（系统属性 {@code aeroportal.velocityDebug}，默认关闭）。
 *
 * <h2>为什么需要它</h2>
 *
 * <p>{@code PortalTeleportService} / {@code SableCompat} 里此前<b>零处</b>打印速度数值，
 * 于是「过门继承船速对不对」这个问题在日志里完全无法回答：出射速度是 0、是船速、还是 20 倍船速，
 * 现场看到的都只是「玩家被甩出去了」，没有任何可比的数字。{@code docs/VELOCITY.md} 第 5.1 节
 * 把「先加一条可开关的日志」列为验证的第一步，本类就是那一步。
 *
 * <h2>为什么放在 {@code gametest} 包、而不是直接写进 {@code PortalTeleportService}</h2>
 *
 * <p>本轮 {@code PortalTeleportService}、{@code SableCompat} 都在禁改名单里（主代理占用）。
 * 所以日志的<b>格式与开关</b>在这里落地并由 {@code VelocitySemanticsGameTest} 用纯数学驱动，
 * 真正接线时只需要在 {@code PortalTeleportService#teleport} 里补三行（见下），
 * 不需要改本类的任何一行。
 *
 * <pre>{@code
 * if (VelocityDiagnostics.enabled()) {
 *     VelocityDiagnostics.log(new VelocityDiagnostics.Crossing(
 *             entity.getUUID(), level.dimension().location().toString(),
 *             destinationDim.location().toString(),
 *             pos, vIn, srcFrame.at(pos), dstFrame.at(newPos), newVel,
 *             VelocityDiagnostics.Source.DIRECT, VelocityDiagnostics.Source.DIRECT));
 * }
 * }</pre>
 *
 * <h2>本类只做格式化，不做数学</h2>
 *
 * <p>刻意不提供「给定门与速度直接算出一条日志」的便捷方法：那等于在日志层<b>再实现一遍</b>
 * {@code PortalTransform#mapVelocity}，两份实现一旦分叉，日志就会开始"证明"一个不存在的结论。
 * 速度的唯一真源是 {@code PortalTransform}，本类只负责把调用方给它的数字排版成一行。
 *
 * <h2>为什么格式这么死板</h2>
 *
 * <p>一行、字段顺序固定、所有向量固定三位小数、{@code Locale.ROOT}（避免某些区域设置把小数点写成逗号
 * 让 grep 失效）。目的是能直接
 * {@code grep '[velocity] cross'} 出全部过门事件，再按 {@code entity=} 或 {@code src=} 二次筛选，
 * 不需要写解析器。
 */
public final class VelocityDiagnostics {

    /** 开关属性名。默认关闭：诊断日志每 tick 都可能触发，不能默认开。 */
    public static final String PROPERTY = "aeroportal.velocityDebug";

    /** 行首标记，{@code grep} 的锚点。改它等于改所有人的 grep 脚本，别改。 */
    public static final String MARKER = "[velocity] cross";

    /** 向量固定三位小数：0.5 格/tick 与 0.500 的差别看不出来，但 0.050 与 0.500 能。 */
    private static final String VECTOR_FORMAT = "(%.3f,%.3f,%.3f)";

    /** 取不到的值统一写成这个，而不是 "null"——日志里 "null" 太容易和字符串内容混淆。 */
    private static final String MISSING = "n/a";

    /**
     * 速度值的来源。这一列是整条日志里<b>最重要</b>的字段：
     * 「装了 Sable 却一直走降级」这个状态，只有它能一眼看出来。
     */
    public enum Source {
        /** Sable 直供（{@code SableCompat#velocityAt} 命中，单位已 ÷20）。 */
        DIRECT("direct"),
        /** 姿态差分降级（{@code SableCompat#velocityOfSubLevel} 的兜底分支）。 */
        FALLBACK("fallback"),
        /** 该侧是纯世界坐标参考系，速度恒为零——这是定义，不是降级。 */
        WORLD("world"),
        /** 该侧是子层级但索引里没有它（刚生成/已销毁/超出关注范围），按零速度处理。 */
        MISSING("none");

        private final String tag;

        Source(String tag) {
            this.tag = tag;
        }

        public String tag() {
            return tag;
        }
    }

    /**
     * 一次过门事件的完整速度快照。
     *
     * <p>字段与 {@code docs/VELOCITY.md} 5.1 节建议的格式一一对应，只是多补了三项：
     * <ul>
     *   <li>{@code dstDim}：跨维度时两侧维度不同，"哪条门"必须靠维度区分；</li>
     *   <li>{@code pOut}：{@code mapVelocity} 是在 {@code mapPosition(src, dst, pIn)} 处求目标侧速度的，
     *       不给落点就核对不了 {@code v_dst} 是不是在正确的点上采样；</li>
     *   <li>{@code srcSource}/{@code dstSource}：见 {@link Source}。</li>
     * </ul>
     *
     * <p>构造时对向量做防御性拷贝：{@code Vector3d} 是可变对象，日志记录不该跟着调用方后续的改动变。
     */
    public record Crossing(UUID entity, String srcDim, String dstDim,
                           Vector3d pIn, Vector3d vIn, Vector3d vSrc, Vector3d vDst, Vector3d pOut,
                           Vector3d vOut, Source srcSource, Source dstSource) {

        public Crossing {
            pIn = copyOf(pIn);
            vIn = copyOf(vIn);
            vSrc = copyOf(vSrc);
            vDst = copyOf(vDst);
            pOut = copyOf(pOut);
            vOut = copyOf(vOut);
        }

        private static Vector3d copyOf(Vector3d v) {
            return v == null ? null : new Vector3d(v);
        }
    }

    private VelocityDiagnostics() {
    }

    /**
     * 开关是否打开。
     *
     * <p>每次都读系统属性、不做静态缓存：属性是启动参数（{@code -Daeroportal.velocityDebug=true}），
     * 本来就不会变，缓存省不下任何可测量的时间；而<b>不缓存</b>让测试可以在同一个 JVM 里开关它，
     * 不需要为"关着"和"开着"各起一次服务端。
     */
    public static boolean enabled() {
        return Boolean.getBoolean(PROPERTY);
    }

    /**
     * 排版成一行。纯函数：不改入参、不打印、不读开关。
     *
     * <p>把它与 {@link #log(Crossing)} 分开，是为了让"格式"能被测试直接断言，
     * 而"是否打印"由开关决定——两件事混在一个方法里就只能靠抓日志来测格式。
     */
    public static String format(Crossing crossing) {
        if (crossing == null) {
            return MARKER + " (no crossing)";
        }
        return MARKER
                + " entity=" + (crossing.entity() == null ? MISSING : crossing.entity().toString())
                + " src=" + text(crossing.srcDim())
                + " dst=" + text(crossing.dstDim())
                + " p_in=" + vector(crossing.pIn())
                + " p_out=" + vector(crossing.pOut())
                + " v_in=" + vector(crossing.vIn())
                + " v_src=" + vector(crossing.vSrc())
                + " v_dst=" + vector(crossing.vDst())
                + " v_out=" + vector(crossing.vOut())
                + " src_v=" + tag(crossing.srcSource())
                + " dst_v=" + tag(crossing.dstSource());
    }

    /** 开关打开时打印一行；关闭时什么都不做（连字符串都不拼）。 */
    public static void log(Crossing crossing) {
        if (!enabled()) {
            return;
        }
        // INFO 而不是 DEBUG：这个开关本身就是"我要看"，再套一层日志级别只会让人打开开关却看不到东西。
        AeroPortals.LOGGER.info(format(crossing));
    }

    private static String text(String value) {
        return value == null || value.isEmpty() ? MISSING : value;
    }

    private static String tag(Source source) {
        return source == null ? Source.MISSING.tag() : source.tag();
    }

    private static String vector(Vector3d v) {
        if (v == null) {
            return "(" + MISSING + ")";
        }
        // Locale.ROOT 是必须的：默认区域设置（如 de/fr）会把小数点写成逗号，
        // 那样 "v_in=(0,500,...)" 与字段分隔符的逗号撞在一起，整行再也切不开。
        return String.format(Locale.ROOT, VECTOR_FORMAT, normalize(v.x), normalize(v.y), normalize(v.z));
    }

    /**
     * 把 {@code -0.0} 折成 {@code 0.0}。
     *
     * <p>同一个物理值（零）在浮点里有两种符号，{@code String.format} 会把它们分别写成
     * {@code 0.000} 与 {@code -0.000}。日志是给人做比对用的，"同为零却长得不一样"只会制造假差异。
     */
    private static double normalize(double value) {
        return value == 0.0 ? 0.0 : value;
    }
}

package com.aeroportal.gametest;

import com.aeroportal.portal.FrameVelocity;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalTransform;
import java.util.UUID;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.neoforged.neoforge.gametest.GameTestHolder;
import org.joml.Vector3d;

/**
 * 用<b>纯数学</b>钉住 {@link PortalTransform#mapVelocity} 的语义，覆盖 {@code docs/VELOCITY.md}
 * 5.3 节场景矩阵里的 S1 / S2 / S3。
 *
 * <h2>为什么这些用例不需要 Sable、也不需要真的造一艘船</h2>
 *
 * <p>要回答的问题只有一句话：「给定入射速度与两侧参考系速度，出射速度该是多少」。
 * 这句话的输入输出全是 {@code Vector3d}，{@code mapVelocity} 本身也<b>不读任何世界状态</b>——
 * 参考系速度是调用方算好传进去的。所以把世界、实体、Sable 全部拿掉，直接对函数打真值，
 * 得到的结论与"在装好 Sable 的船上过门"是同一套算术。
 *
 * <p>反过来，凡是"必须真跑一艘船"才能验的东西（Sable 是否真的把船速除以 20、点速度是否在实体位置采样、
 * 差分是否相位滞后）本文件<b>一概不碰</b>，那些属于 {@code SableVelocityUnitsTest} 与
 * {@code PortalTeleportGameTest#testSubLevelEndpointFollowsShipPose} 的地盘。
 * 混淆这两类证据，就会把"算术对"误当成"船载传送跑通了"。
 *
 * <h2>坐标约定（与 {@link PortalTransform} 的类注释一致）</h2>
 *
 * <p>门局部坐标 {@code (u, v, d)}：{@code u} 沿 {@code axisW}、{@code v} 沿 {@code axisH}、
 * {@code d} 沿法向，法向 {@code = axisW × axisH} 指向<b>进入侧</b>。
 * 本文件里 A 门基底是 {@code (X, Y)}，法向因此是 {@code +Z}；实体从 {@code +Z} 侧沿 {@code -Z} 穿过去。
 * 变换是 {@code (u, v, d) -> (width - u, v, -d)}，即绕 {@code axisH} 转 180°：
 * 两侧基底相同时旋转矩阵是 {@code diag(-1, +1, -1)}，所以 {@code -Z} 的入射速度会变成 {@code +Z}。
 *
 * <h2>速度单位</h2>
 *
 * <p>全程「格 / tick」，与 {@code Entity#getDeltaMovement()} 同一套单位。0.5 格/tick 就是 10 格/秒，
 * 也就是 {@code docs/VELOCITY.md} 5.2 节判据里的"匀速船"。看到 10 说明格/秒没乘 0.05，
 * 看到 0.025 说明乘了两次。
 */
@GameTestHolder("aeroportal")
public class VelocitySemanticsGameTest {

    private static final Vector3d AXIS_W = new Vector3d(1, 0, 0);
    private static final Vector3d AXIS_H = new Vector3d(0, 1, 0);

    /** 与 {@code PortalTeleportGameTest} 一致的矩形尺寸，纯粹为了让两处算例能互相对照。 */
    private static final double WIDTH = 2.0;
    private static final double HEIGHT = 3.0;

    /** 「匀速船」的标称速度：0.5 格/tick。 */
    private static final double SHIP_SPEED = 0.5;

    /**
     * 浮点容差。
     *
     * <p>这里全程是同一套 double 四则运算 + 单位四元数旋转，误差量级在 1e-16；
     * 1e-9 既能挡住"真错了"，又不会因为 {@code rotationBetween} 里 {@code setFromNormalized} 的
     * 归一化误差而假红。
     */
    private static final double EPS = 1e-9;

    /** A 门：世界原点上方，基底 (X, Y)，法向 +Z。 */
    private static PortalGeometry doorA() {
        return new PortalGeometry(new Vector3d(0, 64, 0), AXIS_W, AXIS_H, WIDTH, HEIGHT);
    }

    /** B 门：同基底、正 +16 格。同基底的变换退化成绕 Y 的 180°，方向断言因此是精确值而非近似。 */
    private static PortalGeometry doorB() {
        return new PortalGeometry(new Vector3d(16, 64, 0), AXIS_W, AXIS_H, WIDTH, HEIGHT);
    }

    /** 实体入射点：门面上方 1 格、法向 +2.5 格（还没到门平面，正在往 -Z 飞）。 */
    private static Vector3d entryPoint() {
        return new Vector3d(1.0, 65.0, 2.5);
    }

    /**
     * 造一个「匀速平动的参考系」速度场。
     *
     * <p>形状刻意与 {@code SableCompat} 直供路径一致：{@code angular} 归零、{@code center} 取采样点
     * （见 {@code SableVelocityUnits#pointVelocityToFrame} 的注释——点速度已含 {@code ω × r}，
     * 再补一项就是重复计算）。这样本文件的算例与生产路径的输入同形，而不是另一种理想化的速度场。
     */
    private static FrameVelocity movingFrame(Vector3d velocity, Vector3d sampledAt) {
        return new FrameVelocity(velocity, new Vector3d(), sampledAt);
    }

    // ------------------------------------------------------------------
    // S1：静止门 + 实体以 0.5 格/tick 穿过 —— 只有方向被旋转，模长不变
    // ------------------------------------------------------------------

    /**
     * 静止门（两侧 {@code FrameVelocity.ZERO}）：出射速度<b>模长不变</b>，方向按基底旋转。
     *
     * <p>这是回归基线。它同时钉住两件事：
     * <ol>
     *   <li>{@code mapVelocity} 在零速度场下必须退化成纯旋转（任何缩放都是 bug：玩家会觉得
     *       "每次过门都被加速/减速一点"，而这种偏差在单次实验里几乎看不出来）；</li>
     *   <li>旋转是<b>刚体</b>旋转（行列式 +1），不是镜像。同基底时它就是 {@code diag(-1,+1,-1)}，
     *       所以 {@code -Z} 的入射速度必须变成 {@code +Z}——如果哪天有人把 {@code mapPosition} 的
     *       {@code (width - u, v, -d)} 写成别的形式，这条会立刻红。</li>
     * </ol>
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100)
    public static void testStaticDoorsPreserveSpeedMagnitude(GameTestHelper helper) {
        PortalGeometry a = doorA();
        PortalGeometry b = doorB();
        Vector3d pIn = entryPoint();
        Vector3d vIn = new Vector3d(0, 0, -SHIP_SPEED);

        Vector3d vOut = PortalTransform.mapVelocity(a, b, pIn, vIn, FrameVelocity.ZERO, FrameVelocity.ZERO);

        check(Math.abs(vOut.length() - SHIP_SPEED) < EPS,
                "静止门改变了速度模长：|v_out|=" + vOut.length() + "，期望 " + SHIP_SPEED);
        checkVector(vOut, new Vector3d(0, 0, SHIP_SPEED),
                "静止门两侧同基底时 -Z 的入射速度应变成 +Z");
        // 再单独钉一次"翻转"这个事实本身：入射与出射之差必须是 2 倍船速（+0.5 减去 -0.5）。
        // 上一条已经断言了出射是 +Z，这条的价值在于把"翻转"与"模长不变"绑成一句话，
        // 失败信息里直接给出 2·v 这个期望值，排查时不必再手算一次。
        double flip = vOut.sub(vIn, new Vector3d()).length();
        check(Math.abs(flip - 2 * SHIP_SPEED) < EPS,
                "入射与出射之差应为 2 倍船速（方向翻转），实际 " + flip);

        // 落点也一起钉住：下面几条用例用 mapPosition 的结果去求目标侧速度，
        // 落点算错的话 dstFrame.at() 会在错误的点上采样，而那种错在方向断言里看不出来。
        Vector3d pOut = PortalTransform.mapPosition(a, b, pIn);
        checkVector(pOut, new Vector3d(17, 65, -2.5), "落点应为 (17,65,-2.5)（u->W-u, d->-d）");

        helper.succeed();
    }

    // ------------------------------------------------------------------
    // S3：源门以 0.5 格/tick 朝实体移动、实体相对门静止（v_in = 0）—— ⚠️ 已知缺陷
    // ------------------------------------------------------------------

    /**
     * 源门（船上的门）以 0.5 格/tick 朝实体移动、实体相对门静止（{@code v_in = 0}）时，
     * <b>当前实现会把实体以 0.5 格/tick 弹出去</b>。
     *
     * <h2>⚠️ 已知缺陷（本断言锁的是「当前行为」，不是「正确行为」）</h2>
     *
     * <p><b>期望</b>：0。实体相对源参考系静止，目标参考系也静止，过门后应当<b>相对目标门静止</b>
     * ——这正是 {@code docs/VELOCITY.md} 5.2 节的核心判据
     * {@code |(v_out - dst.at(p_out)) - R·(v_in - src.at(p_in))| ≈ 0}。
     *
     * <p><b>实际</b>：0.5 格/tick，方向与入射方向相反（沿源门的运动方向射出）。
     * 算式是 {@code 0 - 0.5 = -0.5}，旋转后变成 {@code +0.5}：
     * {@code mapVelocity} <b>假设</b>传入的 {@code v} 是"世界系绝对速度、已经含了参考系的携带速度"，
     * 于是先扣掉 {@code srcFrame.at(p)}。但 {@code Entity#getDeltaMovement()} 在 Sable 载具上
     * <b>并不含</b>船的携带速度——Sable 是靠每 tick 直接改写实体位置来携带实体的
     * （{@code EntitySubLevelUtil#setOldPosNoMovement} 把 xOld/xo 全设成同一个位置值，
     * 位移在插值层面就被抹平了，根本没有"速度"可言）。于是这一步减掉的是<b>本就不存在的量</b>，
     * 等于把实体反向弹射了一个船速。
     *
     * <p>这条与 {@code docs/VELOCITY.md} 5.5 节的【未验证】推断完全吻合；本测试把它从"推断"
     * 升级成"用真值钉住的事实"。
     *
     * <h2>缺陷不在 {@code mapVelocity} 里（别去改它）</h2>
     *
     * <p>{@code mapVelocity} 自己的契约是明确的，而且已被既有单测钉死：
     * {@code PortalTransformTest#testSourceFrameVelocityIsSubtracted} 传
     * {@code v = 船速} 时断言出射为 0——那正是"入参是世界速度、参考系速度已含在里面"的语义。
     * 所以本用例<b>不是</b>在说 {@code mapVelocity} 算错了；它说的是：当调用方把
     * {@code getDeltaMovement()} 原样传进来（而 Sable 载具上的这个值<b>不含</b>船速）时，
     * 那个"减"就扣掉了本不存在的量。缺陷在<b>调用约定</b>上，不在算式里。
     *
     * <h2>为什么不在这里把断言改成期望值（0）</h2>
     *
     * <p>那会让 CI 立刻变红，而修法<b>不在这个函数里</b>：要么让调用方传
     * {@code v_in + srcFrame.at(p)}（把 {@code deltaMovement} 还原成世界速度），要么改用
     * "相对进、相对出"的入口（{@code PortalTransform#mapRelativeVelocity}）。两者都改
     * {@code PortalTeleportService#teleport}，而该文件本轮在禁改名单里。
     *
     * <p>也正因为修法在调用方，<b>本用例不会因为修复而变红</b>：它锁的是"把 deltaMovement
     * 原样当世界速度传进来会发生什么"这个<b>边界行为快照</b>，输入不变、输出就不变。
     * 会随修复而变化的，是端到端用例（真跑一艘船过门）。所以这里不写"修好后请改成 0"，
     * 只写"这是当前边界行为 + 缺陷在哪一侧"。
     *
     * <p>同时注意 S2（下一条）是<b>通过</b>的：目标侧 {@code +dstFrame.at(p_out)} 是"加"，
     * 方向正确；只有源侧的"减"假设了错误的 {@code v} 语义。一加一减的不对称，
     * 就是这条缺陷的全部来源。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100)
    public static void testMovingSourceDoorEjectsRelativelyAtRestEntityKnownDefect(GameTestHelper helper) {
        PortalGeometry a = doorA();
        PortalGeometry b = doorB();
        Vector3d pIn = entryPoint();

        // 船以 0.5 格/tick 朝实体所在的一侧（+Z）移动；实体站在甲板上，deltaMovement 仍是 0。
        FrameVelocity shipFrame = movingFrame(new Vector3d(0, 0, SHIP_SPEED), pIn);

        Vector3d vOut = PortalTransform.mapVelocity(a, b, pIn, new Vector3d(0, 0, 0),
                shipFrame, FrameVelocity.ZERO);

        // ⚠️ 已知缺陷的行为快照：把 deltaMovement(0) 原样当"世界速度"传进来，出射被弹射一个船速。
        // 相对语义下的正确值是 0（详见本方法注释与 docs/VELOCITY.md 5.5）。
        check(Math.abs(vOut.length() - SHIP_SPEED) < EPS,
                "边界行为快照：deltaMovement 当世界速度传入时应被弹射一个船速。"
                        + "若这里变成 0，说明 mapVelocity 的入参语义被改成了相对速度——"
                        + "那是接口变更，需要同步改 PortalTransform 的类注释与既有单测。实际 |v_out|="
                        + vOut.length());
        check(vOut.z > 0,
                "弹射方向应与入射方向相反（入射 -Z、射出 +Z），实际 " + vOut);
        // 目标侧速度为 0，所以"相对目标门的速度"就等于绝对速度：0.5 格/tick = 10 格/秒，
        // 这就是玩家在静止门前被"甩出去"的量级。调用方修好之后这个量级会归零（端到端可见），
        // 而本用例的输入不变，所以这里不再写第二遍同样的比较。

        helper.succeed();
    }

    // ------------------------------------------------------------------
    // S2：目标门以 0.5 格/tick 移动、实体相对门静止 —— 出射继承目标门速度
    // ------------------------------------------------------------------

    /**
     * 目标门（船上的门）以 0.5 格/tick 移动、实体相对门静止（{@code v_in = 0}）时，
     * 出射速度必须<b>继承目标门速度</b>：{@code v_out = 0.5}，且过门后相对目标门静止。
     *
     * <p>这条是 S3 的对照组，也是"一加一减"里"加"的那一半：{@code + dstFrame.at(p_out)} 不依赖
     * {@code v_in} 的语义，只要 {@code v_in} 与 {@code srcFrame} 都为零，结果就纯粹是目标侧速度。
     * 它通过而 S3 失败，正好把缺陷定位到"源侧的减法"，而不是"整套映射错了"。
     *
     * <p>断言用<b>相对量</b>收尾（{@code |v_out - dstFrame.at(p_out)| ≈ 0}），而不是只比 0.5：
     * 5.2 节明确写了"过门后相对甲板静止"才是正确性判据，世界坐标下两者都在动，
     * 只比绝对速度会把"漏了切向速度"也判成通过。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100)
    public static void testMovingDestinationDoorIsInherited(GameTestHelper helper) {
        PortalGeometry a = doorA();
        PortalGeometry b = doorB();
        Vector3d pIn = entryPoint();
        Vector3d pOut = PortalTransform.mapPosition(a, b, pIn);

        FrameVelocity destinationShip = movingFrame(new Vector3d(0, 0, SHIP_SPEED), pOut);

        Vector3d vOut = PortalTransform.mapVelocity(a, b, pIn, new Vector3d(0, 0, 0),
                FrameVelocity.ZERO, destinationShip);

        checkVector(vOut, new Vector3d(0, 0, SHIP_SPEED), "出射速度应继承目标门速度 0.5 格/tick");
        check(Math.abs(vOut.sub(destinationShip.at(pOut), new Vector3d()).length()) < EPS,
                "过门后应相对目标门静止，实际相对速度 " + vOut.sub(destinationShip.at(pOut), new Vector3d()));

        helper.succeed();
    }

    // ------------------------------------------------------------------
    // 通用不变量：旋转到另一套基底、且两侧都带角速度时，相对速度仍然守恒
    // ------------------------------------------------------------------

    /**
     * 把目标门换成<b>另一套基底</b>（{@code axisW = +Z}，法向 {@code -X}），两侧参考系都带角速度，
     * 断言"相对速度守恒"这条不变量仍然成立。
     *
     * <p>为什么要有这一条：上面三条用例的两侧基底相同，旋转退化成 {@code diag(-1,+1,-1)}，
     * 于是"把基向量当行而不是当列"这类转置错误<b>完全看不出来</b>——本仓库历史上真的踩过一次
     * （{@code rotationBetween} 用 9 参构造器导致整体差 180°，轴对齐门掩盖了它，船载的非轴对齐门一上就炸）。
     * 这里用不同基底把旋转矩阵逼成非对角阵，再断言两条物理上无可争议的事实：
     * <ol>
     *   <li>门宽方向的速度映射到目标门的宽方向（{@code ±axisW}）；</li>
     *   <li>法向的速度映射到目标门的法向（{@code ±normal}），且模长不变。</li>
     * </ol>
     * 这两条不依赖实现细节（不重算旋转矩阵），所以不会退化成"把实现抄一遍"的空断言。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100)
    public static void testRelativeVelocitySurvivesRotatedBasis(GameTestHelper helper) {
        PortalGeometry a = doorA();
        // 目标门：宽沿 +Z、高沿 +Y ⇒ 法向 = (+Z)×(+Y) = -X
        PortalGeometry rotated = new PortalGeometry(new Vector3d(16, 64, 0),
                new Vector3d(0, 0, 1), new Vector3d(0, 1, 0), WIDTH, HEIGHT);

        Vector3d pIn = entryPoint();
        Vector3d pOut = PortalTransform.mapPosition(a, rotated, pIn);

        // ① 沿门宽方向的速度：出射后必须仍沿目标门的宽方向，模长不变
        Vector3d alongWidth = new Vector3d(SHIP_SPEED, 0, 0);
        Vector3d widthOut = PortalTransform.mapVelocity(a, rotated, pIn, alongWidth,
                FrameVelocity.ZERO, FrameVelocity.ZERO);
        check(Math.abs(widthOut.length() - SHIP_SPEED) < EPS,
                "宽方向速度模长应保持 " + SHIP_SPEED + "，实际 " + widthOut.length());
        check(Math.abs(Math.abs(widthOut.normalize(new Vector3d()).dot(rotated.axisW())) - 1.0) < 1e-9,
                "宽方向速度应映射到目标门的宽方向，实际 " + widthOut);

        // ② 沿法向（入射方向）的速度：出射后必须沿目标门法向，且方向翻转（-N -> +N'）
        Vector3d alongNormal = new Vector3d(0, 0, -SHIP_SPEED);
        Vector3d normalOut = PortalTransform.mapVelocity(a, rotated, pIn, alongNormal,
                FrameVelocity.ZERO, FrameVelocity.ZERO);
        check(Math.abs(normalOut.length() - SHIP_SPEED) < EPS,
                "法向速度模长应保持 " + SHIP_SPEED + "，实际 " + normalOut.length());
        check(Math.abs(Math.abs(normalOut.normalize(new Vector3d()).dot(rotated.normal())) - 1.0) < 1e-9,
                "法向速度应映射到目标门法向，实际 " + normalOut);
        check(normalOut.dot(rotated.normal()) > 0,
                "入射方向 -N 应映射成 +N'（穿出而不是穿回），实际 " + normalOut);

        // ③ 两侧都带角速度时，相对速度的模长仍然守恒（这是 5.2 节判据的等价形式）
        FrameVelocity srcFrame = new FrameVelocity(new Vector3d(0.1, 0, 0.2),
                new Vector3d(0, 0.05, 0), new Vector3d(0, 64, 0));
        FrameVelocity dstFrame = new FrameVelocity(new Vector3d(-0.05, 0.02, 0.3),
                new Vector3d(0.02, 0, -0.03), new Vector3d(16, 64, 0));
        Vector3d vIn = new Vector3d(0.2, -0.1, -SHIP_SPEED);
        Vector3d vOut = PortalTransform.mapVelocity(a, rotated, pIn, vIn, srcFrame, dstFrame);

        double relIn = vIn.sub(srcFrame.at(pIn), new Vector3d()).length();
        double relOut = vOut.sub(dstFrame.at(pOut), new Vector3d()).length();
        check(Math.abs(relIn - relOut) < EPS,
                "相对速度模长不守恒：入 " + relIn + " 出 " + relOut
                        + "（角速度项 ω×r 在两侧都必须被正确计入）");

        helper.succeed();
    }

    // ------------------------------------------------------------------
    // 诊断日志：一行、可 grep、开关默认关闭
    // ------------------------------------------------------------------

    /**
     * 验证 {@link VelocityDiagnostics} 的格式与开关语义。
     *
     * <p>为什么要用测试钉住"日志格式"这种看起来无关紧要的东西：这条日志存在的<b>唯一目的</b>就是
     * 被 {@code grep '[velocity] cross'} 抓出来再按字段切分。一旦有人加了个换行、把小数点本地化成逗号、
     * 或者把 {@code -0.0} 原样写出来，日志还在、但所有比对脚本静默失效——而"日志看起来正常"
     * 恰恰是最难发现的那类故障。
     *
     * <p>开关语义单独断言（默认关闭、{@code =true} 打开、{@code =false} 关闭），
     * 因为默认开着的话每 tick 都可能刷屏，而 Sable 直供路径是每 tick 每端点一次的调用频度。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100)
    public static void testVelocityDiagnosticsLineIsGrepAble(GameTestHelper helper) {
        // ① 默认关闭：属性不存在时必须 false。CI 与本机都没设这个属性。
        String previous = System.getProperty(VelocityDiagnostics.PROPERTY);
        if (previous == null) {
            check(!VelocityDiagnostics.enabled(), "系统属性未设置时诊断日志必须默认关闭");
        }

        // ② 打开后真的能产出一行，且字段齐全
        UUID entity = UUID.fromString("00000000-0000-0000-0000-0000000000a1");
        Vector3d pIn = entryPoint();
        VelocityDiagnostics.Crossing crossing = new VelocityDiagnostics.Crossing(
                entity, "minecraft:overworld", "minecraft:the_nether",
                pIn,
                new Vector3d(0, 0, -SHIP_SPEED),          // v_in
                new Vector3d(0, 0, SHIP_SPEED),           // v_src（船朝实体开来）
                new Vector3d(),                           // v_dst（目标侧静止）
                new Vector3d(17, 65, -2.5),               // p_out
                new Vector3d(0, 0, SHIP_SPEED),           // v_out（S3 的弹射值，见上面那条用例）
                VelocityDiagnostics.Source.DIRECT,
                VelocityDiagnostics.Source.FALLBACK);

        String line = VelocityDiagnostics.format(crossing);
        check(line.indexOf('\n') < 0 && line.indexOf('\r') < 0,
                "诊断日志必须是单行，否则 grep 断掉：" + line);
        check(line.startsWith(VelocityDiagnostics.MARKER),
                "行首必须是 grep 锚点 " + VelocityDiagnostics.MARKER + "，实际 " + line);
        check(line.contains("entity=" + entity), "缺 entity 字段：" + line);
        check(line.contains("src=minecraft:overworld") && line.contains("dst=minecraft:the_nether"),
                "缺源/目标维度：" + line);
        check(line.contains("v_in=(0.000,0.000,-0.500)"), "v_in 格式/数值不对：" + line);
        check(line.contains("v_out=(0.000,0.000,0.500)"), "v_out 格式/数值不对：" + line);
        // 直供/降级标记必须两侧都在：这是「装了 Sable 却一直走降级」唯一的一眼可见处
        check(line.contains("src_v=direct") && line.contains("dst_v=fallback"),
                "缺直供/降级标记：" + line);

        // ③ 零向量不能写成 -0.000：同一个物理值出现两种文本会让比对脚本产生假差异
        String zeroLine = VelocityDiagnostics.format(new VelocityDiagnostics.Crossing(
                entity, "a", "b", new Vector3d(), new Vector3d(-0.0, 0.0, -0.0),
                new Vector3d(), new Vector3d(), new Vector3d(), new Vector3d(),
                VelocityDiagnostics.Source.WORLD, VelocityDiagnostics.Source.MISSING));
        check(zeroLine.contains("v_in=(0.000,0.000,0.000)"), "-0.0 必须折成 0.000：" + zeroLine);

        // ④ 开关：打开时真的打一条进日志（runGameTestServer 的日志里可以直接 grep 到），关掉后不打
        try {
            System.setProperty(VelocityDiagnostics.PROPERTY, "true");
            check(VelocityDiagnostics.enabled(), "aeroportal.velocityDebug=true 时应打开");
            VelocityDiagnostics.log(crossing);
            System.setProperty(VelocityDiagnostics.PROPERTY, "false");
            check(!VelocityDiagnostics.enabled(), "aeroportal.velocityDebug=false 时应关闭");
            VelocityDiagnostics.log(crossing);   // 关闭状态下必须静默，不能有异常
        } finally {
            // 系统属性是整个 JVM 共享的：不还原就会污染同批次后面的测试
            if (previous == null) {
                System.clearProperty(VelocityDiagnostics.PROPERTY);
            } else {
                System.setProperty(VelocityDiagnostics.PROPERTY, previous);
            }
        }

        helper.succeed();
    }

    // ------------------------------------------------------------------
    // 断言工具
    // ------------------------------------------------------------------

    /**
     * 带消息的断言。
     *
     * <p>不直接用 {@code helper.assertTrue}：它的重载在不同版本间不一致
     * （有的第二参是"失败前等待的 tick 数"而不是消息），传字符串会编译失败。
     * 与 {@code PortalTeleportGameTest#check} 保持同一种写法，读两处代码时不必切换心智模型。
     */
    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    /** 逐分量比较，报错时把期望值与实际值一起打出来——只报"不相等"在三维向量上几乎没法排查。 */
    private static void checkVector(Vector3d actual, Vector3d expected, String what) {
        check(actual.sub(expected, new Vector3d()).length() < EPS,
                what + "：期望 " + expected + "，实际 " + actual);
    }
}

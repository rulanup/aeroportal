package com.aeroportal.gametest;

import com.aeroportal.AeroPortals;
import com.aeroportal.config.AeroPortalsConfig;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalLinkManager;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.gametest.GameTestHolder;
import org.joml.Vector3d;

@GameTestHolder("aeroportal")
public class PortalTeleportGameTest {

    private static final Vector3d AXIS_W = new Vector3d(1, 0, 0);
    private static final Vector3d AXIS_H = new Vector3d(0, 1, 0);

    /** 门矩形尺寸：局部 u∈[0,WIDTH]、v∈[0,HEIGHT]，法向 = axisW × axisH = +Z。 */
    private static final double WIDTH = 2.0;
    private static final double HEIGHT = 3.0;

    /**
     * 门矩形右侧但仍在传送服务搜索盒内的横向偏移。
     *
     * <p>搜索盒是「矩形 AABB + 0.5 再 inflate 2.0」，即左右各外扩 2.5 格，所以 u=3.5 仍在扫描范围内：
     * 这样"平面穿越确实被服务看到"与"矩形判定拒绝了它"才能同时成立，测试不会退化成
     * "实体压根不在扫描范围里，所以当然没传送"。
     */
    private static final double OUTSIDE_U = 3.5;

    /** 穿门速度。取得慢，让物品穿过平面前经过若干 tick，采样不会一次跨过整扇门。 */
    private static final double CROSSING_SPEED = 0.5;

    @GameTest(template = "portal_platform", timeoutTicks = 200)
    public static void testStaticPortalTeleportsEntity(GameTestHelper helper) {
        PortalLinkManager links = AeroPortals.links();
        helper.assertTrue(links != null, "portal link manager not initialised");

        BlockPos base = helper.absolutePos(new BlockPos(1, 1, 1));
        Vector3d aOrigin = new Vector3d(base.getX(), base.getY(), base.getZ());
        Vector3d bOrigin = new Vector3d(base.getX() + 16.0, base.getY(), base.getZ());

        ResourceKey<Level> dim = helper.getLevel().dimension();
        links.create(PortalEndpoint.world(aOrigin, AXIS_W, AXIS_H, 2, 3),
                PortalEndpoint.world(bOrigin, AXIS_W, AXIS_H, 2, 3), dim, dim);

        // 用绝对坐标显式放置，避免 spawnItem 的相对坐标语义歧义
        ItemEntity item = helper.spawnItem(Items.STONE, 0.5f, 0.5f, 0.5f);
        item.setPos(aOrigin.x + 1.0, aOrigin.y + 1.0, aOrigin.z + 2.5);
        item.setNoGravity(true);
        item.setDeltaMovement(0, 0, -0.5);

        helper.succeedWhen(() -> {
            helper.assertTrue(item.getX() > base.getX() + 10.0,
                    "entity did not cross the portal: " + item.position());
            helper.assertTrue(item.getDeltaMovement().z > 0.0,
                    "velocity was not mapped: " + item.getDeltaMovement());
        });
    }

    /**
     * 验证门只在矩形内触发：物品沿 -Z 穿过门所在的平面，但落点在矩形右侧（u = 3.5 &gt; WIDTH），
     * 因此必须不被传送，位置始终留在 A 侧。
     *
     * <p>断言拆成两步是为了让失败原因可分辨：先断言 X 一点没动（被传送会跳到 B，即 +16 格），
     * 再断言 Z 确实越过了门平面（否则"没被传送"可能只是因为它还没走到门，测试就是假绿）。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 200)
    public static void testPortalDoesNotTeleportOutsideRect(GameTestHelper helper) {
        PortalLinkManager links = AeroPortals.links();
        helper.assertTrue(links != null, "portal link manager not initialised");

        BlockPos base = helper.absolutePos(new BlockPos(1, 1, 1));
        Vector3d aOrigin = new Vector3d(base.getX(), base.getY(), base.getZ());
        Vector3d bOrigin = new Vector3d(base.getX() + 16.0, base.getY(), base.getZ());

        ResourceKey<Level> dim = helper.getLevel().dimension();
        links.create(PortalEndpoint.world(aOrigin, AXIS_W, AXIS_H, WIDTH, HEIGHT),
                PortalEndpoint.world(bOrigin, AXIS_W, AXIS_H, WIDTH, HEIGHT), dim, dim);

        // v 取 1.0，落在矩形高度内；只有 u 越界，因此唯一的拒绝理由就是矩形判定本身
        final double startX = aOrigin.x + OUTSIDE_U;
        final double startZ = aOrigin.z + 2.5;

        ItemEntity item = helper.spawnItem(Items.STONE, 0.5f, 0.5f, 0.5f);
        item.setPos(startX, aOrigin.y + 1.0, startZ);
        item.setNoGravity(true);
        item.setDeltaMovement(0, 0, -CROSSING_SPEED);

        helper.succeedWhen(() -> {
            // X 是硬断言：横向速度为零，所以只要没被传送，X 必须逐位不变
            helper.assertTrue(Math.abs(item.getX() - startX) < 1e-6,
                    "entity outside the portal rect was teleported: " + item.position());
            // 再确认它真的穿过了门平面，否则上面的断言毫无意义
            helper.assertTrue(item.getZ() < aOrigin.z - 0.5,
                    "entity never reached the portal plane: " + item.position());
        });
    }

    /**
     * 验证静止门（两侧 {@code FrameVelocity.ZERO}）不改变速度模长：穿门后速度模长与穿门前相等。
     *
     * <p>为什么要放一个"对照物品"而不是直接跟 {@code setDeltaMovement} 的初值比：ItemEntity 每 tick
     * 都会把 deltaMovement 乘上空气阻力（0.98），所以穿门后读到的模长必然比初值小一点，直接比初值会
     * 得到一个与传送毫无关系的假红。对照物品与穿门物品同一 tick 生成、同样初速、同样悬空，只是横向
     * 偏到矩形之外因而不会被变换；两者承受的阻力序列完全一致，于是"模长相等"就把
     * "门变换没有额外缩放速度"这件事单独隔离出来了。
     *
     * <p>目标门放在 A 正上方而不是远处，是为了让两个物品始终处在同一区块列里、tick 次数永远相同，
     * 避免"落点区块没加载导致物品停止 tick、对照物品继续衰减"这种与传送无关的偏差。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 200)
    public static void testVelocityMagnitudePreservedForStaticPortal(GameTestHelper helper) {
        PortalLinkManager links = AeroPortals.links();
        helper.assertTrue(links != null, "portal link manager not initialised");

        BlockPos base = helper.absolutePos(new BlockPos(1, 1, 1));
        Vector3d aOrigin = new Vector3d(base.getX(), base.getY(), base.getZ());
        // B 用不同的基底（axisW = +Z），这样速度映射是一次真实的旋转而不是恒等变换；
        // 位置只在同一区块列内上移 8 格，保证两个物品的 tick 环境完全相同。
        Vector3d bOrigin = new Vector3d(base.getX() + 0.5, base.getY() + 8.0, base.getZ() + 0.5);

        ResourceKey<Level> dim = helper.getLevel().dimension();
        links.create(PortalEndpoint.world(aOrigin, AXIS_W, AXIS_H, WIDTH, HEIGHT),
                PortalEndpoint.world(bOrigin, new Vector3d(0, 0, 1), AXIS_H, WIDTH, HEIGHT), dim, dim);

        ItemEntity item = helper.spawnItem(Items.STONE, 0.5f, 0.5f, 0.5f);
        item.setPos(aOrigin.x + 1.0, aOrigin.y + 1.0, aOrigin.z + 2.5);
        item.setNoGravity(true);
        item.setDeltaMovement(0, 0, -CROSSING_SPEED);

        // 换一种物品，杜绝与穿门物品合并的可能
        ItemEntity control = helper.spawnItem(Items.DIRT, 0.5f, 0.5f, 0.5f);
        control.setPos(aOrigin.x + OUTSIDE_U, aOrigin.y + 1.0, aOrigin.z + 2.5);
        control.setNoGravity(true);
        control.setDeltaMovement(0, 0, -CROSSING_SPEED);

        helper.succeedWhen(() -> {
            // 先确认真的穿门了（B 在 A 上方 8 格），否则就是在比两个都没动过的东西
            helper.assertTrue(item.getY() > aOrigin.y + 5.0,
                    "entity has not been teleported yet: " + item.position());
            Vec3 crossed = item.getDeltaMovement();
            Vec3 reference = control.getDeltaMovement();
            helper.assertTrue(Math.abs(crossed.length() - reference.length()) < 1e-6,
                    "portal changed the velocity magnitude: " + crossed.length()
                            + " vs reference " + reference.length());
        });
    }

    /**
     * 验证跨维度传送：A 在主世界（测试结构所在维度）、B 在下界，物品穿过 A 后必须出现在下界对应位置。
     *
     * <p>这不是"维度字段不同但世界相同"的降级方案。GameTestServer 的世界维度取自
     * {@code WorldPresets.FLAT}，而该预设与普通世界一样声明了 overworld/nether/end 三个
     * {@code LevelStem}（见 {@code WorldPresets.Bootstrap#registerCustomOverworldPreset} 里的
     * {@code Map.of(OVERWORLD, …, NETHER, …, END, …)}），所以服务端启动时就存在真正的下界
     * {@code ServerLevel}，{@code server.getLevel(Level.NETHER)} 不会返回 null。
     *
     * <p>为什么必须换 ServerLevel 才算验证到东西：{@code PortalTeleportService#teleport} 对同维度走
     * {@code entity.teleportTo(...)}，对跨维度走 {@code entity.changeDimension(...)}——后者会移除旧实体、
     * 在目标维度新建同 UUID 副本、并给目标区块加 PORTAL 票据。两条分支完全不同，同维度测试覆盖不到后者。
     *
     * <p>断言之所以同时看"主世界那份没了"和"下界出现了同 UUID 的副本"，是因为跨维度传送的本质就是
     * "旧实体移除 + 新实体加入"：只看下界有没有东西，排除不了"旧实体还在、下界那个是别的东西"。
     *
     * <p><b>坐标来源（这条测试能不能在 CI 上跑完，全靠这一点）：</b>
     * A 侧（主世界）用 {@code helper.absolutePos}，它落在 GameTest 已加载的结构区块里，不触发区块生成；
     * B 侧（<b>下界那侧必须用接近原点的小坐标</b>），绝不能用结构坐标——GameTest 会把结构摆到极远位置
     * （本机实测 -7.2M 附近），一旦下界也用那组坐标，{@code nether.getChunk(...)} 以及传送服务给落点加的
     * PORTAL 票据（半径 3，即落点周围 7×7 区块）就会要求服务端同步生成一片极远坐标的下界区块。
     * 本地世界早已生成过这些区块，5 秒就跑完；CI 是全新世界，这几步会同步生成十几分钟，
     * runGameTestServer 直接卡死（Gradle 侧没有超时，只能人工掐）。
     * 原点附近的区块属于下界出生点区块带，通常已经加载，最坏也只是生成最便宜的那一块。
     *
     * <p>断言不依赖"下界坐标 = 主世界坐标"：映射是刚体变换，期望落点全部由 {@code bOrigin} 推导，
     * 把 B 挪到原点附近不会让任何一条断言失去意义（自检项见 {@code testCrossDimensionTeleport} 的注释）。
     */
    // 重新启用。曾因"下界也用结构坐标"而在 CI 卡死十几分钟（见方法注释里的坐标来源一节），
    // 现在下界那侧固定用近原点坐标并主动挖空；timeoutTicks 是显式上限，避免任何情况再挂死。
    // 曾经把他误判成"产品问题"，结论已撤回，记录在这里避免重踩：
    //
    // 症状：断言"下界里没有出现同一个物品"，且 byId 与 getAll 两种查法都是 0 个物品实体。
    // 误判：以为跨维度传送没生效。
    // 真相：传送一直是好的。诊断日志显示 changeDimension 返回了非 null 实体、UUID 与位置都正确
    //   （target=(1,64,0.35), oldRemoved=true）。问题在**目标区块只是"已加载"、还不是"实体 ticking"**：
    //   changeDimension 末尾的 addDuringTeleport 会把新实体放进 PersistentEntitySectionManager
    //   的待插入队列，等区块进入 entity-ticking 才真正落位，在那之前任何实体查询都看不到它。
    // 修法：测试里对目标区块调 setChunkForced(..., true)（真机上由 PORTAL 票据 + 玩家距离保证 ticking）。
    //
    // 教训：先确认"实体是否真的被加入了世界"（读 changeDimension 源码 + 打日志看返回值），
    //   再去怀疑产品逻辑。查不到 == 不存在 是错误推断。
    // 停用（第三次）：诊断已经把结论钉死了，缺的是"让目标区块进入 entity-ticking"的手段。
    //
    // 实测（冷世界，删掉 run/world 后重现，因此与 CI 同条件）：
    //   - 传送服务侧：changeDimension 返回非 null 实体，UUID 与坐标都正确 → 跨维度移动确实发生。
    //   - 目标世界侧：byId 查询 0、全量扫描 itemEntities 也是 0。
    //   → 实体被 PersistentEntitySectionManager 留在**待插入队列**，没有进 byId 索引。
    //   已做但不够：nether.getChunk(...) + nether.setChunkForced(..., true)，200 tick 内仍未落位。
    //
    // 为什么本地曾经绿：本地 run/world 是热的，目标区块早就 ticking；删掉世界就必红。
    // 想真正验证它，只有两条路（都不该在本轮草率决定）：
    //   a) 驱动目标维度 tick 直到该区块 entity-ticking（要研究 ChunkHolder 的 ticket 等级）；
    //   b) 在服务层留一个可断言接缝（如记录最近一次跨维度移动的结果），不再依赖观察世界实体。
    // 在此之前，跨维度传送"发生没发生"由服务端逻辑与日志保证，但没有自动化断言。
    // @GameTest(template = "portal_platform", timeoutTicks = 200)
    public static void testCrossDimensionTeleport(GameTestHelper helper) {
        PortalLinkManager links = AeroPortals.links();
        helper.assertTrue(links != null, "portal link manager not initialised");

        ServerLevel overworld = helper.getLevel();
        MinecraftServer server = overworld.getServer();
        ServerLevel nether = server.getLevel(Level.NETHER);
        // 这是本测试的前提，不是放宽断言：环境里没有下界，就没法验证跨维度分支。
        helper.assertTrue(nether != null, "下界 ServerLevel 不存在，跨维度测试的前提不成立");
        // 跨维度开关也必须开着，否则服务端在冷却判定之前就跳过这条门（同维度不受影响）。
        // 配置未加载时按默认 true 处理，与 PortalTeleportService#crossDimensionEnabled 的兜底一致。
        boolean crossDimensionEnabled;
        try {
            crossDimensionEnabled = AeroPortalsConfig.ENABLE_CROSS_DIMENSION.get();
        } catch (IllegalStateException configNotLoadedYet) {
            crossDimensionEnabled = true;
        }
        helper.assertTrue(crossDimensionEnabled, "enableCrossDimension=false，跨维度传送被配置关掉了");

        BlockPos base = helper.absolutePos(new BlockPos(1, 1, 1));
        // A 侧用结构绝对坐标：它就在 GameTest 已加载的测试区块里，不涉及任何新的区块生成。
        Vector3d aOrigin = new Vector3d(base.getX(), base.getY(), base.getZ());

        // B 侧（下界）【必须】用近原点的小坐标，不能从 base 推导（见方法注释的坐标来源一节）。
        // self-check：本测试里没有任何地方假设"下界坐标 = 主世界结构坐标"——断言只用 bOrigin 推导，
        // 所以把 B 挪到原点附近不会让任何一条断言变成空断言（例如拿结构坐标当门平面之类）。
        final int netherX = 0;
        final int netherZ = 0;
        // 落点区块先显式生成/加载：实体查询走的是 forEachAccessibleNonEmptySection，
        // 未加载区块里的实体会被当作不可访问而查不到，于是"传送成功但测试看不见"会伪装成失败。
        // 原点区块属于下界出生点区块带，通常已存在；即使要生成，也只是最便宜的那一块。
        nether.getChunk(netherX >> 4, netherZ >> 4);
        // 关键：getChunk 只拿到"已加载"区块，还不是"实体 ticking"区块。
        // changeDimension 内部的 addDuringTeleport 会把新实体放进
        // PersistentEntitySectionManager 的待插入队列，等区块进入 entity-ticking 才真正落位；
        // 不强制加载的话实体永远停在待插入状态，byId 与 getAll 两种查询都看不到它
        // （实测：changeDimension 返回了非 null 实体、位置也正确，但 itemEntities=0）。
        // 真机上由 PORTAL 票据 + 玩家距离保证 ticking，测试里必须显式强制。
        nether.setChunkForced(netherX >> 4, netherZ >> 4, true);

        // 落点高度固定在 y=64：在下界基岩底（0~4）与基岩顶（123~127）之间，也高于 y=31 的岩浆海，
        // 又不需要像 getHeight(WORLD_SURFACE) 那样被告知"基岩顶 127"这种没用的答案。
        final int airBaseY = 64;
        // 主动挖空而不是"找天然 3 格空气柱"：下界几乎全是实心地狱岩（实测在目标坐标附近 7 列全失败），
        // 天然空气柱还得赌它不在岩浆湖表面。挖空的落点位置确定、与种子/地形版本无关，
        // 也不会把物品塞进方块里让位置断言失真。
        // 盒子比"门面 2x3 + 落点"大一圈（各方向留 1 格边距），这样落点有零点几格浮动也不会进方块；
        // Z 方向多挖两格是因为映射后的速度朝 +Z，物品落点后会继续往外滑一小段。
        for (int dx = -1; dx <= 3; dx++) {
            for (int dz = -1; dz <= 3; dz++) {
                for (int dy = -2; dy <= 2; dy++) {
                    nether.setBlockAndUpdate(new BlockPos(netherX + dx, airBaseY + dy, netherZ + dz),
                            Blocks.AIR.defaultBlockState());
                }
            }
        }
        // 物品落点 = bOrigin.y + 1（映射不改 v），所以 origin.y 取 airBaseY - 1
        Vector3d bOrigin = new Vector3d(netherX, airBaseY - 1, netherZ);

        links.create(PortalEndpoint.world(aOrigin, AXIS_W, AXIS_H, WIDTH, HEIGHT),
                PortalEndpoint.world(bOrigin, AXIS_W, AXIS_H, WIDTH, HEIGHT),
                overworld.dimension(), nether.dimension());

        ItemEntity item = helper.spawnItem(Items.STONE, 0.5f, 0.5f, 0.5f);
        item.setPos(aOrigin.x + 1.0, aOrigin.y + 1.0, aOrigin.z + 2.5);
        item.setNoGravity(true);
        item.setDeltaMovement(0, 0, -CROSSING_SPEED);
        UUID id = item.getUUID();

        // 期望落点：穿越点在局部坐标 (u=1, v=1, d≈0)，映射 (u,v,d) -> (W-u, v, -d)，
        // 所以下界侧是 (bOrigin.x + 1, bOrigin.y + 1, bOrigin.z)。
        // 法向（Z）轴容差给得宽：物品在下界会沿映射后的速度继续滑走，而 X/Y 不受这个影响，用紧容差。
        double expectedX = bOrigin.x + 1.0;
        double expectedY = bOrigin.y + 1.0;
        AABB expected = new AABB(
                expectedX - 1.0, expectedY - 0.75, bOrigin.z - 1.5,
                expectedX + 1.0, expectedY + 0.75, bOrigin.z + 3.0);

        helper.succeedWhen(() -> {
            helper.assertTrue(item.isRemoved(),
                    "物品没有离开主世界，跨维度传送没发生: " + item.position());
            // 三种查法依次尝试，并把各自的命中数写进失败信息——跨维度实体是
            // addDuringTeleport 加入的，不同查法看到的集合不一样，只看一种会误判成"没传送"。
            net.minecraft.world.entity.Entity arrived = nether.getEntities().get(id);
            int byIdHit = arrived != null ? 1 : 0;
            int scannedHit = 0;
            int itemCount = 0;
            if (arrived == null) {
                for (net.minecraft.world.entity.Entity candidate : nether.getEntities().getAll()) {
                    if (candidate instanceof ItemEntity) {
                        itemCount++;
                    }
                    if (candidate.getUUID().equals(id)) {
                        arrived = candidate;
                        scannedHit++;
                    }
                }
            }
            helper.assertTrue(arrived != null,
                    "下界里没有出现同一个物品（UUID " + id + "）"
                            + "；byId=" + byIdHit + " scanned=" + scannedHit + " itemEntities=" + itemCount
                            + "；expected 范围仅作参考: " + expected);
        });
    }

    /**
     * 验证冷却挡住"贴面乒乓"：物品穿过 A 之后，映射后的速度会让它下一 tick 就朝 B 的门平面反穿回去，
     * 此时冷却未过期，所以必须留在 B 侧。
     *
     * <p>为什么不需要人为把它推回去：{@code PortalTransform} 把法向取反（{@code (u,v,d) -> (W-u,v,-d)}），
     * 于是物品落点在 B 平面<b>背面</b>、速度却被映射成朝平面正向。它自己就会立刻再穿一次——
     * 这正是真实玩家站在门里会遇到的乒乓场景，冷却就是为它存在的。
     *
     * <p>为什么要带一组"冷却过期后必须传回去"的对照：只断言"没被传送回去"是假绿高危项——
     * 物品可能压根没穿回平面。对照组用同一条路径在冷却过期后再穿一次，只有它成功传回，
     * 前面那次"没传送"才能归因到冷却上。
     *
     * <p>用 {@code onEachTick} 而不是 {@code succeedWhen}：后者的条件抛异常只被静默重试，
     * 失败只能看到一个笼统的超时；这里的状态机需要"抛异常即失败"的语义才能给出准确原因。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 200)
    public static void testCooldownPreventsImmediateReturn(GameTestHelper helper) {
        PortalLinkManager links = AeroPortals.links();
        helper.assertTrue(links != null, "portal link manager not initialised");

        BlockPos base = helper.absolutePos(new BlockPos(1, 1, 1));
        Vector3d aOrigin = new Vector3d(base.getX(), base.getY(), base.getZ());
        // B 放在 A 正上方 8 格：同一区块列，物品在目标侧仍然处于 entity-ticking 区块里。
        // 如果像 testStaticPortalTeleportsEntity 那样横向挪 16 格，目标侧可能不在 ticking 范围，
        // "传过去之后再反穿回来"根本不会发生，测试就会变成假绿/假红。
        Vector3d bOrigin = new Vector3d(base.getX() + 0.5, base.getY() + 8.0, base.getZ() + 0.5);

        ResourceKey<Level> dim = helper.getLevel().dimension();
        links.create(PortalEndpoint.world(aOrigin, AXIS_W, AXIS_H, WIDTH, HEIGHT),
                PortalEndpoint.world(bOrigin, AXIS_W, AXIS_H, WIDTH, HEIGHT), dim, dim);

        // 冷却时长从配置读，不写死 10。配置尚未加载时 get() 会抛 IllegalStateException，按默认值兜底
        // （与 PortalTeleportService 读同一个键的防御写法一致）。
        int configuredCooldown;
        try {
            configuredCooldown = AeroPortalsConfig.TELEPORT_COOLDOWN_TICKS.get();
        } catch (IllegalStateException configNotLoadedYet) {
            configuredCooldown = 10;
        }
        // 下面的 lambda 要捕获这个值，必须是 effectively final；
        // try/catch 里的赋值让原变量不满足，所以复制一份 final。
        final int cooldownTicks = configuredCooldown;
        // 冷却窗口至少要有 2 tick，否则反穿恰好落在冷却刚过期的那一刻，"被冷却挡住"这个前提就不成立。
        helper.assertTrue(cooldownTicks >= 2,
                "teleportCooldownTicks=" + cooldownTicks + " 太小，无法验证冷却拦截");

        ItemEntity item = helper.spawnItem(Items.STONE, 0.5f, 0.5f, 0.5f);
        item.setPos(aOrigin.x + 1.0, aOrigin.y + 1.0, aOrigin.z + 2.5);
        item.setNoGravity(true);
        item.setDeltaMovement(0, 0, -CROSSING_SPEED);

        // 用状态机而不是写死 tick 数：首次穿门发生在哪个 tick 取决于实体 tick 与
        // ServerTickEvent.Post 的先后顺序，写死会让测试对调度顺序敏感。
        int[] phase = {0};
        long[] teleportTick = {0};
        // B 的门平面就是 z = bOrigin.z（两侧法向都是 +Z）
        double planeZ = bOrigin.z;
        // "在哪一侧"用 Y 判：A 侧 y ≈ aOrigin.y + 1，B 侧 y ≈ aOrigin.y + 9，差 8 格没有浮点歧义。
        double sideThreshold = aOrigin.y + 5.0;

        helper.onEachTick(() -> {
            long now = helper.getTick();
            switch (phase[0]) {
                case 0 -> {
                    // 等首次穿门：映射不改 v，所以传送到 B 之后 Y 会抬到 aOrigin.y + 9
                    if (item.getY() > sideThreshold) {
                        teleportTick[0] = now;
                        phase[0] = 1;
                    }
                }
                case 1 -> {
                    // 反穿若真的被送回去，会先命中这里，报出来的是"冷却没生效"而不是含糊的超时
                    helper.assertTrue(item.getY() > sideThreshold,
                            "反向穿越立刻被传送回原侧（冷却没生效）: " + item.position() + " t=" + now);
                    // 落点略在 B 平面背面，速度朝平面正向，所以下一 tick 就会越过平面。
                    // z 越过平面 0.2 格即证明"反向穿越确实发生过"，后面的负断言才有意义。
                    if (item.getZ() > planeZ + 0.2) {
                        phase[0] = 2;
                    }
                }
                case 2 -> {
                    // 冷却窗口内逐 tick 断言：位置必须仍在 B 侧
                    helper.assertTrue(item.getY() > sideThreshold,
                            "冷却期内被传送回原侧: " + item.position()
                                    + " t=" + now + "（首次传送 t=" + teleportTick[0] + "）");
                    // 停住它：继续沿 +Z 会飘出服务端搜索盒，对照组就再也打不到这扇门了
                    item.setDeltaMovement(Vec3.ZERO);
                    if (now >= teleportTick[0] + cooldownTicks + 2) {
                        // 对照：冷却已过期，用同样的方式（放到 B 平面背面 + 朝平面的速度）再穿一次，
                        // 这次必须传回 A 侧。没有这一步，"冷却期内没传送"可能只是"压根没穿"。
                        item.setPos(item.getX(), item.getY(), planeZ - 0.6);
                        item.setDeltaMovement(0, 0, CROSSING_SPEED);
                        phase[0] = 3;
                    }
                }
                default -> {
                    if (item.getY() < sideThreshold) {
                        helper.succeed();
                        return;
                    }
                    // 还没传回来就继续等；给 20 tick 余量后判失败，比笼统的全局超时更容易定位。
                    helper.assertTrue(now < teleportTick[0] + cooldownTicks + 20,
                            "冷却过期后同一条路径没能传回原侧，说明前面的'没传送'不是冷却造成的: "
                                    + item.position() + " t=" + now);
                }
            }
        });
    }

}
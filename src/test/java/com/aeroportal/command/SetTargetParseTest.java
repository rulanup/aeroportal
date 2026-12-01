package com.aeroportal.command;

import com.aeroportal.portal.FrameSpace;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalLink;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * /aeroportal settarget 的纯解析层，外加它依赖的短码匹配与 list 行格式。
 *
 * <p>与 {@link CommandParseExtendedTest} 同一纪律：全程不碰 {@code Level.OVERWORLD} 之类的静态常量——
 * 纯 JUnit 没跑 Bootstrap，加载 {@link Level} 会触发注册表静态初始化并直接崩。维度键一律现造。
 */
class SetTargetParseTest {

    private static final ResourceKey<Level> OVERWORLD_KEY = dim("minecraft:overworld");
    private static final ResourceKey<Level> NETHER_KEY = dim("minecraft:the_nether");

    private static ResourceKey<Level> dim(String id) {
        return ResourceKey.create(Registries.DIMENSION, ResourceLocation.parse(id));
    }

    private static PortalEndpoint endpoint(double x, double y, double z) {
        return PortalEndpoint.world(new Vector3d(x, y, z), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0),
                2.0, 3.0);
    }

    // ---------- 只给维度：B 端点坐标保持不变 ----------

    @Test
    void testDimensionOnlyLeavesCoordinatesUnset() {
        Optional<AeroPortalsCommand.SetTargetArgs> parsed =
                AeroPortalsCommand.parseSetTarget(new String[]{"minecraft:the_nether"});
        assertTrue(parsed.isPresent());
        assertEquals(NETHER_KEY, parsed.get().dimB());
        // coords 为 null 是约定：没给坐标就不许搬门，命令层会原样保留 B 端点
        assertNull(parsed.get().coords());
    }

    @Test
    void testDimensionWithCoordinatesParsesExactBlockPos() {
        Optional<AeroPortalsCommand.SetTargetArgs> parsed =
                AeroPortalsCommand.parseSetTarget(new String[]{"minecraft:the_nether", "-12", "70", "33"});
        assertTrue(parsed.isPresent());
        assertEquals(NETHER_KEY, parsed.get().dimB());
        assertEquals(new BlockPos(-12, 70, 33), parsed.get().coords());
    }

    // ---------- 维度省略 ----------

    @Test
    void testMissingDimensionIsRejected() {
        // 空参数：settarget 至少要有维度
        assertTrue(AeroPortalsCommand.parseSetTarget(new String[]{}).isEmpty());
        assertTrue(AeroPortalsCommand.parseSetTarget(null).isEmpty());
        // 只给坐标、没给维度：既可能是"只挪坐标"，也可能是打漏了维度，纯函数不猜
        assertTrue(AeroPortalsCommand.parseSetTarget(new String[]{"1", "64", "1"}).isEmpty());
        // 首参语法上不是维度时必须拒绝（带空格 = 非法资源位置）
        assertTrue(AeroPortalsCommand.parseSetTarget(new String[]{"north west"}).isEmpty());
        // 但 "north" 本身是**合法的资源位置**（补全成 minecraft:north）：纯函数只做语法校验，
        // 存在性由命令在运行时用 server.getLevel 兜底。这里断言"被接受"才是真实契约——
        // 若把存在性也塞进纯函数，测试环境就得有注册表，纯函数也就不纯了。
        assertTrue(AeroPortalsCommand.parseSetTarget(new String[]{"north"}).isPresent());
    }

    // ---------- 维度非法 ----------

    @Test
    void testInvalidDimensionIsRejected() {
        // 路径里不允许空格
        assertTrue(AeroPortalsCommand.parseSetTarget(new String[]{"minecraft:the nether"}).isEmpty());
        // 命名空间/路径只允许小写
        assertTrue(AeroPortalsCommand.parseSetTarget(new String[]{"Minecraft:Overworld"}).isEmpty());
        assertTrue(AeroPortalsCommand.parseSetTarget(new String[]{"not a dim"}).isEmpty());
        // 维度写错时即便坐标齐了也要整体失败，不能"维度没懂、坐标先用了"
        assertTrue(AeroPortalsCommand.parseSetTarget(
                new String[]{"bad dim!", "1", "64", "1"}).isEmpty());
    }

    @Test
    void testTwoDimensionsWithoutCoordinatesAreRejected() {
        // 第二个维度不是坐标也不是可选参数：多余参数一律拒绝，别把打错字静默吃掉
        assertTrue(AeroPortalsCommand.parseSetTarget(
                new String[]{"minecraft:the_nether", "minecraft:overworld"}).isEmpty());
    }

    // ---------- 坐标给一半 ----------

    @Test
    void testHalfGivenCoordinatesAreRejected() {
        assertTrue(AeroPortalsCommand.parseSetTarget(new String[]{"minecraft:the_nether", "1"}).isEmpty());
        assertTrue(AeroPortalsCommand.parseSetTarget(new String[]{"minecraft:the_nether", "1", "64"}).isEmpty());
        // 多给一个也不算合法：恰好 0 个或 3 个坐标
        assertTrue(AeroPortalsCommand.parseSetTarget(
                new String[]{"minecraft:the_nether", "1", "64", "1", "extra"}).isEmpty());
    }

    // ---------- 坐标非法 ----------

    @Test
    void testNonNumericCoordinatesAreRejected() {
        assertTrue(AeroPortalsCommand.parseSetTarget(
                new String[]{"minecraft:the_nether", "x", "64", "1"}).isEmpty());
        assertTrue(AeroPortalsCommand.parseSetTarget(
                new String[]{"minecraft:the_nether", "1", "64", "abc"}).isEmpty());
        // 小数不是方块坐标
        assertTrue(AeroPortalsCommand.parseSetTarget(
                new String[]{"minecraft:the_nether", "1.5", "64", "1"}).isEmpty());
        // 超出 int 的坐标：BlockPos 存不下，必须在解析阶段就拒绝，不能截断成一个假坐标
        assertTrue(AeroPortalsCommand.parseSetTarget(
                new String[]{"minecraft:the_nether", "99999999999", "64", "1"}).isEmpty());
    }

    // ---------- 短码歧义（settarget 与 remove 共用的查找） ----------

    @Test
    void testAmbiguousShortIdIsReportedNotPicked() {
        UUID first = UUID.fromString("1a2b3c4d-0000-0000-0000-000000000001");
        UUID second = UUID.fromString("1a2b3c4d-0000-0000-0000-000000000002");
        List<UUID> ids = List.of(first, second);

        AeroPortalsCommand.IdLookup lookup = AeroPortalsCommand.matchIdPrefix("1a2b3c4d", ids);
        // 改错门的后果比删错门更隐蔽：这里必须报冲突，绝不能随手挑一扇
        assertEquals(AeroPortalsCommand.IdLookupStatus.AMBIGUOUS, lookup.status());
        assertNull(lookup.id());
        assertEquals(2, AeroPortalsCommand.matchingIds("1a2b3c4d", ids).size());

        // 加长到整串就能唯一定位
        AeroPortalsCommand.IdLookup narrowed =
                AeroPortalsCommand.matchIdPrefix("1a2b3c4d-0000-0000-0000-000000000002", ids);
        assertEquals(AeroPortalsCommand.IdLookupStatus.MATCHED, narrowed.status());
        assertEquals(second, narrowed.id());
    }

    @Test
    void testInvalidAndUnknownShortIdsAreDistinguished() {
        List<UUID> ids = List.of(UUID.fromString("1a2b3c4d-0000-0000-0000-000000000001"));
        assertEquals(AeroPortalsCommand.IdLookupStatus.INVALID,
                AeroPortalsCommand.matchIdPrefix("zzz", ids).status());
        assertEquals(AeroPortalsCommand.IdLookupStatus.INVALID,
                AeroPortalsCommand.matchIdPrefix("", ids).status());
        assertEquals(AeroPortalsCommand.IdLookupStatus.NOT_FOUND,
                AeroPortalsCommand.matchIdPrefix("deadbeef", ids).status());
        assertEquals(AeroPortalsCommand.IdLookupStatus.MATCHED,
                AeroPortalsCommand.matchIdPrefix("1a2b3c4d", ids).status());
    }

    // ---------- 改坐标时只换原点 ----------

    @Test
    void testWithOriginKeepsAxesAndSize() {
        PortalEndpoint current = endpoint(0.5, 64.5, 0.5);
        PortalEndpoint moved = AeroPortalsCommand.withOrigin(current, new Vector3d(10.5, 64.5, 0.5));

        assertEquals(new Vector3d(10.5, 64.5, 0.5), moved.localOrigin());
        // 只挪位置：朝向、尺寸原样保留，否则"改坐标"会顺手把门翻面或改大
        assertEquals(current.axisW(), moved.axisW());
        assertEquals(current.axisH(), moved.axisH());
        assertEquals(current.width(), moved.width());
        assertEquals(current.height(), moved.height());
        assertEquals(FrameSpace.World.INSTANCE, moved.space());
    }

    @Test
    void testWithOriginKeepsSubLevelSpace() {
        UUID subLevelId = UUID.fromString("00000000-0000-0000-0000-0000000000aa");
        PortalEndpoint onSubLevel = PortalEndpoint.onSubLevel(subLevelId,
                new Vector3d(0.5, 64.5, 0.5), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2.0, 3.0);

        PortalEndpoint moved = AeroPortalsCommand.withOrigin(onSubLevel, new Vector3d(4.5, 64.5, 4.5));
        // 飞船上的门如果被 PortalEndpoint.world() 重建，就会被摘出子层级坐标系，位置与渲染都会错
        assertInstanceOf(FrameSpace.SubLevel.class, moved.space());
        assertEquals(subLevelId, ((FrameSpace.SubLevel) moved.space()).id());
    }

    // ---------- list 的跨维度标记 ----------

    @Test
    void testListLineMarksCrossDimensionPortals() {
        PortalLink cross = PortalLink.of(UUID.fromString("1a2b3c4d-0000-0000-0000-000000000001"),
                endpoint(0.5, 64.5, 0.5), endpoint(10.5, 64.5, 0.5), OVERWORLD_KEY, NETHER_KEY);

        assertTrue(AeroPortalsCommand.isCrossDimension(cross));
        assertEquals(AeroPortalsCommand.formatLinkLine(cross) + " *cross*",
                AeroPortalsCommand.formatListLine(cross));
        // 一行一扇门：标记不能把行折断
        assertFalse(AeroPortalsCommand.formatListLine(cross).contains("\n"));
    }

    @Test
    void testListLineDoesNotMarkSameDimensionPortals() {
        // 两个资源键分别现造：比较必须是"值相等"，不能靠对象同一性
        PortalLink sameDim = PortalLink.of(UUID.fromString("1a2b3c4d-0000-0000-0000-000000000002"),
                endpoint(0.5, 64.5, 0.5), endpoint(10.5, 64.5, 0.5),
                dim("minecraft:overworld"), dim("minecraft:overworld"));

        assertFalse(AeroPortalsCommand.isCrossDimension(sameDim));
        assertEquals(AeroPortalsCommand.formatLinkLine(sameDim), AeroPortalsCommand.formatListLine(sameDim));
        assertFalse(AeroPortalsCommand.formatListLine(sameDim).contains("*cross*"));
    }
}
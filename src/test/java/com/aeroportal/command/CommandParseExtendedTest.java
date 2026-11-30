package com.aeroportal.command;

import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalLink;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 覆盖 /aeroportal 命令的纯解析层。
 *
 * <p>全程不碰 {@code Level.OVERWORLD} 之类的静态常量：纯 JUnit 没跑 Bootstrap，加载 {@link Level}
 * 会触发注册表静态初始化并直接崩。维度键一律用 {@link ResourceKey#create} 现造。
 */
class CommandParseExtendedTest {

    private static final ResourceKey<Level> OVERWORLD_KEY = dim("minecraft:overworld");
    private static final ResourceKey<Level> NETHER_KEY = dim("minecraft:the_nether");

    private static ResourceKey<Level> dim(String id) {
        return ResourceKey.create(Registries.DIMENSION, ResourceLocation.parse(id));
    }

    private static String[] coords(String... extra) {
        String[] base = {"0", "64", "0", "0", "64", "10"};
        String[] all = new String[base.length + extra.length];
        System.arraycopy(base, 0, all, 0, base.length);
        System.arraycopy(extra, 0, all, base.length, extra.length);
        return all;
    }

    // ---------- 维度省略 ----------

    @Test
    void testDimensionsOmittedFallsBackToExecutorDimension() {
        Optional<AeroPortalsCommand.CrossDimCreateArgs> parsed =
                AeroPortalsCommand.parseCreateCrossDimension(coords(), NETHER_KEY);
        assertTrue(parsed.isPresent());
        // 省略维度 = 建在执行者当前维度，而不是悄悄回落到主世界
        assertEquals(NETHER_KEY, parsed.get().dimA());
        assertEquals(NETHER_KEY, parsed.get().dimB());
        assertEquals(Direction.NORTH, parsed.get().facing());
    }

    @Test
    void testFacingOnlyKeepsExecutorDimensionOnBothSides() {
        Optional<AeroPortalsCommand.CrossDimCreateArgs> parsed =
                AeroPortalsCommand.parseCreateCrossDimension(coords("east"), OVERWORLD_KEY);
        assertTrue(parsed.isPresent());
        assertEquals(Direction.EAST, parsed.get().facing());
        assertEquals(OVERWORLD_KEY, parsed.get().dimA());
        assertEquals(OVERWORLD_KEY, parsed.get().dimB());
    }

    @Test
    void testBothDimensionsParsed() {
        Optional<AeroPortalsCommand.CrossDimCreateArgs> parsed = AeroPortalsCommand
                .parseCreateCrossDimension(coords("north", "minecraft:overworld", "minecraft:the_nether"), OVERWORLD_KEY);
        assertTrue(parsed.isPresent());
        assertEquals(Direction.NORTH, parsed.get().facing());
        assertEquals(OVERWORLD_KEY, parsed.get().dimA());
        assertEquals(NETHER_KEY, parsed.get().dimB());
    }

    @Test
    void testDimensionsWithoutExplicitFacing() {
        // 第 7 个参数不是朝向名，就当成 dimA——玩家不该被迫写 "north" 才能跨维度
        Optional<AeroPortalsCommand.CrossDimCreateArgs> parsed = AeroPortalsCommand
                .parseCreateCrossDimension(coords("minecraft:overworld", "minecraft:the_nether"), OVERWORLD_KEY);
        assertTrue(parsed.isPresent());
        assertEquals(Direction.NORTH, parsed.get().facing());
        assertEquals(OVERWORLD_KEY, parsed.get().dimA());
        assertEquals(NETHER_KEY, parsed.get().dimB());
    }

    @Test
    void testOnlyDimAGivenKeepsDimBAsExecutorDimension() {
        Optional<AeroPortalsCommand.CrossDimCreateArgs> parsed =
                AeroPortalsCommand.parseCreateCrossDimension(coords("south", "minecraft:the_nether"), OVERWORLD_KEY);
        assertTrue(parsed.isPresent());
        assertEquals(Direction.SOUTH, parsed.get().facing());
        assertEquals(NETHER_KEY, parsed.get().dimA());
        assertEquals(OVERWORLD_KEY, parsed.get().dimB());
    }

    @Test
    void testMissingExecutorDimensionIsRejected() {
        // 拿不到执行者维度就宁可失败，也不要补一个猜出来的默认值
        assertTrue(AeroPortalsCommand.parseCreateCrossDimension(coords(), null).isEmpty());
    }

    // ---------- 维度非法 ----------

    @Test
    void testInvalidDimensionIsRejected() {
        assertTrue(AeroPortalsCommand.parseCreateCrossDimension(
                coords("north", "minecraft:the nether", "minecraft:overworld"), OVERWORLD_KEY).isEmpty());
        // 大写不合法：ResourceLocation 的命名空间/路径只允许小写
        assertTrue(AeroPortalsCommand.parseCreateCrossDimension(
                coords("north", "Minecraft:Overworld"), OVERWORLD_KEY).isEmpty());
        assertTrue(AeroPortalsCommand.parseCreateCrossDimension(
                coords("north", "minecraft:overworld", "not a dim"), OVERWORLD_KEY).isEmpty());
    }

    @Test
    void testInvalidDimensionAfterValidOneIsRejected() {
        // 不能只校验第一个维度就放行
        assertTrue(AeroPortalsCommand.parseCreateCrossDimension(
                coords("north", "minecraft:overworld", "bad dim!"), OVERWORLD_KEY).isEmpty());
    }

    @Test
    void testExtraArgumentsAreRejected() {
        assertTrue(AeroPortalsCommand.parseCreateCrossDimension(
                coords("north", "minecraft:overworld", "minecraft:the_nether", "extra"), OVERWORLD_KEY).isEmpty());
    }

    @Test
    void testParseDimensionAcceptsNamespaceAndPath() {
        Optional<ResourceKey<Level>> key = AeroPortalsCommand.parseDimension("minecraft:the_end");
        assertTrue(key.isPresent());
        assertEquals("minecraft:the_end", key.get().location().toString());
        assertTrue(AeroPortalsCommand.parseDimension("no such dim").isEmpty());
    }

    // ---------- 坐标非法 ----------

    @Test
    void testNonNumericCoordinatesAreRejected() {
        assertTrue(AeroPortalsCommand.parseCreateCrossDimension(
                new String[]{"a", "64", "0", "0", "64", "10"}, OVERWORLD_KEY).isEmpty());
        assertTrue(AeroPortalsCommand.parseCreateCrossDimension(
                new String[]{"0", "64", "0", "0", "64", "ten"}, OVERWORLD_KEY).isEmpty());
        // 小数不是整数坐标
        assertTrue(AeroPortalsCommand.parseCreateCrossDimension(
                new String[]{"0", "64.5", "0", "0", "64", "10"}, OVERWORLD_KEY).isEmpty());
    }

    @Test
    void testTooFewCoordinatesAreRejected() {
        assertTrue(AeroPortalsCommand.parseCreateCrossDimension(
                new String[]{"0", "64", "0", "0", "64"}, OVERWORLD_KEY).isEmpty());
        assertTrue(AeroPortalsCommand.parseCreateCrossDimension(new String[]{}, OVERWORLD_KEY).isEmpty());
    }

    @Test
    void testCoordinatesAreParsedExactly() {
        Optional<AeroPortalsCommand.CrossDimCreateArgs> parsed = AeroPortalsCommand.parseCreateCrossDimension(
                new String[]{"-12", "70", "33", "8", "70", "33", "west"}, OVERWORLD_KEY);
        assertTrue(parsed.isPresent());
        assertEquals(new BlockPos(-12, 70, 33), parsed.get().a());
        assertEquals(new BlockPos(8, 70, 33), parsed.get().b());
        assertEquals(Direction.WEST, parsed.get().facing());
    }

    // ---------- 短码匹配 ----------

    @Test
    void testShortIdIsFirstEightHexChars() {
        UUID id = UUID.fromString("1a2b3c4d-0000-0000-0000-000000000001");
        assertEquals("1a2b3c4d", AeroPortalsCommand.shortId(id));
        assertEquals(AeroPortalsCommand.SHORT_ID_LENGTH, AeroPortalsCommand.shortId(id).length());
    }

    @Test
    void testUniquePrefixMatchesFullUuid() {
        UUID target = UUID.fromString("1a2b3c4d-0000-0000-0000-000000000001");
        UUID other = UUID.fromString("99999999-0000-0000-0000-000000000002");
        List<UUID> ids = List.of(target, other);

        AeroPortalsCommand.IdLookup lookup = AeroPortalsCommand.matchIdPrefix("1a2b3c4d", ids);
        assertEquals(AeroPortalsCommand.IdLookupStatus.MATCHED, lookup.status());
        assertEquals(target, lookup.id());

        // 完整 UUID（带/不带连字符）也要能直接用
        assertEquals(target, AeroPortalsCommand.matchIdPrefix(target.toString(), ids).id());
        assertEquals(target, AeroPortalsCommand.matchIdPrefix(target.toString().replace("-", ""), ids).id());
        // 大小写不敏感
        assertEquals(target, AeroPortalsCommand.matchIdPrefix("1A2B3C4D", ids).id());
    }

    @Test
    void testPrefixConflictIsReportedAsAmbiguous() {
        UUID first = UUID.fromString("1a2b3c4d-0000-0000-0000-000000000001");
        UUID second = UUID.fromString("1a2b3c4d-0000-0000-0000-000000000002");
        List<UUID> ids = List.of(first, second);

        AeroPortalsCommand.IdLookup lookup = AeroPortalsCommand.matchIdPrefix("1a2b3c4d", ids);
        // 冲突必须报错，不能随手挑一扇门删掉
        assertEquals(AeroPortalsCommand.IdLookupStatus.AMBIGUOUS, lookup.status());
        assertNull(lookup.id());
        assertEquals(2, AeroPortalsCommand.matchingIds("1a2b3c4d", ids).size());

        // 前缀够长能唯一定位时就不算冲突
        AeroPortalsCommand.IdLookup narrowed = AeroPortalsCommand.matchIdPrefix("1a2b3c4d-0000-0000-0000-000000000002", ids);
        assertEquals(AeroPortalsCommand.IdLookupStatus.MATCHED, narrowed.status());
        assertEquals(second, narrowed.id());
    }

    @Test
    void testPrefixMissAndInvalidTokenAreDistinguished() {
        List<UUID> ids = List.of(UUID.fromString("1a2b3c4d-0000-0000-0000-000000000001"));
        assertEquals(AeroPortalsCommand.IdLookupStatus.NOT_FOUND,
                AeroPortalsCommand.matchIdPrefix("deadbeef", ids).status());
        // 非十六进制（含 UUID 里不会出现但玩家可能手滑输入的字符）算非法，不是“没找到”
        assertEquals(AeroPortalsCommand.IdLookupStatus.INVALID,
                AeroPortalsCommand.matchIdPrefix("zzz", ids).status());
        assertEquals(AeroPortalsCommand.IdLookupStatus.INVALID,
                AeroPortalsCommand.matchIdPrefix("", ids).status());
        assertEquals(AeroPortalsCommand.IdLookupStatus.INVALID,
                AeroPortalsCommand.matchIdPrefix(null, ids).status());
        assertEquals(AeroPortalsCommand.IdLookupStatus.NOT_FOUND,
                AeroPortalsCommand.matchIdPrefix("deadbeef", List.of()).status());
    }

    // ---------- list 输出 ----------

    @Test
    void testFormatLinkLineShowsShortIdBothDimensionsAndSize() {
        PortalLink link = PortalLink.of(
                UUID.fromString("1a2b3c4d-0000-0000-0000-000000000001"),
                PortalEndpoint.world(new Vector3d(0.5, 64.5, 0.5), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2.0, 3.0),
                PortalEndpoint.world(new Vector3d(10.5, 64.5, 0.5), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2.0, 3.0),
                OVERWORLD_KEY, NETHER_KEY);

        String line = AeroPortalsCommand.formatLinkLine(link);
        assertEquals("1a2b3c4d minecraft:overworld (0.5, 64.5, 0.5) -> "
                + "minecraft:the_nether (10.5, 64.5, 0.5) 2.0x3.0", line);
        assertFalse(line.contains(link.id().toString()), "list 不应打印完整 UUID");
    }

    // ---------- 朝向可用性 ----------

    @Test
    void testVerticalFacingIsNotUsable() {
        // 上下朝向会让 axisW = up x normal 退化成零向量，门几何会出现 NaN
        assertFalse(AeroPortalsCommand.isUsableFacing(Direction.UP));
        assertFalse(AeroPortalsCommand.isUsableFacing(Direction.DOWN));
        assertTrue(AeroPortalsCommand.isUsableFacing(Direction.NORTH));
        assertTrue(AeroPortalsCommand.isUsableFacing(Direction.WEST));
    }
}

package com.aeroportal.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.stream.Stream;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.valueproviders.UniformInt;
import net.minecraft.world.Difficulty;
import net.minecraft.world.DifficultyInstance;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.TickRateManager;
import net.minecraft.world.damagesource.DamageType;
import net.minecraft.world.damagesource.DamageTypes;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.flag.FeatureFlagSet;
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.alchemy.PotionBrewing;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.item.crafting.RecipeManager;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkSource;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.entity.LevelEntityGetter;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.level.saveddata.maps.MapId;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;
import net.minecraft.world.level.storage.WritableLevelData;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.Scoreboard;
import net.minecraft.world.ticks.LevelTickAccess;
import org.joml.Vector3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * {@link CrossPortalUseOnContext} 的纯 JUnit 契约测试（不是 GameTest）。
 *
 * <h2>本类钉死的唯一理由：{@code getClickedPos()} 必须等于命中格本身</h2>
 * <p>原版 {@code ServerPlayerGameMode#useItemOn} 第 4 步把 plain {@link UseOnContext} 交给
 * {@code ItemStack#useOn}，其 {@code getClickedPos()} 就是 {@code hitResult.getBlockPos()}。
 * 打火石、骨粉、斧/锄/锹、刷怪蛋全部依赖这一点：它们先取"被点的那一格"，再自己
 * {@code relative(face)} 一次。若这里混用了 {@link CrossPortalPlaceContext}（继承
 * {@code BlockPlaceContext}），{@code replaceClicked == false}（点击的方块不可替换）时
 * {@code getClickedPos()} 会返回<b>相邻格</b>，物品于是再偏一格——表现为"隔门点不着"，
 * 而且恒失败、与朝向无关。所以第一个用例把"目标格是实心方块"这个最危险的情形直接钉死。
 *
 * <h2>为什么必须有 {@link #placeContextWouldClickTheAdjacentBlockForTheSameHit()}</h2>
 * <p>只断言"UseOnContext 的 pos 是命中格"无法证明"不能用放置上下文"——它可能在两种实现下都绿。
 * 那条用例用<b>同一个</b> hitResult、<b>同一个</b> level 构造放置上下文，断言它的
 * {@code getClickedPos()} 恰好是 {@code pos.relative(face)}，并额外给出"目标格可替换（空气）时
 * 两者又一致"的对照：差异的唯一来源就是"点击的方块实心"，也就是隔门交互最常见的场景。
 *
 * <h2>夹具：为什么要在测试里造一个假 {@link Level}</h2>
 * <p>{@code BlockPlaceContext} 的构造器会调用
 * {@code level.getBlockState(hit.getBlockPos()).canBeReplaced(this)} 来决定 {@code replaceClicked}，
 * 所以对照用例<b>必须</b>有一个 Level。纯 JUnit 里没有真实世界，而 {@code Level} 的构造器会
 * {@code new DamageSources(registryAccess)}——它要求一个装着 damage type 的动态注册表
 * （数据包内容，{@code Bootstrap.bootStrap()} 不提供）。因此这里自带三样最小的假件：
 * <ul>
 *   <li>{@link FixedBlockLevel}：把 {@code getBlockState} 覆写成固定方块状态，其余
 *       Level/LevelAccessor 表面全部返回空值（本测试不会调用它们）；</li>
 *   <li>{@link #fakeRegistryAccess()}：只含 {@code minecraft:damage_type} 的最小 RegistryAccess，
 *       条目用反射从 {@link DamageTypes} 的字段逐个注册，避免手抄清单随版本漂移；</li>
 *   <li>{@link FakeLevelData}：{@link WritableLevelData} 的常量实现。</li>
 * </ul>
 *
 * <h2>没有覆盖到的部分（有意为之）</h2>
 * <p><b>真实 {@link Player} 造不出来</b>：{@code Player} 的构造链会走到
 * {@code Entity#<init>} 里的 {@code FluidType.EMPTY}（NeoForge 的 {@code neoforge:fluid_type}
 * 注册表），那是模组加载期才有的注册表，纯 JUnit 里不存在。于是所有上下文都用
 * {@code player == null} 构造。这不影响 {@code getClickedPos/Face/ClickLocation/isInside/getLevel}
 * （它们根本不读 player），但把"退化输入退回父类"这条断言限制成
 * "等于父类实现返回的值"——父类在 player 为 null 时返回 {@link Direction#NORTH} / {@code 0.0F}，
 * 所以"等于玩家真实朝向"这一半<b>无法</b>在纯 JUnit 里验证（需要真实玩家 yaw）。
 * 反过来说，用 null 玩家构造本身也是一条硬断言：若有人把 {@code getLevel()} 改成读
 * {@code player.level()}，这里会直接 NPE 而不是悄悄通过。
 *
 * <h2>为什么不用 GameTest 那套 {@code check(helper, ...)}</h2>
 * <p>GameTest 里禁止抛 {@code AssertionError}，因为 Error 会逃出 server tick 直接杀掉
 * GameTestServer。本类是纯 JUnit，失败模式就是断言异常，所以直接用 JUnit 的断言。
 */
class CrossPortalUseOnContextTest {

    /** 被点击的格子（隔门场景里它就是远端射线的命中格）。 */
    private static final BlockPos HIT_POS = new BlockPos(3, 64, -7);

    /** 命中面：向上点击，于是 {@code pos.relative(face)} 是它<b>上面</b>那一格。 */
    private static final Direction HIT_FACE = Direction.UP;

    /** 命中点（世界坐标；原样透传即可，不参与任何判定）。 */
    private static final Vec3 HIT_LOCATION = new Vec3(3.5, 65.0, -6.5);

    /** 外部命中：射线从外面打到方块表面。 */
    private static final BlockHitResult HIT =
            new BlockHitResult(HIT_LOCATION, HIT_FACE, HIT_POS, false);

    /** 内部命中：起点在方块内部（{@code isInside == true}），换一个面以免和上面那条混同。 */
    private static final BlockHitResult INSIDE_HIT =
            new BlockHitResult(new Vec3(3.5, 64.5, -7.0), Direction.NORTH, HIT_POS, true);

    private static final InteractionHand HAND = InteractionHand.MAIN_HAND;

    /** 缓存的假注册表 / 维度类型：两者都与世界状态无关，建一次即可。 */
    private static RegistryAccess cachedRegistryAccess;
    private static Holder<DimensionType> cachedDimensionType;

    /**
     * 纯 JUnit 里必须先引导一次注册表：{@code Blocks.STONE} 的静态初始化要求
     * {@code BuiltInRegistries} 已就绪，{@code BlockBehaviour.Properties} 还会读
     * {@code FeatureFlags}。{@code Bootstrap.bootStrap()} 自带幂等守卫，同 JVM 里
     * {@code RemoteBlockTintTest} 等既有测试重复调用是安全的。
     */
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    // ================================================================
    // 1. 核心：getClickedPos() 就是命中格本身
    // ================================================================

    /**
     * 目标格是<b>实心方块</b>（{@code minecraft:stone}）时，{@code getClickedPos()} 仍是命中格本身。
     *
     * <p>这正是 {@link CrossPortalPlaceContext} 会返回相邻格的那种情形（{@code replaceClicked == false}），
     * 也是本类存在的全部理由。断言同时排除"返回了 {@code pos.relative(face)}"这一种具体错法：
     * 只断言"不等于相邻格"不够，因为实现完全可能返回别的格子。
     */
    @Test
    void clickedPosStaysTheHitBlockEvenWhenItIsSolid() {
        Level solid = level(Blocks.STONE.defaultBlockState());
        // 前提自证：夹具里这一格确实是实心的、不可替换的（否则这条用例测的不是危险路径）
        assertTrue(solid.getBlockState(HIT_POS).is(Blocks.STONE),
                "前提：假世界的目标格必须是实心方块，实际 " + solid.getBlockState(HIT_POS));

        CrossPortalUseOnContext context = context(solid, HIT, null);

        assertEquals(HIT_POS, context.getClickedPos(),
                "getClickedPos() 必须返回 hitResult.getBlockPos() 本身（打火石/骨粉/斧锄锹都依赖它）");
        assertNotEquals(HIT_POS.relative(HIT_FACE), context.getClickedPos(),
                "getClickedPos() 绝不能是 pos.relative(face)：那正是 BlockPlaceContext 在实心方块上的行为，"
                        + "物品会因此再偏一格（隔门点不着）");
    }

    // ================================================================
    // 2. 命中结果其余字段原样透传
    // ================================================================

    /**
     * {@code getClickedFace / getClickLocation / isInside} 全部原样来自 hitResult。
     *
     * <p>这三个方法父类就是从 {@code getHitResult()} 派生的，本类不覆写它们；
     * 用例的意义是"将来别为了改朝向顺手把它们也覆写掉"——一旦被改成读玩家或读相邻格，
     * 骨粉（{@code isInside}）、放置朝向（{@code getClickedFace}）会立刻失真。
     */
    @Test
    void faceClickLocationAndInsideArePassedThroughFromTheHitResult() {
        Level solid = level(Blocks.STONE.defaultBlockState());

        for (BlockHitResult hit : List.of(HIT, INSIDE_HIT)) {
            CrossPortalUseOnContext context = context(solid, hit, new Vector3d(0.0, 0.0, 1.0));
            assertEquals(hit.getDirection(), context.getClickedFace(),
                    "getClickedFace() 必须等于 hitResult.getDirection()（hit=" + hit.getDirection() + "）");
            assertEquals(hit.getLocation(), context.getClickLocation(),
                    "getClickLocation() 必须等于 hitResult.getLocation()（hit=" + hit.getLocation() + "）");
            assertEquals(hit.isInside(), context.isInside(),
                    "isInside() 必须等于 hitResult.isInside()（hit=" + hit.isInside() + "）");
            assertEquals(HIT_POS, context.getClickedPos(),
                    "换了命中面/命中点之后 getClickedPos() 仍必须是被点的那一格");
        }
    }

    // ================================================================
    // 3. getLevel() 用的是构造参数，不是 player.level()
    // ================================================================

    /**
     * {@code getLevel()} 返回构造时传入的那个 level。
     *
     * <p>两个<b>不同</b>的 level 实例各造一个上下文，断言各自拿回自己那一个、且互不相同。
     * 这一条对应实现注释里"必须走 5 参构造器"的约定：3 参构造器把 level 写死成
     * {@code player.level()}（源维度），物品逻辑就会去源维度找方块，命中结果对不上。
     *
     * <p>本用例里 player 是 {@code null}：若实现改成读 {@code player.level()}，这里会 NPE 而不是
     * 悄悄返回一个值，所以"返回非空且是传入的那个"已经足以钉住这条契约。
     */
    @Test
    void levelIsTheConstructorArgumentNotThePlayerLevel() {
        Level first = level(Blocks.STONE.defaultBlockState());
        Level second = level(Blocks.AIR.defaultBlockState());

        CrossPortalUseOnContext onFirst = context(first, HIT, null);
        CrossPortalUseOnContext onSecond = context(second, HIT, null);

        assertNotNull(onFirst.getLevel(), "getLevel() 不能为 null：实现不许去读 player.level()（player 为 null 会 NPE）");
        assertSame(first, onFirst.getLevel(), "getLevel() 必须就是构造时传入的 level（第一个）");
        assertSame(second, onSecond.getLevel(), "getLevel() 必须就是构造时传入的 level（第二个）");
        assertNotSame(onFirst.getLevel(), onSecond.getLevel(),
                "两个不同的 level 参数必须得到两个不同的 getLevel()：相同说明它读的不是参数");
    }

    // ================================================================
    // 4. getHorizontalDirection()：正常向量用它，退化输入退回父类
    // ================================================================

    /**
     * 出口视线是正常水平向量时，{@code getHorizontalDirection()} 等于
     * {@code Direction.getNearest(x, 0, z)}。
     *
     * <p>同时断言它与父类（玩家朝向）不同——否则这条用例在"实现根本没覆写"时也会绿。
     *
     * <p>顺带覆盖非单位向量：{@code (-2, 0, 0)} 与 {@code (-1, 0, 0)} 必须同解，即"朝向只取决于方向、
     * 与模长无关"。注意这条<b>抓不到</b>"忘了归一化"：{@code Direction.getNearest} 与
     * {@code atan2} 对正数缩放都是不变的，所以它是一条契约断言，不是变异检出器。
     */
    @Test
    void horizontalDirectionUsesTheRotatedLookWhenItIsHorizontal() {
        Level solid = level(Blocks.STONE.defaultBlockState());
        Direction parentDirection = parent(solid, HIT).getHorizontalDirection();

        assertHorizontal(solid, new Vector3d(-1.0, 0.0, 0.0), Direction.WEST, parentDirection);
        assertHorizontal(solid, new Vector3d(1.0, 0.0, 0.0), Direction.EAST, parentDirection);
        assertHorizontal(solid, new Vector3d(0.0, 0.0, 1.0), Direction.SOUTH, parentDirection);
        // 非单位向量：归一化之后仍然是同一个朝向（这条防止"忘了 normalize 就拿来比"）
        assertHorizontal(solid, new Vector3d(-2.0, 0.0, 0.0), Direction.WEST, parentDirection);
    }

    private static void assertHorizontal(Level level, Vector3d look, Direction expected,
                                         Direction parentDirection) {
        CrossPortalUseOnContext context = context(level, HIT, look);
        Direction actual = context.getHorizontalDirection();
        assertEquals(expected, actual,
                "look=(" + look.x + ", " + look.y + ", " + look.z + ") 时 getHorizontalDirection() 应为 "
                        + expected + "（Direction.getNearest(x, 0, z)），实际 " + actual);
        assertEquals(Direction.getNearest(look.x, 0.0, look.z), actual,
                "getHorizontalDirection() 必须与 Direction.getNearest(x, 0, z) 同解");
        assertNotEquals(parentDirection, actual,
                "look 有水平分量时不能退回父类朝向（父类给的是 " + parentDirection + "）");
    }

    /**
     * {@code rotatedLook} 为 {@code null}、零向量、NaN、正上方时，{@code getHorizontalDirection()}
     * 退回父类实现。
     *
     * <p>"退回父类"的判据是<b>与父类实现逐字相等</b>：这里用同一个 level、同一个 hitResult
     * 造一个 plain {@link UseOnContext}，取它的值当期望。父类在 player 为 null 时返回
     * {@link Direction#NORTH}，所以本用例<b>不</b>把 NORTH 写成硬编码。
     *
     * <p><b>这条在纯 JUnit 里能抓住什么、抓不住什么（已用变异验证）</b>：
     * {@code Direction.getNearest(0, 0, 0)} 的结果恰好也是 NORTH，而带 yaw 的真实玩家造不出来，
     * 所以把退化分支改成"直接扔给 getNearest"<b>不会</b>被这条用例发现——要发现它必须有
     * "玩家朝向 ≠ NORTH"的场景。它抓到的是：退化输入不抛异常、不返回 null、且数值与父类一致
     * （例如把守卫写成 {@code look.length() > 0} 之外的错误判据、或对 null 忘了判空）。
     */
    @Test
    void horizontalDirectionFallsBackToTheParentOnDegenerateLook() {
        Level solid = level(Blocks.STONE.defaultBlockState());
        Direction expected = parent(solid, HIT).getHorizontalDirection();

        for (Vector3d look : List.of(
                new Vector3d(0.0, 0.0, 0.0),                     // 零向量：normalize 交还 null
                new Vector3d(Double.NaN, Double.NaN, Double.NaN),  // 非有限值：normalize 交还 null
                new Vector3d(0.0, 1.0, 0.0),                      // 正上方看：有长度但没有水平分量
                new Vector3d(0.0, -1.0, 0.0))) {                  // 正下方看：同上
            CrossPortalUseOnContext context = context(solid, HIT, look);
            assertEquals(expected, context.getHorizontalDirection(),
                    "look=(" + look.x + ", " + look.y + ", " + look.z
                            + ") 的水平分量为空，getHorizontalDirection() 必须退回父类（期望 " + expected + "）");
        }

        // null 单独一条：它走的是 normalize 的 null 分支，与"有值但退化"是两条不同的入口。
        assertEquals(expected, context(solid, HIT, null).getHorizontalDirection(),
                "rotatedLook 为 null 时 getHorizontalDirection() 必须退回父类");
    }

    // ================================================================
    // 5. getRotation()：同上，正常向量时等于 atan2(-x, z) 转角度
    // ================================================================

    /**
     * 出口视线是正常水平向量时，{@code getRotation()} 等于 {@code Math.toDegrees(atan2(-x, z))}。
     *
     * <p>必须是原版 yaw 的公式：朝 -Z（北）得 ±180°，朝 +Z（南）得 0°，朝 -X（西）得 90°。
     * 换个公式（例如 {@code atan2(z, -x)}）会让告示牌 16 向、盔甲架、床/门朝向整体转 90°。
     *
     * <p>期望值一律<b>从原始向量算出来</b>而不是写死数字，唯一写死的是三个方向上的基准角
     * （90 / -90 / ±180），因为它们正是"公式选对了"的判据。
     */
    @Test
    void rotationUsesTheRotatedLookWhenItIsHorizontal() {
        Level solid = level(Blocks.STONE.defaultBlockState());
        float parentRotation = parent(solid, HIT).getRotation();

        assertRotation(solid, new Vector3d(-1.0, 0.0, 0.0), 90.0, parentRotation);
        assertRotation(solid, new Vector3d(1.0, 0.0, 0.0), -90.0, parentRotation);
        // 朝 -Z（北）时 atan2(-x, z) 里的 x 是 +0.0，取负得 -0.0，而 atan2(-0.0, -1.0) = -π，
        // 于是得到 -180° 而不是 +180°。两者是同一个 yaw（16 向表里都落在 0 号槽），所以这里写 -180°。
        assertRotation(solid, new Vector3d(0.0, 0.0, -1.0), -180.0, parentRotation);
        assertRotation(solid, new Vector3d(0.0, 0.0, 1.0), 0.0, parentRotation);
        // 非单位向量：归一化不改变角度
        assertRotation(solid, new Vector3d(-2.0, 0.0, 0.0), 90.0, parentRotation);
    }

    private static void assertRotation(Level level, Vector3d look, double expectedDegrees,
                                       float parentRotation) {
        CrossPortalUseOnContext context = context(level, HIT, look);
        float actual = context.getRotation();
        double formula = Math.toDegrees(Math.atan2(-look.x, look.z));
        assertEquals(expectedDegrees, actual, 1.0e-4,
                "look=(" + look.x + ", " + look.y + ", " + look.z + ") 时 getRotation() 应为 "
                        + expectedDegrees + "°，实际 " + actual + "°");
        assertEquals(formula, actual, 1.0e-4,
                "getRotation() 必须等于 Math.toDegrees(atan2(-x, z))（原版 yaw 制）");
        if (Math.abs(expectedDegrees - parentRotation) > 1.0e-4) {
            assertNotEquals(parentRotation, actual,
                    "look 有水平分量时不能退回父类朝向（父类给的是 " + parentRotation + "°）");
        }
    }

    /**
     * {@code rotatedLook} 为 {@code null} / 零向量 / NaN 时，{@code getRotation()} 退回父类实现。
     *
     * <p>这里唯一能"抓住实现"的输入是 <b>NaN</b>：不判空直接算
     * {@code atan2(-NaN, NaN)} 会得到 NaN，而父类给的是有限值。零向量则两种实现都是 0
     * （{@code atan2(-0.0, 0.0) == -0.0}），所以那条断言只是"不抛异常、数值仍相等"。
     *
     * <p>正上方（{@code (0, 1, 0)}）<b>不是</b>退化输入：它的模长是 1，{@code normalize} 不会交还 null，
     * 实现走的是"有值"分支，得到 {@code atan2(-0.0, 0.0) = -0.0}。它与父类的 0.0 数值相等但
     * 符号不同，因此下面用带容差的比较（{@code -0.0 == 0.0} 为真），不写死 {@code 0.0F}。
     */
    @Test
    void rotationFallsBackToTheParentOnDegenerateLook() {
        Level solid = level(Blocks.STONE.defaultBlockState());
        float expected = parent(solid, HIT).getRotation();

        for (Vector3d look : List.of(
                new Vector3d(0.0, 0.0, 0.0),
                new Vector3d(Double.NaN, Double.NaN, Double.NaN),
                new Vector3d(0.0, 1.0, 0.0))) {
            CrossPortalUseOnContext context = context(solid, HIT, look);
            float actual = context.getRotation();
            assertFalse(Float.isNaN(actual),
                    "look=(" + look.x + ", " + look.y + ", " + look.z
                            + ") 时 getRotation() 不能是 NaN（NaN 会让告示牌 16 向算出负数索引）");
            assertEquals(expected, actual, 1.0e-4,
                    "look=(" + look.x + ", " + look.y + ", " + look.z + ") 时 getRotation() 应退回父类（"
                            + expected + "°），实际 " + actual + "°");
        }

        assertEquals(expected, context(solid, HIT, null).getRotation(), 1.0e-4,
                "rotatedLook 为 null 时 getRotation() 必须退回父类");
    }

    // ================================================================
    // 6. 对照：同一个 hitResult，放置上下文会点到相邻格
    // ================================================================

    @Test
    void placingOnTheFloorUsesExitLookForContactFacingButKeepsAttachmentOrder() {
        var placement = new CrossPortalPlaceContext(level(Blocks.STONE.defaultBlockState()),
                null, HAND, stack(), HIT, new Vector3d(0, -.2, 1));
        assertEquals(Direction.SOUTH, placement.getNearestLookingDirection());
        assertEquals(Direction.DOWN, placement.getNearestLookingDirections()[0]);
        assertEquals(HIT_POS.above(), placement.getClickedPos());
    }

    /**
     * 同一个 hitResult、同一个 level，{@link CrossPortalPlaceContext} 的 {@code getClickedPos()}
     * 是<b>相邻格</b>——这就是"不能用放置上下文跑 useOn"的可执行证明。
     *
     * <p>断言分三步，缺一条都会退化成空断言：
     * <ol>
     *   <li>放置上下文的 pos <b>不等于</b>命中格（否则整条链路在两种实现下都绿）；</li>
     *   <li>它<b>恰好</b>等于 {@code pos.relative(face)}（证明差的是"一格"，而不是别的格子）；</li>
     *   <li>对照：目标格换成<b>可替换</b>的空气之后，两者又一致——差异的唯一来源就是
     *       "点击的方块实心"，而不是构造参数不同或别的原因。</li>
     * </ol>
     *
     * <p>最后还给出实机后果：打火石会对 {@code getClickedPos().relative(face)} 点火，
     * 于是放置上下文会把火点到命中格<b>上方两格</b>，UseOnContext 才是正确的一格。
     */
    @Test
    void placeContextWouldClickTheAdjacentBlockForTheSameHit() {
        Level solid = level(Blocks.STONE.defaultBlockState());
        Level air = level(Blocks.AIR.defaultBlockState());
        ItemStack stack = stack();

        CrossPortalPlaceContext onSolid =
                new CrossPortalPlaceContext(solid, null, HAND, stack, HIT, null);
        CrossPortalUseOnContext useOn = context(solid, HIT, null);

        assertNotEquals(HIT_POS, onSolid.getClickedPos(),
                "前提：实心方块上 CrossPortalPlaceContext.getClickedPos() 必须<b>不是</b>命中格"
                        + "（否则本用例无法证明两者语义不同）");
        assertEquals(HIT_POS.relative(HIT_FACE), onSolid.getClickedPos(),
                "放置上下文在实心方块上必须恰好点到 pos.relative(face)");
        assertEquals(HIT_POS, useOn.getClickedPos(),
                "对照：同一个 hitResult 下 UseOnContext 点到的是命中格本身");

        // 实机后果：打火石/骨粉都会再 relative(face) 一次。
        BlockPos flintWithUseOn = useOn.getClickedPos().relative(HIT_FACE);
        BlockPos flintWithPlace = onSolid.getClickedPos().relative(HIT_FACE);
        assertEquals(HIT_POS.relative(HIT_FACE), flintWithUseOn,
                "用 UseOnContext 时物品作用在命中格上方一格（正确）");
        assertEquals(HIT_POS.relative(HIT_FACE).relative(HIT_FACE), flintWithPlace,
                "用放置上下文时物品会作用到命中格上方两格——这就是「隔门点不着」的成因");

        // 对照：目标格可替换时，两者的 getClickedPos() 一致，说明差异来自"目标格实心"。
        CrossPortalPlaceContext onAir =
                new CrossPortalPlaceContext(air, null, HAND, stack, HIT, null);
        assertEquals(HIT_POS, onAir.getClickedPos(),
                "对照：目标格可替换（空气）时放置上下文也点到命中格，"
                        + "可见差异的唯一来源是「点击的方块不可替换」");
    }

    // ================================================================
    // 构造辅助
    // ================================================================

    /** 用同一个 hitResult 造一份被测上下文；{@code look} 可为 null（退化输入）。 */
    private static CrossPortalUseOnContext context(Level level, BlockHitResult hit, Vector3d look) {
        return new CrossPortalUseOnContext(level, null, HAND, stack(), hit, look);
    }

    /** 父类实现（plain UseOnContext）的值，作为"退回父类"的期望值来源。 */
    private static UseOnContext parent(Level level, BlockHitResult hit) {
        return new UseOnContext(level, null, HAND, stack(), hit);
    }

    /** 手里随便一格物品：放置上下文的 {@code canBeReplaced} 会读它，但石头/空气都不受影响。 */
    private static ItemStack stack() {
        return new ItemStack(Blocks.STONE.asItem());
    }

    private static Level level(BlockState state) {
        return new FixedBlockLevel(state);
    }

    // ================================================================
    // 夹具：一个"到处都长着同一格方块"的 Level
    // ================================================================

    /**
     * 只实现 {@code getBlockState} 的 Level。
     *
     * <p>{@link net.minecraft.world.item.context.BlockPlaceContext} 的构造器只会问一件事——
     * {@code level.getBlockState(hit.getBlockPos()).canBeReplaced(this)}，所以这里让整片世界都返回
     * 同一个方块状态。其余 Level/LevelAccessor 表面全部返回空值并<b>绝不被调用</b>：
     * 任何一条真被调用都说明用例跑到了不该跑的路径上（会立刻 NPE，而不是给出错误的绿灯）。
     *
     * <p>为什么不用 {@code Unsafe.allocateInstance} 跳过构造器：那会把"Level 的状态是否完整"
     * 变成一个隐式假设。这里走真实构造器，代价只是下面三样最小假件，好处是夹具本身也自证。
     */
    private static final class FixedBlockLevel extends Level {

        private final BlockState state;

        private FixedBlockLevel(BlockState state) {
            super(new FakeLevelData(), Level.OVERWORLD, fakeRegistryAccess(), fakeDimensionType(),
                    () -> null, false, false, 0L, 512);
            this.state = state;
        }

        @Override
        public BlockState getBlockState(BlockPos pos) {
            return this.state;
        }

        // ---- 以下是本测试用不到的 Level / LevelAccessor 表面：一律返回空值 ----

        @Override
        public void sendBlockUpdated(BlockPos pos, BlockState oldState, BlockState newState, int flags) {
        }

        @Override
        public void playSeededSound(Player player, double x, double y, double z,
                                    Holder<SoundEvent> sound, SoundSource source, float volume,
                                    float pitch, long seed) {
        }

        @Override
        public void playSeededSound(Player player, Entity entity, Holder<SoundEvent> sound,
                                    SoundSource source, float volume, float pitch, long seed) {
        }

        @Override
        public void playSound(Player player, BlockPos pos, SoundEvent sound, SoundSource source,
                              float volume, float pitch) {
        }

        @Override
        public void addParticle(ParticleOptions particle, double x, double y, double z,
                                double dx, double dy, double dz) {
        }

        @Override
        public void levelEvent(Player player, int type, BlockPos pos, int data) {
        }

        @Override
        public void gameEvent(Holder<GameEvent> event, Vec3 pos, GameEvent.Context context) {
        }

        @Override
        public void destroyBlockProgress(int breakerId, BlockPos pos, int progress) {
        }

        @Override
        public String gatherChunkSourceStats() {
            return "";
        }

        @Override
        public Entity getEntity(int id) {
            return null;
        }

        @Override
        protected LevelEntityGetter<Entity> getEntities() {
            return null;
        }

        @Override
        public List<? extends Player> players() {
            return List.of();
        }

        @Override
        public TickRateManager tickRateManager() {
            return null;
        }

        @Override
        public MapItemSavedData getMapData(MapId id) {
            return null;
        }

        @Override
        public void setMapData(MapId id, MapItemSavedData data) {
        }

        @Override
        public MapId getFreeMapId() {
            return null;
        }

        @Override
        public Scoreboard getScoreboard() {
            return null;
        }

        @Override
        public RecipeManager getRecipeManager() {
            return null;
        }

        @Override
        public PotionBrewing potionBrewing() {
            return null;
        }

        @Override
        public void setDayTimeFraction(float fraction) {
        }

        @Override
        public float getDayTimeFraction() {
            return 0.0F;
        }

        @Override
        public float getDayTimePerTick() {
            return 0.0F;
        }

        @Override
        public void setDayTimePerTick(float fraction) {
        }

        @Override
        public ChunkSource getChunkSource() {
            return null;
        }

        @Override
        public long nextSubTickCount() {
            return 0L;
        }

        @Override
        public LevelTickAccess<net.minecraft.world.level.block.Block> getBlockTicks() {
            return null;
        }

        @Override
        public LevelTickAccess<net.minecraft.world.level.material.Fluid> getFluidTicks() {
            return null;
        }

        @Override
        public DifficultyInstance getCurrentDifficultyAt(BlockPos pos) {
            return null;
        }

        @Override
        public FeatureFlagSet enabledFeatures() {
            return FeatureFlags.DEFAULT_FLAGS;
        }

        @Override
        public Holder<Biome> getUncachedNoiseBiome(int x, int y, int z) {
            return null;
        }

        @Override
        public float getShade(Direction direction, boolean shaded) {
            return 1.0F;
        }
    }

    /** {@link WritableLevelData} 的常量实现：Level 构造器只把它存下来，不会读它。 */
    private static final class FakeLevelData implements WritableLevelData {

        @Override
        public BlockPos getSpawnPos() {
            return BlockPos.ZERO;
        }

        @Override
        public float getSpawnAngle() {
            return 0.0F;
        }

        @Override
        public long getGameTime() {
            return 0L;
        }

        @Override
        public long getDayTime() {
            return 0L;
        }

        @Override
        public boolean isThundering() {
            return false;
        }

        @Override
        public boolean isRaining() {
            return false;
        }

        @Override
        public void setRaining(boolean raining) {
        }

        @Override
        public boolean isHardcore() {
            return false;
        }

        @Override
        public GameRules getGameRules() {
            return new GameRules();
        }

        @Override
        public Difficulty getDifficulty() {
            return Difficulty.NORMAL;
        }

        @Override
        public boolean isDifficultyLocked() {
            return false;
        }

        @Override
        public void setSpawn(BlockPos pos, float angle) {
        }
    }

    private static RegistryAccess fakeRegistryAccess() {
        if (cachedRegistryAccess == null) {
            cachedRegistryAccess = buildRegistryAccess();
        }
        return cachedRegistryAccess;
    }

    /**
     * 只含 {@code minecraft:damage_type} 的最小 {@link RegistryAccess}。
     *
     * <p>{@code Level} 的构造器会 {@code new DamageSources(registryAccess)}，而 {@code DamageSources}
     * 在构造期就把二十多个 {@link DamageTypes} 条目 {@code getHolderOrThrow} 出来。真实环境里这些
     * 条目来自数据包，纯 JUnit 没有，所以这里自建一张表：<b>反射遍历 {@link DamageTypes} 的
     * ResourceKey 字段</b>逐个注册，而不是手抄一份清单——手抄会随版本增删条目而静默失效。
     *
     * <p>{@code registries()} 返回空流：除 damage type 之外没有任何注册表，谁去要别的注册表
     * 都会拿到 {@code Optional.empty()} 并立刻暴露，而不是拿到一张空表继续跑。
     */
    private static RegistryAccess buildRegistryAccess() {
        MappedRegistry<DamageType> damageTypes =
                new MappedRegistry<>(Registries.DAMAGE_TYPE, com.mojang.serialization.Lifecycle.stable());
        for (Field field : DamageTypes.class.getDeclaredFields()) {
            if (!ResourceKey.class.isAssignableFrom(field.getType())) {
                continue;
            }
            ResourceKey<DamageType> key = damageTypeKey(field);
            damageTypes.register(key, new DamageType(key.location().getPath(), 0.0F),
                    RegistrationInfo.BUILT_IN);
        }
        damageTypes.freeze();

        return new RegistryAccess() {
            @Override
            @SuppressWarnings("unchecked")
            public <E> Optional<Registry<E>> registry(ResourceKey<? extends Registry<? extends E>> key) {
                if (Registries.DAMAGE_TYPE.equals(key)) {
                    return Optional.of((Registry<E>) (Registry<?>) damageTypes);
                }
                return Optional.empty();
            }

            @Override
            public Stream<RegistryEntry<?>> registries() {
                return Stream.empty();
            }
        };
    }

    @SuppressWarnings("unchecked")
    private static ResourceKey<DamageType> damageTypeKey(Field field) {
        try {
            return (ResourceKey<DamageType>) field.get(null);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("无法读取 DamageTypes." + field.getName(), failure);
        }
    }

    private static Holder<DimensionType> fakeDimensionType() {
        if (cachedDimensionType == null) {
            // 只有 coordinateScale == 1.0 和几个布尔量会被 Level 构造器读到；其余是占位值。
            cachedDimensionType = Holder.direct(new DimensionType(
                    OptionalLong.empty(),
                    true,
                    false,
                    false,
                    true,
                    1.0,
                    true,
                    false,
                    0,
                    256,
                    256,
                    BlockTags.INFINIBURN_OVERWORLD,
                    ResourceLocation.withDefaultNamespace("overworld"),
                    0.0F,
                    new DimensionType.MonsterSettings(true, true, UniformInt.of(0, 7), 0)));
        }
        return cachedDimensionType;
    }
}
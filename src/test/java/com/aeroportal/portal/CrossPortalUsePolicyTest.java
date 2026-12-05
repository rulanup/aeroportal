package com.aeroportal.portal;

import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.UseAnim;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 隔门右键三条判据的<b>纯函数单测</b>：{@link CrossPortalUsePolicy#isPlacement}、
 * {@link CrossPortalUsePolicy#startsLocalUse}、{@link CrossPortalUsePolicy#firstHand} /
 * {@link CrossPortalUsePolicy#shouldTryOffHand}。
 *
 * <h2>为什么这些判据值得逐条钉死</h2>
 * <p>三条判据的错法全部是<b>静默</b>的：不抛异常、不打日志，只表现为"隔门右键没反应"或"旁边多一块"。
 * <ul>
 *   <li>{@code isPlacement} 判宽了 → 手拿方块隔门右键拉杆/按钮/漏斗/活板门时，服务端整段跳过
 *       {@code useItemOn}/{@code useWithoutItem} 直接走放置，目标是"完全没反应"，源维度旁边反而多一块；</li>
 *   <li>{@code startsLocalUse} 判宽了 → 水桶被交还原版 {@code gameMode.useItem}，
 *       水倒在<b>玩家脚下</b>而不是门内那一侧；判窄了 → 吃东西/拉弓被发到远端，
 *       目标方块被 {@code useOn} 摸一下，玩家自己的饥饿值/箭却毫无变化；</li>
 *   <li>{@code shouldTryOffHand} 判宽了 → {@code FAIL}（"这只手明确拒绝"）被当成"换副手再来一次"，
 *       副手盾牌会把一次明确的拒绝变成别的结果。</li>
 * </ul>
 *
 * <h2>为什么这里跑得起 Bootstrap</h2>
 * <p>{@code new ItemStack(Items.X)} 与 {@code Blocks.X.defaultBlockState()} 都要已冻结的
 * {@code BuiltInRegistries.ITEM}/{@code BLOCK}，而 {@code Items}/{@code Blocks} 的静态初始化本身
 * 又要求 {@code Bootstrap} 已经开始（{@code checkBootstrapCalled}）。所以照本仓既有测试
 * （{@code RemoteBlockUpdateTest} / {@code CrossPortalSoundForwardTest}）的做法，
 * 在 {@link #bootstrapRegistries()} 里引导一次；{@code Bootstrap.bootStrap()} 自带
 * {@code isBootstrapped} 幂等守卫，同 JVM 内被别的测试重复调用是安全的。
 *
 * <p><b>不要在静态字段里造 {@code ItemStack}/{@code BlockState}</b>：静态初始化发生在
 * {@code @BeforeAll} 之前，那时注册表还是空的，字段初始化会直接炸在类加载阶段。
 * 本类所有样例都在方法体内现造（{@link #stack(Item)} / {@link #state(Block)}）。
 *
 * <p><b>为什么是纯 JUnit 而不是 GameTest：</b>三条判据全是无状态纯函数，不碰世界、不读玩家姿态、
 * 不做射线。GameTest 里跑它们只能顺带验证"服务端 tick 下也返回同一结果"，代价是一整套
 * 模板/批次/时序约束，而收益为零。
 */
class CrossPortalUsePolicyTest {

    @BeforeAll
    static void bootstrapRegistries() {
        // 注册表必须先冻结：Items/Blocks 的静态字段要读 BuiltInRegistries，且要求 Bootstrap 已开始。
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    /** 一只手的物品；一律现造，避免静态初始化早于 Bootstrap。 */
    private static ItemStack stack(Item item) {
        return new ItemStack(item);
    }

    /** 方块默认状态：{@code isPlacement} 只看 air/可替换，不看具体属性。 */
    private static BlockState state(Block block) {
        return block.defaultBlockState();
    }

    // ================================================================
    // 1. isPlacement 正例：空气 + 可替换方块
    // ================================================================

    /**
     * 空气、水、矮草都是合法的放置目标：{@code isAir()} 或 {@code canBeReplaced()} 为 {@code true}。
     *
     * <p>三种目标刻意各取一条不同的实现路径：
     * <ul>
     *   <li>{@code AIR}：{@code isAir()} 分支（{@code canBeReplaced()} 也为真，两条判据都成立）；</li>
     *   <li>{@code WATER}：{@code LiquidBlock} 的 {@code .replaceable()}（{@code isAir()} 为假，
     *       只能靠可替换分支命中——漏掉这条分支，往门内的水里放方块就变成"右键没反应"）；</li>
     *   <li>{@code SHORT_GRASS}：{@code TallGrassBlock} 的 {@code .replaceable()}，且是
     *       {@code noCollission}——它与下面反例里的拉杆同为"不遮挡"，却必须判成可放置。</li>
     * </ul>
     */
    @Test
    void airAndReplaceableStatesArePlacementTargets() {
        // 前置：手里的火把必须是方块物品，否则后面的 true 只能证明 BlockItem 判据没生效
        assertTrue(Items.TORCH instanceof BlockItem, "前置：Items.TORCH 必须是 BlockItem");

        assertTrue(state(Blocks.AIR).isAir(), "前置：AIR 必须 isAir()（判据的第一条分支）");
        assertTrue(state(Blocks.WATER).canBeReplaced(),
                "前置：WATER 必须 canBeReplaced()（LiquidBlock 的 .replaceable()），否则往门内的水里放方块会没反应");
        assertTrue(state(Blocks.SHORT_GRASS).canBeReplaced(),
                "前置：SHORT_GRASS 必须 canBeReplaced()（TallGrassBlock 的 .replaceable()）");

        assertTrue(CrossPortalUsePolicy.isPlacement(stack(Items.TORCH), state(Blocks.AIR)),
                "手里是方块物品、对侧是空气：必须走放置分支（否则门内的空位永远放不上东西）");
        assertTrue(CrossPortalUsePolicy.isPlacement(stack(Items.TORCH), state(Blocks.WATER)),
                "对侧是水：水是可替换方块，必须走放置分支（漏掉 canBeReplaced 会让「往水里放方块」变成右键没反应）");
        assertTrue(CrossPortalUsePolicy.isPlacement(stack(Items.TORCH), state(Blocks.SHORT_GRASS)),
                "对侧是矮草：可替换，必须走放置分支（原版右键矮草就是替换掉它）");
    }

    // ================================================================
    // 2. isPlacement 反例
    // ================================================================

    /** 实心方块不是放置目标：{@code STONE} 既不是空气也不可替换。 */
    @Test
    void solidBlockIsNotAPlacementTarget() {
        BlockState stone = state(Blocks.STONE);
        assertFalse(stone.isAir(), "前置：STONE 不是空气");
        assertFalse(stone.canBeReplaced(), "前置：STONE 不可替换");

        assertFalse(CrossPortalUsePolicy.isPlacement(stack(Items.TORCH), stone),
                "对侧是石头：必须判成交互（否则手拿方块点石头会变成「往石头里放」，原版是走 useItemOn）");
    }

    /**
     * 非 {@link BlockItem} 永远不是放置目标，哪怕对侧是空气。
     *
     * <p>钉的是"手里是不是方块物品"这一条：木棍配空气若被判成放置，服务端会拿木棍去跑放置分支，
     * 结果是"右键空气没有任何反应"，而玩家其实只是想用木棍（或什么也没发生）。
     * 同时测一次"可替换目标"（水），证明拒绝来自物品侧、不是目标侧。
     */
    @Test
    void nonBlockItemIsNeverAPlacementTarget() {
        assertFalse(Items.STICK instanceof BlockItem, "前置：Items.STICK 不是 BlockItem");

        assertFalse(CrossPortalUsePolicy.isPlacement(stack(Items.STICK), state(Blocks.AIR)),
                "木棍不是方块物品：配空气也必须判成交互（判成放置会让服务端拿木棍跑放置分支，右键毫无反应）");
        assertFalse(CrossPortalUsePolicy.isPlacement(stack(Items.STICK), state(Blocks.WATER)),
                "木棍配可替换的水同样必须判成交互：拒绝应来自「不是方块物品」，不是碰巧目标不可替换");
    }

    /**
     * <b>关键回归钉子</b>：拉杆 {@code noCollission} 但 {@code canOcclude() == false}，
     * 判据若写成 {@code !remoteState.canOcclude()} 就会把它判成"可放置"。
     *
     * <p>实机症状：手拿方块隔门右键拉杆/按钮/告示牌 → 服务端整段跳过 {@code useItemOn}/
     * {@code useWithoutItem} 直接走放置 → 拉杆不动、旁边多一块。
     * 前置断言把 {@code canOcclude()==false && canBeReplaced()==false} 一起钉住：
     * 万一原版改了拉杆属性，失败信息会直接指向"这条钉子的前提变了"，而不是含糊的 false != true。
     */
    @Test
    void noCollissionLeverIsNotAPlacementTarget() {
        BlockState lever = state(Blocks.LEVER);
        assertFalse(lever.canOcclude(),
                "前置：LEVER 的 canOcclude() 必须是 false（noCollission 同时置 canOcclude=false）——"
                        + "这正是「不能用 !canOcclude()」的现场");
        assertFalse(lever.canBeReplaced(), "前置：LEVER 不可替换（没有 .replaceable()）");
        assertFalse(lever.isAir(), "前置：LEVER 不是空气");

        assertFalse(CrossPortalUsePolicy.isPlacement(stack(Items.TORCH), lever),
                "拉杆不是放置目标：判成放置会让「手拿方块隔门右键拉杆」完全没反应、源维度旁边反而多一块。"
                        + "判据若写成 !canOcclude() 这里会变成 true");
    }

    /**
     * 活板门 {@code noOcclusion}（{@code canOcclude() == false}）但不可替换：同样必须判成交互。
     *
     * <p>与拉杆一起覆盖"不遮挡"的两种来源：{@code noCollission()} 与 {@code noOcclusion()}
     * 在 {@code BlockBehaviour.Properties} 里都会把 {@code canOcclude} 置 {@code false}，
     * 所以 {@code !canOcclude()} 这条错误判据会被门/活板门/漏斗/酿造台/炼药锅成片命中。
     */
    @Test
    void noOcclusionTrapdoorIsNotAPlacementTarget() {
        BlockState trapdoor = state(Blocks.OAK_TRAPDOOR);
        assertFalse(trapdoor.canOcclude(),
                "前置：OAK_TRAPDOOR 的 canOcclude() 必须是 false（noOcclusion 置 canOcclude=false）");
        assertFalse(trapdoor.canBeReplaced(), "前置：OAK_TRAPDOOR 不可替换");
        assertFalse(trapdoor.isAir(), "前置：OAK_TRAPDOOR 不是空气");

        assertFalse(CrossPortalUsePolicy.isPlacement(stack(Items.TORCH), trapdoor),
                "活板门不是放置目标：判成放置会让「隔门右键活板门」没反应（原版是开关门），且旁边多一块");
    }

    // ================================================================
    // 3. null 输入：一律 false，不抛异常
    // ================================================================

    /**
     * {@code null} 入参一律返回 {@code false}，且绝不抛异常。
     *
     * <p>服务端复核的是客户端报上来的数据：{@code null} 只该让这次交互退回"交互"分支
     * （服务端随后还会自己再判一次），绝不该被当成"可以放"——那会在目标维度凭空放一块。
     * 更不能抛：一次右键异常在服务端等于玩家被踢下线，而客户端每次右键都会跑这条判据。
     *
     * <p>两种 {@code null} 分开测：{@code stack == null}（物品缺失）与
     * {@code remoteState == null}（目标格未知，例如远端区块还没同步到）。
     */
    @Test
    void nullInputsAreNotPlacementsAndDoNotThrow() {
        BlockState air = state(Blocks.AIR);

        assertFalse(assertDoesNotThrow(() -> CrossPortalUsePolicy.isPlacement(null, air),
                        "stack == null 只该返回 false，不该抛异常"),
                "stack == null：必须判成非放置（当成「可以放」会往目标维度凭空放一块）");
        assertFalse(assertDoesNotThrow(() -> CrossPortalUsePolicy.isPlacement(null, null),
                        "两个参数都为 null 只该返回 false，不该抛异常"),
                "stack 与 state 都为 null：必须判成非放置");
        assertFalse(assertDoesNotThrow(() -> CrossPortalUsePolicy.isPlacement(stack(Items.TORCH), null),
                        "remoteState == null 只该返回 false，不该抛异常"),
                "remoteState == null：目标格未知时必须判成非放置（远端区块未同步时不能当成空位）");
    }

    // ================================================================
    // 4. startsLocalUse 正例：对自己用，交还原版
    // ================================================================

    /**
     * 带使用动画的物品 = "右键只对自己用"，必须交还原版 {@code gameMode.useItem}，不发远端。
     *
     * <p>这一类的共同点是 {@code Item#use} 只调 {@code player.startUsingItem(hand)}，
     * 真正的效果（吃、喝、拉弓、举盾、装填弩、掷矛、看望远镜、吹号角、刷洗）在后续 tick 由
     * {@code updateUsingItem}/{@code releaseUsing} 结算，<b>不读世界也不写世界</b>。
     * 判成"发远端"的实机症状是：门内那块方块被 {@code useOn} 摸一下，玩家自己的饥饿/箭/耐久却毫无变化。
     *
     * <p>前置断言顺带钉住判据所依赖的机制本身（{@code getUseAnimation() != NONE}）：
     * 1.21.1 里食物没有 {@code FoodItem} 类，靠 {@code DataComponents.FOOD} 让缺省实现返回
     * {@code EAT}；一旦原版改了这条缺省，失败信息会指向"机制变了"，而不是九条 true != false。
     */
    @Test
    void itemsWithUseAnimationAreHandedBackToVanilla() {
        Item[] localUse = {
                Items.APPLE,      // 食物：靠 DataComponents.FOOD 让缺省 getUseAnimation 返回 EAT
                Items.POTION,     // DRINK
                Items.BOW,        // BOW
                Items.SHIELD,     // BLOCK
                Items.CROSSBOW,   // CROSSBOW
                Items.TRIDENT,    // SPEAR
                Items.SPYGLASS,   // SPYGLASS
                Items.GOAT_HORN,  // TOOT
                Items.BRUSH,      // BRUSH
        };
        String[] names = {
                "APPLE（食物）", "POTION（饮用）", "BOW（拉弓）", "SHIELD（举盾）", "CROSSBOW（装填）",
                "TRIDENT（掷矛）", "SPYGLASS（望远镜）", "GOAT_HORN（号角）", "BRUSH（刷洗）",
        };

        for (int i = 0; i < localUse.length; i++) {
            ItemStack stack = stack(localUse[i]);
            assertFalse(stack.isEmpty(), "前置：" + names[i] + " 的 ItemStack 不该是空的");
            assertFalse(stack.getUseAnimation() == UseAnim.NONE,
                    "前置：" + names[i] + " 必须带使用动画（判据就是看这个）；没有动画说明原版行为变了，"
                            + "这条判据要重新设计，而不是把测试改绿");
            assertTrue(CrossPortalUsePolicy.startsLocalUse(stack),
                    names[i] + " 必须交还原版（判成发远端会让门内方块被摸一下，而玩家自己没有吃东西/拉弓）");
        }
    }

    // ================================================================
    // 5. startsLocalUse 反例：会碰世界，必须发远端
    // ================================================================

    /**
     * 没有使用动画的物品必须留在穿门链路上（发给远端、由服务端在目标维度执行）。
     *
     * <p><b>水桶是这一组里最关键的一条</b>：1.21.1 的 {@code BucketItem} 没有 {@code useOn}，
     * 全部逻辑在 {@code use(Level, Player, InteractionHand)} 里，内部用 {@code Item#getPlayerPOVHitResult}
     * 按玩家真实眼位在<b>传入的那个 level</b> 里 clip 后 {@code setBlock}。判成"对自己用"的实机症状是
     * <b>水倒在玩家脚下</b>（源维度），而不是门内那一侧——而玩家看到的水面在门里，两边对不上。
     *
     * <p>其余各条分别覆盖：点火（{@code useOn}）、骨粉（{@code useOn}）、斧头（剥皮 {@code useOn}）、
     * 刷怪蛋（{@code useOn}）、空桶（{@code use} 但只吸液）、木棍（纯无行为），
     * 以及空手（{@code ItemStack.EMPTY} = 使用方块 {@code useWithoutItem}，必须发远端）。
     */
    @Test
    void worldTouchingItemsStayOnThePortalPath() {
        Item[] remote = {
                Items.FLINT_AND_STEEL, // useOn：点火
                Items.BONE_MEAL,       // useOn：催熟
                Items.IRON_AXE,        // useOn：剥皮
                Items.PIG_SPAWN_EGG,   // useOn：生成生物
                Items.WATER_BUCKET,    // use：往 level 里 setBlock 倒水（最关键）
                Items.BUCKET,          // use：吸取液体
                Items.STICK,           // 无任何行为
        };
        String[] names = {
                "FLINT_AND_STEEL（点火）", "BONE_MEAL（催熟）", "IRON_AXE（剥皮）", "PIG_SPAWN_EGG（生成生物）",
                "WATER_BUCKET（倒水）", "BUCKET（吸水）", "STICK（无行为）",
        };

        for (int i = 0; i < remote.length; i++) {
            ItemStack stack = stack(remote[i]);
            assertEquals(UseAnim.NONE, stack.getUseAnimation(),
                    "前置：" + names[i] + " 不该有使用动画（有动画说明原版行为变了，判据要重新设计）");
            assertFalse(CrossPortalUsePolicy.startsLocalUse(stack),
                    names[i] + " 必须发给远端（被本地 use 吞掉的后果：" + describeLocalDamage(names[i]) + "）");
        }

        // 空手右键 = 使用方块（useWithoutItem），必须发远端
        assertFalse(CrossPortalUsePolicy.startsLocalUse(ItemStack.EMPTY),
                "空手（ItemStack.EMPTY）必须发给远端：空手右键是方块交互，判成本地会变成「门内方块点了没反应」");
        assertFalse(CrossPortalUsePolicy.startsLocalUse(null),
                "stack == null 同样必须返回 false：服务端复核客户端数据时缺字段只该退回交互分支");
    }

    /** 失败信息里点名"判错的后果"，让红灯直接指向实机症状。 */
    private static String describeLocalDamage(String name) {
        if (name.startsWith("WATER_BUCKET")) {
            return "水会倒在玩家脚下（源维度），而玩家看到的水面在门内那一侧";
        }
        if (name.startsWith("BUCKET")) {
            return "会去吸玩家脚下（源维度）的水，门内的水源一动不动";
        }
        return "门内那块方块完全没反应（原版行为落在源维度，两边对不上）";
    }

    // ================================================================
    // 6. startsLocalUse 的带持有者重载：user == null 时退化，不抛异常
    // ================================================================

    /**
     * {@code startsLocalUse(stack, null)} 必须不抛异常，并退化成只判动画。
     *
     * <p>这个重载多判一条"有使用时长"，但 1.21.1 的 {@code ItemStack#getUseDuration} 只有
     * 带持有者的签名，所以拿不到玩家时只能退化。退化点必须明确：本方法在客户端每次右键都会跑，
     * "拿不到玩家"（加载期、断线余帧）不该让一次右键炸掉，也不该反过来把水桶判成"对自己用"。
     */
    @Test
    void startsLocalUseOverloadDegradesWithoutAUser() {
        // 有动画的一侧：退化后仍为 true
        assertTrue(assertDoesNotThrow(() -> CrossPortalUsePolicy.startsLocalUse(stack(Items.BOW), null),
                        "user == null 只该退化成只判动画，不该抛异常"),
                "拉弓的 user == null 必须仍判为本地使用（退化不该把有动画的物品判成发远端）");

        // 无动画的一侧：退化后仍为 false——这是水桶那条红线
        assertFalse(assertDoesNotThrow(() -> CrossPortalUsePolicy.startsLocalUse(stack(Items.WATER_BUCKET), null),
                        "user == null 只该退化成只判动画，不该抛异常"),
                "水桶的 user == null 必须仍判为发远端：退化若把它翻成 true，水就倒在玩家脚下");
        assertFalse(assertDoesNotThrow(() -> CrossPortalUsePolicy.startsLocalUse(ItemStack.EMPTY, null),
                        "空手 + user == null 不该抛异常"),
                "空手 + user == null 仍必须发远端");
    }

    // ================================================================
    // 7. firstHand：主手/副手顺序
    // ================================================================

    /**
     * 手序矩阵：主手非空就主手；主手空 + 副手空仍报主手；只有"主手空 + 副手非空"才落到副手。
     *
     * <p>四种组合必须逐一点名断言。写成 {@code mainHasItem ? MAIN : OFF} 这种简化实现会让
     * "两手都空"落到副手——空手右键原版是先 {@code useItemOn}，报错的手等于隔门点方块永远点不动。
     * 反过来写成恒 {@code MAIN_HAND} 会让副手盾牌/副手食物在隔门时永远用不上。
     */
    @Test
    void firstHandPrefersMainHandUnlessItIsEmpty() {
        assertEquals(InteractionHand.MAIN_HAND, CrossPortalUsePolicy.firstHand(true, true),
                "主手非空 + 副手非空：必须先试主手");
        assertEquals(InteractionHand.MAIN_HAND, CrossPortalUsePolicy.firstHand(true, false),
                "主手非空 + 副手空：主手");
        assertEquals(InteractionHand.OFF_HAND, CrossPortalUsePolicy.firstHand(false, true),
                "主手空 + 副手非空：落到副手（盾牌/副手食物正是靠这条生效）");
        assertEquals(InteractionHand.MAIN_HAND, CrossPortalUsePolicy.firstHand(false, false),
                "两手都空仍报主手：空手右键 = 使用方块，报成副手会让隔门点方块永远点不动");
    }

    // ================================================================
    // 8. shouldTryOffHand：只有 PASS 换手
    // ================================================================

    /**
     * 只有 {@code PASS}（"我没意见"）才换副手；{@code SUCCESS}/{@code CONSUME}（已消费动作）
     * 与 {@code FAIL}（"这只手明确拒绝"）都不换；{@code null} 视为不换。
     *
     * <p>换手条件写宽（例如 {@code mainResult != FAIL}）的实机症状：主手方块物品对目标
     * {@code PASS} 之后副手盾牌再跑一次，一次右键触发两次 {@code useOn}，方块被放两次或
     * 音效/粒子重复；写成"只有 SUCCESS 才不换"则 PASS 的反例（盾牌该接手时反而不接手）。
     */
    @Test
    void shouldTryOffHandOnlyOnPass() {
        assertTrue(CrossPortalUsePolicy.shouldTryOffHand(InteractionResult.PASS, true),
                "PASS + 副手非空：必须换副手（PASS 是「我没意见」，不是「我做完了」）");
        assertFalse(CrossPortalUsePolicy.shouldTryOffHand(InteractionResult.PASS, false),
                "PASS 但副手为空：没有可换的手");

        assertFalse(CrossPortalUsePolicy.shouldTryOffHand(InteractionResult.SUCCESS, true),
                "SUCCESS 已经消费了动作，换副手会让一次右键触发两次 useOn");
        assertFalse(CrossPortalUsePolicy.shouldTryOffHand(InteractionResult.FAIL, true),
                "FAIL 是「这只手明确拒绝这次交互」，副手再来一次只会把拒绝变成别的结果");
        assertFalse(CrossPortalUsePolicy.shouldTryOffHand(InteractionResult.CONSUME, true),
                "CONSUME 同样已消费动作（consumesAction() 为 true），不该换手");

        assertFalse(CrossPortalUsePolicy.shouldTryOffHand(null, true),
                "mainResult == null 视为不换手：用 == 比较既与原版一致，也不会 NPE");
    }
}

package com.aeroportal.portal;

import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.UseAnim;
import net.minecraft.world.level.block.state.BlockState;

/**
 * 隔门右键的三条判据：这一下是"放置"还是"交互"、这只手该不该交还原版、主手之后要不要换副手。
 *
 * <h2>为什么判据要单独抽成一个纯函数类</h2>
 * <p>同一套判据有三个消费者：客户端 {@code client.CrossPortalInteraction}（决定发不发包、发包时带什么语义）、
 * 服务端 {@code server.CrossPortalInteractionService}（复核后决定跑哪条分支）、以及单测。
 * 判据原先长在客户端类里，而那个类 import 了 {@code net.minecraft.client.*}——服务端加载不了，
 * 单测也起不来，于是两侧只能各写一份。两份判据一旦漂移，症状是"客户端说这是放置、服务端当成交互"
 * 这类没有任何异常、只在实机上表现为"右键没反应/旁边多一块"的静默分歧。
 *
 * <h2>为什么本类不许 import 任何客户端类</h2>
 * <p>它会被服务端（{@code CrossPortalInteractionService}）和 {@code src/test} 直接调用：
 * 前者在专用服务端里根本不存在 {@code net.minecraft.client} 包，后者跑的是纯 JUnit。
 * 只要这里出现一个客户端类型，两边就都编译不过——这是编译期就能守住的红线，比注释可靠。
 *
 * <h2>本类不回答的问题</h2>
 * <p>它只回答"先试哪只手、主手之后要不要换手"，不碰世界、不读玩家姿态、不做射线：
 * 命中点与可达性归 {@code CrossPortalRay} / {@code CrossPortalReach}，
 * 真正的双手段循环仍留在调用方（原版 {@code Minecraft#startUseItem} 的那个 {@code for}）。
 * 全部方法纯函数、无状态、无 IO，同一组入参永远得到同一结果。
 */
public final class CrossPortalUsePolicy {

    private CrossPortalUsePolicy() {
    }

    /**
     * 这一格能不能被我手里的方块替换掉（= 走放置分支）。
     *
     * <p>判据只看两件事：手里是不是方块物品、对侧那一格能不能被替换。
     * 刻意<b>不</b>构造 {@code BlockPlaceContext} 来问"能不能放在这"：
     * 那个构造器会顺着视线枚举相邻位置并可能触碰世界状态，在一帧里被调用几十次
     * （按住右键）纯属浪费；而"空位 / 不可替换"这两个条件已经覆盖了
     * 放置的全部合法入口——真正能不能放，服务端还会自己再判一次。
     *
     * <p><b>不能用 {@code !canOcclude()}。</b>那会把一大批"不遮挡但可交互"的方块判成放置目标：
     * 拉杆/按钮/告示牌（{@code noCollission}）、门/活板门/漏斗/酿造台/炼药锅（{@code noOcclusion}）——
     * 它们 {@code canOcclude()} 都是 {@code false}。判成放置后服务端整段跳过 useItemOn/useWithoutItem
     * 直接走放置，于是"手拿方块隔门右键拉杆/按钮/漏斗"表现为目标完全没反应、旁边反而多一块。
     *
     * <p>"贴着玻璃板/铁栏杆的面放一块"不靠这条：那时 {@code place=false} 走交互，
     * useItemOn 与 useWithoutItem 都返回 {@code PASS}，{@code ItemStack#useOn} 会把它放到相邻格，与原版一致。
     *
     * <p>{@code null} 一律返回 {@code false}：服务端复核的是客户端报上来的数据，
     * 缺字段只该让这次交互退回"交互"分支（服务端还会再判一次），绝不该被当成"可以放"。
     *
     * @param stack       手里那只手的物品（可为 {@code null}）
     * @param remoteState 对侧那一格的方块状态（可为 {@code null}）
     */
    /**
     * 远端这一格是否**允许**把右键回退成本地 {@code Item#use}（吃/喝/拉弓/举盾）。
     *
     * <p>唯一被排除的是**方块实体**：箱子、熔炉、漏斗、告示牌、唱片机、信标、酿造台……
     * 它们的右键必然触发方块交互（{@code useItemOn}/{@code useWithoutItem}）。
     * 此时若在客户端提前分流成本地使用，实机表现就是「瞄着门内的箱子拿食物右键 →
     * 把食物吃了、箱子永远打不开」——正好把上一轮修好的隔门开箱又弄坏。
     *
     * <p>其余方块（石头、泥土、草方块……）右键本来就不产生方块交互，回退是安全的。
     * 无方块实体但可交互的少数方块（合成台、音符盒、红石矿）仍会被回退吃掉——
     * 这是「客户端无法预知服务端会不会消费」这一结构限制下的已知取舍；
     * 彻底修法是服务端在四步全 PASS 后回一条 ack、客户端再补本地 use。
     */
    public static boolean allowsLocalUseFallback(BlockState remoteState) {
        return remoteState == null || !remoteState.hasBlockEntity();
    }

    public static boolean isPlacement(ItemStack stack, BlockState remoteState) {
        if (stack == null || remoteState == null || !(stack.getItem() instanceof BlockItem)) {
            return false;
        }
        return remoteState.isAir() || remoteState.canBeReplaced();
    }

    /**
     * 这只手是否"右键 = 对自己用"，应当交还原版 {@code gameMode.useItem}，而不是发给远端。
     *
     * <h2>为什么"有使用动画"等价于"不碰世界"</h2>
     * <p>这一类物品的 {@code Item#use} 只做一件事：{@code player.startUsingItem(hand)} 把物品挂进
     * "正在使用"状态，真正的效果（吃、喝、拉弓、举盾、装填弩、掷矛、看望远镜、吹号角、刷洗）
     * 由后续 tick 的 {@code LivingEntity#updateUsingItem} / {@code releaseUsing} 结算，
     * 全都作用在玩家自己身上，<b>不读世界也不写世界</b>。因此把它们交还原版是安全的：
     * 不会像放置那样往源维度误放方块，也不会像桶那样往源维度倒水。
     *
     * <p>反过来，{@code BucketItem} 是<b>反例</b>，必须留在穿门链路上：1.21.1 它<b>没有</b>
     * {@code useOn}（javap 证实只有 {@code use}/{@code getEmptySuccessItem}/{@code checkExtraContent}/
     * {@code emptyContents}/{@code playEmptySound}/{@code canBlockContainFluid}），全部逻辑在
     * {@code use(Level, Player, InteractionHand)} 里，内部用 static {@code Item#getPlayerPOVHitResult}
     * 按玩家真实眼位在<b>传入的那个 level</b> 里 clip，再 {@code setBlock} 倒出来。
     * 它没有使用动画、{@code getUseDuration} 也是 0，所以天然落在本判据的 {@code false} 一侧——
     * 发给远端、由服务端在目标维度执行，水才会倒进玩家看到的那一侧。
     *
     * <p>判据刻意落在"行为属性"（有没有使用动画）而不是"是不是某个类"：模组水桶、自定义容器、
     * 任何"use-only 且会写世界"的物品都该走同一条远端路径，按类名枚举永远漏。
     *
     * <p>1.21.1 的默认值帮了忙：{@code Item#getUseAnimation} 的缺省实现是
     * {@code has(DataComponents.FOOD) ? EAT : NONE}（{@code FoodItem} 类已不存在，食物靠数据组件表达），
     * 所以吃/喝自动被这条覆盖，不需要为食物单开分支。
     *
     * <p>空手返回 {@code false}：空手右键是方块交互（{@code useWithoutItem}），必须发远端。
     *
     * @param stack 手里那只手的物品（可为 {@code null}）
     */
    public static boolean startsLocalUse(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return false;
        }
        return stack.getUseAnimation() != UseAnim.NONE;
    }

    /**
     * 同上，但额外把"有使用时长"也算进"对自己用"。
     *
     * <h2>为什么需要这个重载</h2>
     * <p>1.21.1 的 {@code ItemStack#getUseDuration} 只有<b>带持有者</b>的那一个签名
     * （{@code getUseDuration(LivingEntity)}，内部转调 {@code Item#getUseDuration(ItemStack, LivingEntity)}），
     * javap 对 {@code neoforge-21.1.249-merged.jar} 证实没有零参重载。所以"有没有时长"这件事
     * 离开玩家就问不出来——{@link #startsLocalUse(ItemStack)} 只能看动画，有玩家时请用本重载。
     *
     * <p>时长这条对原版是冗余的：所有"对自己用"的原版物品都带动画（见 {@link #startsLocalUse(ItemStack)}）。
     * 留着它是为了模组：只覆写 {@code getUseDuration} 却忘了 {@code getUseAnimation} 的物品
     * 在原版里表现为"进了使用状态但没有任何动画"，单看动画会漏判成"该发远端"，
     * 而它其实一件世界都不碰。
     *
     * <p>{@code user} 为 {@code null} 时退化成只判动画，不抛异常：本方法在客户端每次右键都会跑，
     * 而"拿不到玩家"（加载期、断线余帧）不该让一次右键炸掉。原版缺省实现
     * {@code Item#getUseDuration} 只读 FOOD 数据组件、不解引用 {@code LivingEntity}，
     * 但模组的覆写可能会，所以这里不做"传 null 硬问"。
     *
     * @param stack 手里那只手的物品（可为 {@code null}）
     * @param user  持有者，可 {@code null}
     */
    public static boolean startsLocalUse(ItemStack stack, LivingEntity user) {
        if (startsLocalUse(stack)) {
            return true;
        }
        return user != null && stack.getUseDuration(user) > 0;
    }

    /**
     * 主手/副手的尝试顺序（原版是双手段循环，这里只表达"先试哪只"）。
     *
     * <p>与 {@code client.CrossPortalInteraction#chooseHand} 同义，只是参数换成布尔以便单测：
     * 主手非空就先用主手；主手空、副手也空时仍报主手（空手右键 = 使用方块，原版同样先试主手）；
     * 只有"主手空 + 副手非空"才落到副手（盾牌、副手食物这类玩法）。
     *
     * <p><b>已知与原版的差异，别当成 bug：</b>原版 {@code Minecraft#startUseItem} 的顺序恒为
     * {@code InteractionHand.values()}（MAIN_HAND → OFF_HAND），主手为空时也照样先跑一次
     * {@code useItemOn}——空手能按拉杆、开门、点按钮。本方法把"主手空 + 副手非空"直接判给副手，
     * 是仓库既有的简化取舍：隔门时玩家真正想用的是副手那件物品，而不是让空主手先去点方块。
     *
     * @param mainHasItem 主手是否非空
     * @param offHasItem  副手是否非空
     */
    public static InteractionHand firstHand(boolean mainHasItem, boolean offHasItem) {
        return mainHasItem || !offHasItem ? InteractionHand.MAIN_HAND : InteractionHand.OFF_HAND;
    }

    /**
     * 主手失败后是否应该继续试副手（原版：仅 {@code PASS} 继续，{@code FAIL} 终止）。
     *
     * <h2>为什么只有 PASS 换手</h2>
     * <p>{@code Minecraft#startUseItem} 对一次 {@code useItemOn} 的三种结局处理完全不同：
     * <ul>
     *   <li>{@code consumesAction()}（SUCCESS/CONSUME/…）——已经成功，直接 {@code return}；</li>
     *   <li>{@code FAIL}——{@code return}，<b>不</b>换手也不走 {@code useItem} 兜底。
     *       语义是"这只手明确拒绝了这次交互"，副手再来一次只会把拒绝变成别的结果；</li>
     *   <li>{@code PASS}——不 return，继续往下走到 {@code gameMode.useItem} 兜底，然后进下一只手的循环。</li>
     * </ul>
     * <p>{@code PASS} 是"我没意见"而非"我做完了"，所以副手仍有资格接手——盾牌挡在副手、主手拿着
     * 一件对当前方块无话可说的物品时，正是靠这条让盾牌生效。
     *
     * <p>{@code mainResult} 为 {@code null} 视为不换手：{@code InteractionResult} 是枚举，
     * 用 {@code ==} 比较既与调用方（原版同样用 {@code ==}）一致，也不会 NPE。
     *
     * @param mainResult  主手那次的交互结果（可为 {@code null}）
     * @param offHasItem  副手是否非空
     */
    public static boolean shouldTryOffHand(InteractionResult mainResult, boolean offHasItem) {
        return offHasItem && mainResult == InteractionResult.PASS;
    }
}

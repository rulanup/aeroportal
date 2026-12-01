package com.aeroportal.item;

import com.aeroportal.registry.ModDataComponents;
import net.minecraft.ChatFormatting;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResultHolder;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;

/**
 * 传送门连接器：拿着它右键门框方块选角点、潜行右键配对建门，右键空气清除全部选点。
 *
 * <h2>为什么选点状态存在物品上，而不是服务端静态表</h2>
 * <p>旧实现把「玩家 UUID → 选点」放进 {@code PortalFrameBlock} 的静态 {@code Map}，
 * 于是状态属于<b>玩家</b>而不属于<b>物品</b>：同一个人手里的两把连接器共用同一份选点，
 * 玩家之间互相递连接器时状态也跟着人走而不是跟着物品走。这两种行为都说不通。
 * 存进 {@code ItemStack} 的数据组件之后，键是物品实例本身，这些问题一次性消失，
 * 还顺带省掉了「玩家登出后谁来回收这条 UUID 记录」的整个问题（物品栏由存档负责）。
 *
 * <h2>为什么用 DataComponentType 而不是自己往 CompoundTag 里塞键</h2>
 * <p>1.21.1 的 {@code ItemStack} 已经没有「随便挂一个 CompoundTag」这条路了：数据一律走组件。
 * 组件还自带三件免费的东西：{@code Codec} 负责存档、{@code StreamCodec} 负责同步、
 * 而且组件参与 {@code isSameItemSameComponents}，带不同选点的两把连接器不会被当成可合并的一摞。
 *
 * <h2>为什么强制不可堆叠</h2>
 * <p>若允许 64 个一摞，这 64 个就是<b>同一个</b> {@code ItemStack}，共享同一份组件——
 * 又绕回「所有连接器共用一个状态」的老问题，只是范围小了点。见构造器里的 {@code stacksTo(1)}。
 */
public class PortalConnectorItem extends Item {

    public PortalConnectorItem(Properties properties) {
        // 不可堆叠的理由见类注释：选点状态是「每个物品实例一份」，堆叠会让实例概念消失
        super(properties.stacksTo(1));
    }

    /**
     * 右键空气：清除这把连接器上的全部选点（角点 + 两扇已记录的门框）。
     *
     * <p>为什么需要这个入口：建门是一条不归路（会写存档），所以状态机在失败时一律保留选点；
     * 保留得太多之后，玩家没有任何办法把它清干净——只能把连接器扔了重做一把。
     * 右键空气是「不指向任何东西」的手势，不会与选角点（必须点门框方块）冲突。
     *
     * <p>空的时候也要提示：一声不响会让玩家以为右键没生效/物品坏了，
     * 而这恰好是「清除」这个动作最容易被误解的场合。
     */
    @Override
    public InteractionResultHolder<ItemStack> use(Level level, Player player, InteractionHand hand) {
        ItemStack stack = player.getItemInHand(hand);
        if (level.isClientSide) {
            // 客户端只负责摆手反馈：判定与写组件都留在服务端，否则两端各写一次、
            // 还会因为客户端先改导致「看起来清了但服务端没清」
            return InteractionResultHolder.sidedSuccess(stack, true);
        }

        PortalConnectorState state = stateOf(stack);
        boolean hadSomething = !state.isEmpty();
        if (hadSomething) {
            setState(stack, PortalConnectorState.EMPTY);
        }

        // 用 action bar（第二个参数 true）而不是聊天栏：清除是高频、可重复的手势，
        // 每次都往聊天里刷一行会把真正的建门提示顶掉
        player.displayClientMessage(Component.translatable(hadSomething
                        ? "message.aeroportal.connector.cleared"
                        : "message.aeroportal.connector.already_empty")
                .withStyle(hadSomething ? ChatFormatting.GREEN : ChatFormatting.GRAY), true);
        return InteractionResultHolder.sidedSuccess(stack, false);
    }

    /** 读取这件物品上的选点状态；从未写过时返回 {@link PortalConnectorState#EMPTY}（组件缺失，不是错误）。 */
    public static PortalConnectorState stateOf(ItemStack stack) {
        return read(stack, ModDataComponents.CONNECTOR_STATE.get());
    }

    /** 把状态写回这件物品；空状态写回时删掉组件，不留一份「写着空」的无用 NBT。 */
    public static void setState(ItemStack stack, PortalConnectorState state) {
        write(stack, ModDataComponents.CONNECTOR_STATE.get(), state);
    }

    /**
     * 按给定的组件类型读状态。
     *
     * <p>为什么要多一个「显式传类型」的重载：单元测试里拿不到注册过的 {@code DataComponentType}
     * （mod 的注册事件在纯 JUnit 里不会跑），只能自建一个同类型的组件。
     * 把读/写逻辑放在这个重载里，测试就能覆盖真正的读写语义，而不是另写一份仿制品。
     */
    public static PortalConnectorState read(ItemStack stack, DataComponentType<PortalConnectorState> type) {
        PortalConnectorState state = stack.get(type);
        return state == null ? PortalConnectorState.EMPTY : state;
    }

    /** 按给定的组件类型写状态；测试也走这个入口（为什么需要显式类型，见 {@link #read}）。 */
    public static void write(ItemStack stack, DataComponentType<PortalConnectorState> type,
                             PortalConnectorState state) {
        if (state == null || state.isEmpty()) {
            // 「清空」= 删掉组件。若改成 set 一份空状态，物品 NBT 里会永远挂着一个空复合标签：
            // 存档/网络包白白多一截，而且 isSameItemSameComponents 会把"用过的空连接器"和全新的判成不同。
            stack.remove(type);
        } else {
            stack.set(type, state);
        }
    }
}

package com.aeroportal.registry;

import com.aeroportal.AeroPortals;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.CreativeModeTab;
import net.minecraft.world.item.ItemStack;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.ModList;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.fml.event.lifecycle.FMLConstructModEvent;
import net.neoforged.neoforge.registries.DeferredHolder;
import net.neoforged.neoforge.registries.DeferredRegister;

/**
 * 创造模式物品栏注册（{@code aeroportal:main}）。
 *
 * <p>存在的理由：门框与连接器目前只能靠 {@code /give} 或命令拿到，普通玩家在游戏里根本摸不到，
 * 于是"能拿到"这件事本身就是一个独立缺口。物品栏是成本最低的补齐方式，且不需要动被占用的
 * {@code AeroPortals.java}。
 *
 * <p>自注册方式与 {@link ModBlocks} / {@link ModItems} 完全一致：走 {@code @EventBusSubscriber}
 * 在 {@link FMLConstructModEvent} 里把 mod 事件总线取回来。原因是 1.21.1 的 {@code DeferredRegister}
 * 只有 {@code register(IEventBus)}，没有 {@code register(RegisterEvent)}，拿不到总线就永远不会注册。
 */
@EventBusSubscriber(modid = AeroPortals.MODID, bus = EventBusSubscriber.Bus.MOD)
public final class ModCreativeTabs {

    /**
     * 创造标签页是普通注册表 {@link Registries#CREATIVE_MODE_TAB} 的元素，
     * 没有像 {@code createBlocks()} / {@code createItems()} 那样的专用工厂方法，所以用通用 {@code create}。
     */
    public static final DeferredRegister<CreativeModeTab> TABS =
            DeferredRegister.create(Registries.CREATIVE_MODE_TAB, AeroPortals.MODID);

    /**
     * 主标签页。
     *
     * <p>标题用翻译键而不是硬编码字符串：物品栏标题在客户端渲染，服务端无权决定文案，
     * 只有 {@code Component.translatable} 才能让 en_us / zh_cn 各自生效。
     *
     * <p>图标取门框的 {@code ItemStack} 而不是物品本身：{@code icon()} 的形参是
     * {@code Supplier<ItemStack>}，并且是在客户端建表时才求值，所以这里写成 lambda 可以避开
     * "静态初始化期物品还没注册"的时序问题。
     */
    public static final DeferredHolder<CreativeModeTab, CreativeModeTab> MAIN = TABS.register("main",
            () -> CreativeModeTab.builder()
                    .title(Component.translatable("itemGroup.aeroportal.main"))
                    .icon(() -> new ItemStack(ModBlocks.PORTAL_FRAME.get()))
                    .displayItems((parameters, output) -> {
                        // 显式逐个 accept，而不是把整个 DeferredRegister 的内容倒进去：
                        // 物品栏应该只暴露玩家真正用得上的两件东西，以后新增的内部方块不会被误塞进来。
                        output.accept(ModBlocks.PORTAL_FRAME.get());
                        output.accept(ModItems.PORTAL_CONNECTOR.get());
                    })
                    .build());

    private ModCreativeTabs() {
    }

    /** 与 {@link ModBlocks#onConstructMod} 同理：必须在 RegisterEvent 之前把 DeferredRegister 挂到 mod 总线。 */
    @SubscribeEvent
    public static void onConstructMod(FMLConstructModEvent event) {
        register(ModList.get().getModContainerById(AeroPortals.MODID)
                .orElseThrow(() -> new IllegalStateException(
                        "mod container for " + AeroPortals.MODID + " is missing, cannot register creative tabs"))
                .getEventBus());
    }

    public static void register(IEventBus bus) {
        TABS.register(bus);
    }
}

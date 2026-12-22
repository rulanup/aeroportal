package com.aeroportal.registry;

import com.aeroportal.AeroPortals;
import com.aeroportal.item.PortalConnectorItem;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.ModList;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.fml.event.lifecycle.FMLConstructModEvent;
import net.neoforged.neoforge.registries.DeferredItem;
import net.neoforged.neoforge.registries.DeferredRegister;

/**
 * 物品注册。
 *
 * <p>和 {@link ModBlocks} 一样走 {@code @EventBusSubscriber} 自注册，理由见那边的注释。
 */
@EventBusSubscriber(modid = AeroPortals.MODID, bus = EventBusSubscriber.Bus.MOD)
public final class ModItems {

    public static final DeferredRegister.Items ITEMS = DeferredRegister.createItems(AeroPortals.MODID);

    /** 门框方块对应的 BlockItem：没有它，方块只能靠命令放置。 */
    public static final DeferredItem<BlockItem> PORTAL_FRAME = ITEMS.registerSimpleBlockItem(
            "portal_frame", ModBlocks.PORTAL_FRAME, new Item.Properties());

    /**
     * 传送门连接器。默认三点定面，潜行右键切换模式，左键撤销，潜行左键调整吸附。
     *
     * <p>从 {@code registerSimpleItem} 换成 {@link PortalConnectorItem}：选点状态现在存在物品自己的
     * 数据组件里（见 {@link ModDataComponents#ANCHOR_PLAN}），所以它必须是一个有行为的物品类。
     * 堆叠上限、默认组件等约束都由物品类自己声明，注册这里只管注册。
     */
    public static final DeferredItem<PortalConnectorItem> PORTAL_CONNECTOR =
            ITEMS.registerItem("portal_connector", PortalConnectorItem::new, new Item.Properties());

    private ModItems() {
    }

    /** 与 {@link ModBlocks#onConstructMod} 同理：必须在 RegisterEvent 之前把 DeferredRegister 挂到 mod 总线。 */
    @SubscribeEvent
    public static void onConstructMod(FMLConstructModEvent event) {
        register(ModList.get().getModContainerById(AeroPortals.MODID)
                .orElseThrow(() -> new IllegalStateException(
                        "mod container for " + AeroPortals.MODID + " is missing, cannot register items"))
                .getEventBus());
    }

    public static void register(IEventBus bus) {
        ITEMS.register(bus);
    }
}

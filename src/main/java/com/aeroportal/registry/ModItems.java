package com.aeroportal.registry;

import com.aeroportal.AeroPortals;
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
     * 传送门连接器：本身没有功能实现，作用只是给门框方块一个可判定的"选中角点"手势。
     * 后续接线时它大概还会承担"提交建门"的触发，所以这里先占好注册位。
     */
    public static final DeferredItem<Item> PORTAL_CONNECTOR = ITEMS.registerSimpleItem("portal_connector");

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

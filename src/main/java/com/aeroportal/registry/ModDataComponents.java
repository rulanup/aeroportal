package com.aeroportal.registry;

import com.aeroportal.AeroPortals;
import com.aeroportal.item.PortalConnectorState;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.registries.Registries;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.ModList;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.fml.event.lifecycle.FMLConstructModEvent;
import net.neoforged.neoforge.registries.DeferredHolder;
import net.neoforged.neoforge.registries.DeferredRegister;

/**
 * 数据组件注册。
 *
 * <p>与 {@link ModBlocks}/{@link ModItems} 同样走 {@code @EventBusSubscriber} 自注册，理由见那边的注释。
 */
@EventBusSubscriber(modid = AeroPortals.MODID, bus = EventBusSubscriber.Bus.MOD)
public final class ModDataComponents {

    public static final DeferredRegister.DataComponents DATA_COMPONENTS =
            DeferredRegister.createDataComponents(Registries.DATA_COMPONENT_TYPE, AeroPortals.MODID);

    /**
     * 传送门连接器的选点状态（角点 A + 维度 + 两扇已完成的门框）。
     *
     * <p>{@code persistent} 是存档用的 Codec，{@code networkSynchronized} 是同步用的 StreamCodec：
     * 两个都给才有完整语义。只给 persistent 也能编译通过，但物品同步到客户端时这个组件会被直接丢掉，
     * 于是客户端拿到一把"空连接器"——将来任何客户端侧的提示/tooltip 都会读到错误的状态。
     *
     * <p>组件挂在物品上而不是一个世界级的 map 上，是本轮改动的核心：状态的键从此是物品实例。
     */
    public static final DeferredHolder<DataComponentType<?>, DataComponentType<PortalConnectorState>>
            CONNECTOR_STATE = DATA_COMPONENTS.registerComponentType(
                    "portal_connector_state",
                    builder -> builder.persistent(PortalConnectorState.CODEC)
                            .networkSynchronized(PortalConnectorState.STREAM_CODEC));

    private ModDataComponents() {
    }

    public static final DeferredHolder<DataComponentType<?>, DataComponentType<com.aeroportal.anchor.AnchorPlan>>
            ANCHOR_PLAN = DATA_COMPONENTS.registerComponentType("anchor_plan",
                    builder -> builder.persistent(com.aeroportal.anchor.AnchorPlan.CODEC)
                            .networkSynchronized(com.aeroportal.anchor.AnchorPlan.STREAM_CODEC));

    /** 同 {@link ModItems#onConstructMod}：必须早于 RegisterEvent 把 DeferredRegister 挂到 mod 总线。 */
    @SubscribeEvent
    public static void onConstructMod(FMLConstructModEvent event) {
        register(ModList.get().getModContainerById(AeroPortals.MODID)
                .orElseThrow(() -> new IllegalStateException(
                        "mod container for " + AeroPortals.MODID + " is missing, cannot register data components"))
                .getEventBus());
    }

    public static void register(IEventBus bus) {
        DATA_COMPONENTS.register(bus);
    }
}

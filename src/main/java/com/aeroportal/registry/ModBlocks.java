package com.aeroportal.registry;

import com.aeroportal.AeroPortals;
import com.aeroportal.block.PortalFrameBlock;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.material.MapColor;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.ModList;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.fml.event.lifecycle.FMLConstructModEvent;
import net.neoforged.neoforge.registries.DeferredBlock;
import net.neoforged.neoforge.registries.DeferredRegister;

/**
 * 方块注册。
 *
 * <p>刻意不通过 {@code AeroPortals} 构造器注册：那个文件当前被别人占用，
 * 所以这里用 {@code @EventBusSubscriber} 自注册，类被扫描到就等于完成注册。
 */
@EventBusSubscriber(modid = AeroPortals.MODID, bus = EventBusSubscriber.Bus.MOD)
public final class ModBlocks {

    public static final DeferredRegister.Blocks BLOCKS = DeferredRegister.createBlocks(AeroPortals.MODID);

    /**
     * 传送门门框：暂时是普通方块行为（可放置、可破坏），右键采集角点的逻辑在方块自己身上。
     * 不加 {@code requiresCorrectToolForDrops()}：本仓库还没有 mineable 标签，
     * 加上之后没有"正确工具"能挖出掉落，反而会让掉落表形同虚设。
     */
    public static final DeferredBlock<PortalFrameBlock> PORTAL_FRAME = BLOCKS.registerBlock(
            "portal_frame",
            PortalFrameBlock::new,
            BlockBehaviour.Properties.of()
                    .mapColor(MapColor.METAL)
                    .strength(3.0F)
                    .sound(SoundType.METAL));

    private ModBlocks() {
    }

    /**
     * 1.21.1 的 {@code DeferredRegister} 只提供 {@code register(IEventBus)}，没有 {@code register(RegisterEvent)}，
     * 所以必须先拿到 mod 事件总线。构造器不能改，这里在 mod 构造完成时从 {@link ModList} 把容器取回来。
     * 时机很关键：必须早于 RegisterEvent，否则方块永远注册不上（进游戏就是缺失方块）。
     */
    @SubscribeEvent
    public static void onConstructMod(FMLConstructModEvent event) {
        register(ModList.get().getModContainerById(AeroPortals.MODID)
                .orElseThrow(() -> new IllegalStateException(
                        "mod container for " + AeroPortals.MODID + " is missing, cannot register blocks"))
                .getEventBus());
    }

    public static void register(IEventBus bus) {
        BLOCKS.register(bus);
    }
}

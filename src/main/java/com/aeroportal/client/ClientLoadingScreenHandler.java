package com.aeroportal.client;

import com.aeroportal.AeroPortals;
import net.minecraft.client.gui.screens.LevelLoadingScreen;
import net.minecraft.client.gui.screens.ReceivingLevelScreen;
import net.minecraft.client.gui.screens.Screen;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.ScreenEvent;

/**
 * 监听客户端界面打开与 tick：在 {@link LoadingScreenSuppression} 抑制窗口内取消
 * {@link ReceivingLevelScreen} 与 {@link LevelLoadingScreen} 的打开，从而隐藏传送门跨维度加载屏。
 */
@EventBusSubscriber(modid = AeroPortals.MODID, value = Dist.CLIENT)
public final class ClientLoadingScreenHandler {

    private ClientLoadingScreenHandler() {
    }

    @SubscribeEvent
    public static void onScreenOpening(ScreenEvent.Opening event) {
        Screen next = event.getNewScreen();
        if (LoadingScreenSuppression.GLOBAL.tryConsume(isLoadingScreen(next))) {
            event.setCanceled(true);
        }
    }

    @SubscribeEvent
    public static void onClientTick(ClientTickEvent.Post event) {
        LoadingScreenSuppression.GLOBAL.tick();
    }

    @SubscribeEvent
    public static void onLoggingOut(ClientPlayerNetworkEvent.LoggingOut event) {
        LoadingScreenSuppression.GLOBAL.reset();
    }

    static boolean isLoadingScreen(Screen screen) {
        return screen instanceof ReceivingLevelScreen || screen instanceof LevelLoadingScreen;
    }
}

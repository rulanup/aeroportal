package com.aeroportal.mixin.client;

import com.aeroportal.client.CrossPortalInteraction;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 隔门右键的注入点：在 {@code Minecraft#startUseItem} 的入口处抢先判定。
 *
 * <h2>为什么钉在 HEAD，而不是 {@code useItemOn} / {@code useItem} 上</h2>
 * <p>原版一次右键会先遍历双手、再按 {@code hitResult} 的类型分派到
 * {@code gameMode.useItemOn} / {@code useItem} / {@code interactAt} 三条路之一。
 * 若注入在下面任何一处，都会出现两种问题：其一，门后若是空位（MISS 分支），
 * 根本没有方块方法可注入；其二，一处命中不代表另一处不会跟着跑，
 * 于是"隔门放方块"之后原版还会顺手对着门后的墙再交互一次（重复开门、重复音效）。
 * 只在 {@code startUseItem} 的 HEAD 拦一次，语义最干净：要么整次右键交给穿门链路，
 * 要么整次交还原版，不存在"半次"。
 *
 * <h2>为什么取消（{@code ci.cancel()}）而不是让它继续跑</h2>
 * <p>取消是必须的：原版拾取结果指向的是本维度门后的方块，让它继续执行
 * 就是"玩家看到的是对侧世界，动到的是本维度"这类最难排查的错位。
 * 代价是原版方法体里的 {@code rightClickDelay = 4} 也不会执行，
 * 因此重复触发的抑制改由 {@link CrossPortalInteraction} 用 tick 间隔承担。
 *
 * <p>方法描述符必须写全 {@code startUseItem()V}：{@code defaultRequire} 为 1，
 * 名字或描述符对不上会让客户端在启动阶段直接崩在 mixin 应用期，而不是运行到才失效。
 */
@Mixin(Minecraft.class)
public abstract class MinecraftUseItemMixin {

    @Inject(method = "startUseItem()V", at = @At("HEAD"), cancellable = true)
    private void aeroportal$crossPortalUseItem(CallbackInfo ci) {
        if (CrossPortalInteraction.onUseItem((Minecraft) (Object) this)) {
            ci.cancel();
        }
    }
}

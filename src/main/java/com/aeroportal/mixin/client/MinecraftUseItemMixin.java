package com.aeroportal.mixin.client;

import com.aeroportal.client.CrossPortalInteraction;
import com.aeroportal.client.anchor.AnchorInput;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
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
 *
 * <h2>取消的副作用：必须自己把 {@code rightClickDelay} 补上</h2>
 * <p>原版把"下一次右键还要等几 tick"记在 {@code Minecraft#rightClickDelay} 里
 * （{@code Minecraft.java:353}，{@code private int}），而置 4 的那行
 * （{@code Minecraft.java:1702}，{@code this.rightClickDelay = 4;}）就在
 * {@code startUseItem} 方法体的最前面。HEAD 处一取消，这行就永不执行，
 * 于是 {@code handleKeybinds} 里那道 {@code rightClickDelay == 0} 的闸门恒为真：
 * <ul>
 *   <li>{@code Minecraft.java:2031} 的"按住右键"分支会每 tick 都调一次
 *       {@code startUseItem}（20 次/秒，原版是 4 tick 一次、约 5 次/秒）；</li>
 *   <li>{@code Minecraft.java:2022} 的 {@code while (keyUse.consumeClick())}
 *       与 :2031 在同一 tick 里都会调，原版正是靠刚置上的 4 挡掉第二次；
 *       少了它，按下那一 tick 会各放一次，表现就是"点一下右键冒出两个方块"。</li>
 * </ul>
 * <p>所以本类不只是"取消"，它必须替被取消掉的方法体把这一行补回来——
 * 见 {@link #aeroportal$crossPortalUseItem} 里的注释。
 *
 * <h2>名字与描述符必须一字不差</h2>
 * <p>{@code aeroportal.mixins.json} 里 {@code required=true} 且
 * {@code injectors.defaultRequire=1}：注入点找不到就是**启动期硬崩**，
 * 不会退化成一枚静默失效的 mixin。因此 {@code method = "startUseItem()V"}
 * 的描述符、以及 {@code @Shadow} 的字段名 {@code rightClickDelay} 与类型 {@code int}
 * 都对着 Mojang 官方映射的原版源码逐字核对过，改动前请重新核对。
 */
@Mixin(Minecraft.class)
public abstract class MinecraftUseItemMixin {

    /**
     * 原版右键冷却计数（{@code Minecraft.java:353}）。
     *
     * <p>被 {@code Minecraft#tick} 每 tick 递减一次（{@code Minecraft.java:1793-1794}），
     * 由 {@code startUseItem} 置 4（{@code Minecraft.java:1702}）。
     * {@code MinecraftMixin} 已 shadow 了 {@code mainRenderTarget}，与本字段互不影响：
     * 每个 mixin 各自 shadow 自己需要的字段是合法且推荐的写法，不必合并到一个 mixin 里
     * （合并只会让两处互不相关的关注点互相牵连）。
     */
    @Shadow
    private int rightClickDelay;

    /**
     * 抢在 {@code startUseItem} 之前决定这次右键归谁。
     *
     * <p>只有在 {@link CrossPortalInteraction#onUseItem} 返回 {@code true}
     * （即穿门链路真的接管了这次右键、我们要把它 {@code ci.cancel()} 掉）时才补
     * {@code rightClickDelay = 4}。返回 {@code false} 表示交还原版，此时**不能动**这个字段：
     * 原版自己会在方法体里置 4，我们提前插手只会让交还后的第一次右键平白多等 4 tick。
     *
     * <p>{@code this.rightClickDelay = 4;} 这行的语义是"恢复原版节奏"，不是"我们的节流实现"：
     * 它是被取消掉的原版语句的等价物，值也照抄原版（4）。它的作用面比"限制连点"更宽——
     * 同一次按键里 {@code handleKeybinds} 有两条路径会调 {@code startUseItem}
     * （{@code Minecraft.java:2022} 的 consumeClick 循环与 :2031 的按住分支），
     * 置 4 之后第二条会被 {@code rightClickDelay == 0} 直接挡掉；
     * 按住期间也回到"每 4 tick 一次"的原版速率，而不是每 tick 一次。
     * 真正的节流（同一目标去重）仍由 {@link CrossPortalInteraction} 自己负责，
     * 两者职责不重叠：这里管的是"原版多久允许调一次 startUseItem"。
     */
    @Inject(method = "startUseItem()V", at = @At("HEAD"), cancellable = true)
    private void aeroportal$crossPortalUseItem(CallbackInfo ci) {
        if (AnchorInput.active()) {
            this.rightClickDelay = 4;
            ci.cancel();
            return;
        }
        if (CrossPortalInteraction.onUseItem((Minecraft) (Object) this)) {
            // 补回被取消的方法体第一行：不补则 rightClickDelay 恒为 0，
            // 按住右键每 tick 都进本方法（20 次/秒），按下那一 tick 还会被两条路径各调一次。
            this.rightClickDelay = 4;
            ci.cancel();
        }
    }

    // Only the consumeClick loop, not vanilla's held-key repeat call.
    @Inject(method = "handleKeybinds", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/Minecraft;startUseItem()V", ordinal = 0))
    private void aeroportal$anchorPress(CallbackInfo ci) {
        AnchorInput.use();
    }
}

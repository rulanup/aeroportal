package com.aeroportal.mixin.client;

import com.aeroportal.client.CrossPortalDigging;
import com.aeroportal.client.CrossPortalPick;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 左键挖掘的接管点：把"准星穿门命中对侧方块"从原版挖掘链路里分流到
 * {@link CrossPortalDigging}。
 *
 * <h2>为什么打这三个方法、且必须写完整描述符</h2>
 * <p>{@code Minecraft} 里名字带 {@code tick} 的成员不止一个（{@code tick()}、{@code tickRateManager}
 * 相关的调用、以及 {@code runTick} 里的私有辅助），只写方法名会让 Mixin 在
 * 解析阶段报 "ambiguous" 或注入到错误的那个重载上。因此一律写全描述符：
 * <ul>
 *   <li>{@code startAttack()Z}：按下左键的<b>按键沿</b>，原版在这里决定"打实体/开始挖方块"；</li>
 *   <li>{@code continueAttack(Z)V}：按住期间每 tick 调用，参数是"本次左键是否作用在世界而非 UI"；</li>
 *   <li>{@code tick()V}：客户端主循环单 tick，用 {@code RETURN} 让状态机在"原版输入处理之后"推进。</li>
 * </ul>
 *
 * <h2>为什么是 {@code HEAD + cancellable}</h2>
 * <p>原版 {@code startAttack} 一旦跑起来就会对 {@code minecraft.hitResult} 指向的<b>本地</b>方块
 * 发 {@code START_DESTROY_BLOCK}；{@code continueAttack} 会持续对本地坐标推进破坏进度。
 * 两者都必须在<b>任何副作用之前</b>拦住，{@code RETURN} 或 {@code INVOKE} 位置都会晚一步。
 *
 * <h2>为什么 {@code tick()} 用 {@code RETURN} 而不是 {@code HEAD}</h2>
 * <p>状态机要读的是"这一 tick 原版处理完之后"的准星与按键状态（{@code hitResult} 在本 tick 内
 * 由 {@code gameMode}/{@code GameRenderer} 更新）。放在 {@code HEAD} 会读到上一 tick 的目标，
 * 表现为"准星已经移开了，进度还多跳一拍"。
 */
@Mixin(Minecraft.class)
public abstract class MinecraftAttackMixin {

    /**
     * 按下左键的接管点。
     *
     * <p>返回值语义：原版 {@code startAttack()} 返回 {@code true} 表示"这次点击被消费了"，
     * 外层 {@code handleKeybinds} 据此决定是否继续。我们接管时返回 {@code true}，
     * 保证原版不再走"打实体/挖本地方块"的分支。
     */
    @Inject(method = "startAttack()Z", at = @At("HEAD"), cancellable = true)
    private void aeroportal$crossPortalStartAttack(CallbackInfoReturnable<Boolean> cir) {
        if (CrossPortalDigging.onStartAttack((Minecraft) (Object) this)) {
            cir.setReturnValue(true);
        }
    }

    /**
     * 按住左键期间的接管点：会话进行中直接取消，避免原版对"门后同一坐标"的本地方块重复挖。
     *
     * <p>参数 {@code leftClick} 原样透传（本类不消费它），保持与原版签名一致以便 Mixin 正确匹配。
     */
    @Inject(method = "continueAttack(Z)V", at = @At("HEAD"), cancellable = true)
    private void aeroportal$crossPortalContinueAttack(boolean leftClick, CallbackInfo ci) {
        if (CrossPortalDigging.onContinueAttack((Minecraft) (Object) this)) {
            ci.cancel();
        }
    }

    /**
     * 每 tick 推进两件事，顺序不能反：
     * <ol>
     *   <li>{@link CrossPortalPick#tick} 先重算「这一 tick 的准星穿门目标」——挖掘状态机与右键拦截都只读它的缓存；</li>
     *   <li>{@link CrossPortalDigging#tick} 再据此推进挖掘状态机（中断清理 / 进度心跳 / 完成判定 / 按住左键走进门口的补登记）。</li>
     * </ol>
     * <p>反过来会让状态机永远读到上一 tick 的目标，表现为「准星已经移开了，进度还多跳一拍」。
     */
    @Inject(method = "tick()V", at = @At("RETURN"))
    private void aeroportal$crossPortalDigTick(CallbackInfo ci) {
        Minecraft mc = (Minecraft) (Object) this;
        CrossPortalPick.tick(mc);
        CrossPortalDigging.tick(mc);
    }
}

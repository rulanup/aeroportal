package com.aeroportal.mixin.client;

import com.aeroportal.client.CrossPortalDigging;
import com.aeroportal.client.anchor.AnchorInput;
import com.aeroportal.client.CrossPortalPick;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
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
 *
 * <h2>为什么每次取消 {@code continueAttack} 之前都要把原版破坏状态机归零</h2>
 * <p>{@code MultiPlayerGameMode.stopDestroyBlock()} 是<b>唯一</b>会清 {@code isDestroying}
 * 并补发 {@code ABORT_DESTROY_BLOCK} 的入口，而它只由原版 {@code continueAttack} 的分支调用。
 * 我们长期取消 {@code continueAttack}，等于把这唯一的复位入口也一起掐掉了。于是存在这条真实的
 * 卡死链：
 * <ol>
 *   <li>某帧 {@link CrossPortalDigging#tick} 走 FINISH/ABORT 先 {@code clear()}（会话 {@code active=false}）；</li>
 *   <li><b>同一 tick</b> 稍后 {@code handleKeybinds} 里的 {@code continueAttack} 不再被取消，原版拿到
 *       <b>本地</b> {@code hitResult}；</li>
 *   <li>那格若非空气（门后的墙、门框），原版 {@code continueDestroyBlock}/{@code startDestroyBlock}
 *       把 {@code isDestroying} 置 {@code true}；</li>
 *   <li>下一 tick 我们又开始取消，{@code stopDestroyBlock} 再无入口 → {@code isDestroying}
 *       <b>永久 true</b>；</li>
 *   <li>卡住期间原版 {@code startUseItem()} 的第一道闸 {@code if (!gameMode.isDestroying())}
 *       恒假 → <b>右键彻底失效</b>，同时本地方块被误挖出裂纹。</li>
 * </ol>
 * <p>因此这里的调用语义是"<b>把原版状态机归零</b>"，不是"停挖"：我们自己的挖掘会话完全由
 * {@link CrossPortalDigging} 管，与 {@code MultiPlayerGameMode} 的 {@code isDestroying}
 * 无关；归零只是保证原版那套状态不会因为我们不调用而漏掉复位。{@code isDestroying()} 判一下
 * 可以省掉每 tick 一次无意义的 {@code abortDestroyBlock} 包——{@code stopDestroyBlock()}
 * 内部本身也判，但外层判断让"正常状态"这条热路径零开销。
 *
 * <h2>为什么接管成功时要清 {@code missTime}</h2>
 * <p>按下左键那一 tick，若 {@link CrossPortalPick} 的缓存恰好为空（本 tick 还没重算、或远端区块
 * 数据刚下发），我们没能接管，原版会落到 MISS 分支置 {@code missTime = 10}。而
 * {@code missTime > 0} 时 {@code startAttack()} 会<b>第一行直接返回 false</b>，之后 10 tick 内
 * 所有点击沿都被丢弃。我们的"按住左键补登记"能兜住会话，但兜不住"下一次点击沿走不到接管路径"
 * 这件事。接管成功说明我们确实拿到了目标、并接管了这次点击，此时把 {@code missTime} 清零，
 * 让下一次点击沿正常进入接管分支。
 */
@Mixin(Minecraft.class)
public abstract class MinecraftAttackMixin {

    /**
     * 原版"点击落空/未命中"冷却（{@code Minecraft.java:354}，{@code protected int}）。
     *
     * <p>只读它做"清零"这一个动作，理由见类注释「为什么接管成功时要清 missTime」。
     */
    @Shadow
    protected int missTime;

    /**
     * 按下左键的接管点。
     *
     * <p>返回值语义：原版 {@code startAttack()} 返回 {@code true} 表示"这次点击被消费了"，
     * 外层 {@code handleKeybinds} 据此决定是否继续。我们接管时返回 {@code true}，
     * 保证原版不再走"打实体/挖本地方块"的分支。
     *
     * <p>{@code missTime = 0} 必须在 {@code setReturnValue} 前后都无所谓（原版已被取消，
     * 不会再写它），但一定只在<b>接管成功</b>时做：没接管就说明原版逻辑仍在跑，抢着清会
     * 抹掉它自己刚设的冷却。
     */
    @Inject(method = "startAttack()Z", at = @At("HEAD"), cancellable = true)
    private void aeroportal$crossPortalStartAttack(CallbackInfoReturnable<Boolean> cir) {
        if (AnchorInput.attack() || CrossPortalDigging.onStartAttack((Minecraft) (Object) this)) {
            this.missTime = 0;
            cir.setReturnValue(true);
        }
    }

    /**
     * 按住左键期间的接管点：会话进行中直接取消，避免原版对"门后同一坐标"的本地方块重复挖。
     *
     * <p>取消<b>之前</b>先把原版破坏状态机归零（{@code isDestroying} / {@code destroyBlockPos} /
     * 待补发的 {@code ABORT_DESTROY_BLOCK}）——因为我们不再让原版跑 {@code continueAttack}，
     * 它就是这套状态唯一的复位者。详见类注释「为什么每次取消 continueAttack 之前都要把原版破坏
     * 状态机归零」。
     *
     * <p>参数 {@code leftClick} 原样透传（本类不消费它），保持与原版签名一致以便 Mixin 正确匹配。
     */
    @Inject(method = "continueAttack(Z)V", at = @At("HEAD"), cancellable = true)
    private void aeroportal$crossPortalContinueAttack(boolean leftClick, CallbackInfo ci) {
        Minecraft mc = (Minecraft) (Object) this;
        if (AnchorInput.active() || CrossPortalDigging.onContinueAttack(mc)) {
            if (mc.gameMode != null && mc.gameMode.isDestroying()) {
                // 归零原版状态机，不是"停挖"：我们的会话由 CrossPortalDigging 管。
                mc.gameMode.stopDestroyBlock();
            }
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

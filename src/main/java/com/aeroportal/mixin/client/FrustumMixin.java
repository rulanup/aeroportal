package com.aeroportal.mixin.client;

import com.aeroportal.client.PortalFrustumGuard;
import com.aeroportal.client.PortalRenderHook;
import net.minecraft.client.renderer.culling.Frustum;
import org.joml.FrustumIntersection;
import org.joml.Vector4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 阻断 {@link Frustum#offsetToFullyIncludeCameraCube(int)} 在斜投影/近距离/退化视锥下的无限循环。
 */
@Mixin(Frustum.class)
public abstract class FrustumMixin {

    @Shadow
    @Final
    private FrustumIntersection intersection;

    @Shadow
    private Vector4f viewVector;

    @Shadow
    private double camX;

    @Shadow
    private double camY;

    @Shadow
    private double camZ;

    @Inject(method = "offsetToFullyIncludeCameraCube", at = @At("HEAD"), cancellable = true)
    private void aeroportal$guardOffsetToFullyIncludeCameraCube(int step, CallbackInfoReturnable<Frustum> cir) {
        if (PortalRenderHook.isRenderingPortalView()) {
            // 离屏通道**完全不动**视锥基准点。原因是一条会随 pitch 忽隐忽现的实机缺陷：
            //
            // Frustum.calculateFrustum 里 viewVector 取的是 (投影·视图) 第 2 行，
            // 标准透视下那正是相机的「向后」方向；而离屏通道用的是**斜投影**，
            // 第 2 行已经被换成了裁剪平面（c = 2·plane/(plane·q)），于是 viewVector
            // 变成"目标门平面法向"而不是视线方向。原版这段循环就沿这个错误方向把
            // camX/camY/camZ 每次退 4 格（最多 64 格），把整个剔除体整体平移出去——
            // 平移量取决于门平面法向与视线的关系，也就是**取决于俯仰角**：
            // 平视时法向几乎垂直于视线，平移量最大、远景区段被整片挤出；抬头/低头后
            // 几何关系变了，区段又回到集合里。这正是"抬头就恢复、平视就切掉"的成因。
            //
            // 而这段偏移的唯一目的是"把相机所在的那 8³ 立方体包进视锥"，离屏通道的
            // 区段收集是按纯视锥测试做的（虚拟相机自己所在的区段必然与视锥相交），
            // 根本不需要这次扩张。所以这里直接原样返回，一次都不移动。
            cir.setReturnValue((Frustum) (Object) this);
            return;
        }
        PortalFrustumGuard.Result adjusted = PortalFrustumGuard.offsetBounded(
                this.intersection, this.camX, this.camY, this.camZ, this.viewVector, step,
                PortalFrustumGuard.MAX_DEFAULT_OFFSET_STEPS);
        this.camX = adjusted.camX();
        this.camY = adjusted.camY();
        this.camZ = adjusted.camZ();
        cir.setReturnValue((Frustum) (Object) this);
    }
}

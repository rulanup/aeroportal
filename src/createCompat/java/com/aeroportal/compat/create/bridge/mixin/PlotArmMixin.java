package com.aeroportal.compat.create.bridge.mixin;

import com.aeroportal.net.PlotDrive;
import com.simibubi.create.content.kinetics.mechanicalArm.ArmAngleTarget;
import com.simibubi.create.content.kinetics.mechanicalArm.ArmBlockEntity;
import com.simibubi.create.content.kinetics.mechanicalArm.ArmInteractionPoint;
import net.createmod.catnip.animation.LerpedFloat;
import net.minecraft.util.Mth;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/** Only the server knows the interaction points. Send their resolved angles in plot space. */
@Mixin(value = ArmBlockEntity.class, remap = false)
abstract class PlotArmMixin implements PlotDrive.ArmSource {
    @Shadow float chasedPointProgress;
    @Shadow boolean goggles;
    @Shadow ItemStack heldItem;
    @Shadow ArmBlockEntity.Phase phase;
    @Shadow LerpedFloat baseAngle;
    @Shadow LerpedFloat lowerArmAngle;
    @Shadow LerpedFloat upperArmAngle;
    @Shadow LerpedFloat headAngle;
    @Shadow ArmAngleTarget previousTarget;
    @Shadow protected abstract boolean isOnCeiling();
    @Shadow private ArmInteractionPoint getTargetedInteractionPoint() { throw new AssertionError(); }

    @Unique private PlotDrive.Arm aeroportal$last, aeroportal$start;
    @Unique private float aeroportal$startYaw;

    @Override public PlotDrive.Arm aeroportal$arm() {
        var point = getTargetedInteractionPoint();
        var be = (ArmBlockEntity)(Object)this;
        var target = point == null ? previousTarget : point.getTargetAngles(be.getBlockPos(), isOnCeiling());
        var angles = (PlotAnglesAccessor)(Object)target;
        return new PlotDrive.Arm(chasedPointProgress, angles.aeroportal$base(), angles.aeroportal$lower(),
                angles.aeroportal$upper(), angles.aeroportal$head(), point != null,
                phase == ArmBlockEntity.Phase.DANCING, goggles, Item.getId(heldItem.getItem()));
    }

    @Override public void aeroportal$animate(PlotDrive.Arm now) {
        var rest = (PlotAnglesAccessor)(Object)previousTarget;
        if (aeroportal$last == null || now.progress() < aeroportal$last.progress()
                || now.targeted() != aeroportal$last.targeted()) {
            aeroportal$start = aeroportal$last;
            aeroportal$startYaw = baseAngle.getValue();
        }
        // Create retracts to the rest pose during the first half of each move.
        float p = now.progress();
        boolean retract = p < .5f;
        var from = retract && aeroportal$start != null && aeroportal$start.targeted() ? aeroportal$start : null;
        var to = !retract && now.targeted() ? now : null;
        float t = retract ? 2 * p : 2 * p - 1;
        baseAngle.setValue(Mth.rotLerp(p, aeroportal$startYaw, now.targeted() ? now.base() : aeroportal$startYaw));
        lowerArmAngle.setValue(Mth.lerp(t, from == null ? rest.aeroportal$lower() : from.lower(),
                to == null ? rest.aeroportal$lower() : to.lower()));
        upperArmAngle.setValue(Mth.lerp(t, from == null ? rest.aeroportal$upper() : from.upper(),
                to == null ? rest.aeroportal$upper() : to.upper()));
        headAngle.setValue(Mth.rotLerp(t, from == null ? rest.aeroportal$head() : from.head(),
                to == null ? rest.aeroportal$head() : to.head()));
        goggles = now.goggles();
        phase = now.dancing() ? ArmBlockEntity.Phase.DANCING : ArmBlockEntity.Phase.SEARCH_INPUTS;
        if (Item.getId(heldItem.getItem()) != now.item()) heldItem = Item.byId(now.item()).getDefaultInstance();
        aeroportal$last = now;
    }
}

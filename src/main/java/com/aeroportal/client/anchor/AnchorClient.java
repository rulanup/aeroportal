package com.aeroportal.client.anchor;

import com.aeroportal.AeroPortals;
import com.aeroportal.registry.ModItems;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.BlockEntityWithoutLevelRenderer;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.item.ItemStack;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ModelEvent;
import net.neoforged.neoforge.client.extensions.common.IClientItemExtensions;
import net.neoforged.neoforge.client.extensions.common.RegisterClientExtensionsEvent;

@EventBusSubscriber(modid = AeroPortals.MODID, value = Dist.CLIENT)
public final class AnchorClient implements IClientItemExtensions {
    private AnchorRenderer renderer;

    @SubscribeEvent
    public static void extensions(RegisterClientExtensionsEvent event) {
        event.registerItem(new AnchorClient(), ModItems.PORTAL_CONNECTOR);
    }

    @SubscribeEvent
    public static void bake(ModelEvent.ModifyBakingResult event) {
        AnchorModel.wrap(event);
    }

    @Override
    public BlockEntityWithoutLevelRenderer getCustomRenderer() {
        if (renderer == null) renderer = new AnchorRenderer();
        return renderer;
    }

    @Override
    public boolean applyForgeHandTransform(PoseStack poses, LocalPlayer player, HumanoidArm arm,
                                           ItemStack stack, float partialTick, float equip, float swing) {
        // Vanilla equip offset, but a small wrist stroke instead of swinging the scope across the reticle.
        int side = arm == HumanoidArm.RIGHT ? 1 : -1;
        float stroke = (float) Math.sin(Math.PI * swing);
        poses.translate(side * (.56f - .022f * stroke), -.52f - .6f * equip + .015f * stroke, -.72f - .048f * stroke);
        if (stroke != 0) poses.mulPose(Axis.XP.rotationDegrees(-4 * stroke));
        return true;
    }
}

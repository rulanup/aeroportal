package com.aeroportal.client.compat;

import com.aeroportal.AeroPortals;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import java.util.Map;
import java.util.WeakHashMap;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.block.model.ItemOverrides;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.ModList;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.RenderPlayerEvent;
import net.neoforged.neoforge.client.model.BakedModelWrapper;
import org.jetbrains.annotations.Nullable;

/** YSM 2.6.5 supplies its own animated hand locator before invoking vanilla ItemInHandRenderer.
 * No references to optional classes, obfuscated names, texture IDs or individual characters.
 */
@EventBusSubscriber(modid = AeroPortals.MODID, value = Dist.CLIENT)
public final class YsmGrip {
    private static final Map<Player, Boolean> EXTERNAL = new WeakHashMap<>();
    private static final boolean INSTALLED = ModList.get().isLoaded("yes_steve_model");

    private YsmGrip() {}

    @SubscribeEvent(priority = EventPriority.LOWEST, receiveCanceled = true)
    public static void observe(RenderPlayerEvent.Pre event) {
        if (!INSTALLED) return;
        // Observed after the replacement layer, so use the last completed render for this player.
        if (event.isCanceled()) EXTERNAL.put(event.getEntity(), true);
        else EXTERNAL.remove(event.getEntity());
    }

    @SubscribeEvent
    public static void leave(ClientPlayerNetworkEvent.LoggingOut event) { EXTERNAL.clear(); }

    public static ItemOverrides overrides(BakedModel model) {
        if (!INSTALLED) return ItemOverrides.EMPTY;
        BakedModel locator = new BakedModelWrapper<>(model) {
            @Override public BakedModel applyTransform(ItemDisplayContext context, PoseStack poses, boolean left) {
                if (context != ItemDisplayContext.THIRD_PERSON_LEFT_HAND
                        && context != ItemDisplayContext.THIRD_PERSON_RIGHT_HAND) {
                    return originalModel.applyTransform(context, poses, left);
                }
                // Map the centre of the rubber grip (8, 4, 13.55) to the external origin.
                // Keep the inherited pose, rotation, handedness and bone scale intact.
                poses.mulPose(Axis.XP.rotationDegrees(58));
                poses.scale(.55f, .55f, .55f);
                poses.translate(0, 4f / 16, -5.55f / 16);
                return this;
            }
        };
        return new ItemOverrides() {
            @Override public BakedModel resolve(BakedModel base, ItemStack stack, @Nullable ClientLevel level,
                                                @Nullable LivingEntity owner, int seed) {
                return owner instanceof Player player && EXTERNAL.containsKey(player) ? locator : base;
            }
        };
    }
}

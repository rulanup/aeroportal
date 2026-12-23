package com.aeroportal.compat.sodium.mixin;

import net.caffeinemc.mods.sodium.client.world.LevelSlice;
import net.minecraft.client.multiplayer.ClientLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = LevelSlice.class, remap = false)
public interface SliceAccess {
    @Accessor("level") ClientLevel aeroportal$level();
}

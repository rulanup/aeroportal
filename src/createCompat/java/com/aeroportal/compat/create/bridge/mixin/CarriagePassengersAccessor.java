package com.aeroportal.compat.create.bridge.mixin;

import com.simibubi.create.content.trains.entity.Carriage;
import java.util.Map;
import net.minecraft.nbt.CompoundTag;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.gen.Accessor;

@Pseudo
@Mixin(value = Carriage.class, remap = false)
public interface CarriagePassengersAccessor {
    @Accessor("serialisedPassengers")
    Map<Integer, CompoundTag> aeroportal$pendingSeats();
}

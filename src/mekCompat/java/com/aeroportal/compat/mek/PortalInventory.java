package com.aeroportal.compat.mek;

import com.aeroportal.compat.pipe.PipeLinks;
import com.aeroportal.compat.pipe.PipeLinks.Face;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import mekanism.api.text.EnumColor;
import mekanism.common.content.network.transmitter.LogisticalTransporterBase;
import mekanism.common.lib.inventory.TransitRequest;
import mekanism.common.tile.transmitter.TileEntityTransmitter;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.items.IItemHandler;

/** The source path ends at the gate. The next transporter starts a native transit
 * only after it has a real destination. Never hold a second copy of an item. */
public record PortalInventory(Face face) implements IItemHandler {
    private static final ThreadLocal<Set<UUID>> ROUTING = ThreadLocal.withInitial(HashSet::new);

    public static boolean canInsert(Level level, BlockPos destination, Direction side, EnumColor color, ItemStack stack) {
        if (!(level instanceof ServerLevel world)) return false;
        var face = new Face(world, destination.relative(side.getOpposite()), side);
        return new PortalInventory(face).insert(stack, color, true).getCount() < stack.getCount();
    }

    @Override
    public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
        return slot == 0 ? insert(stack, null, simulate) : stack;
    }

    private ItemStack insert(ItemStack stack, EnumColor color, boolean simulate) {
        if (stack.isEmpty()) return stack;
        var other = PipeLinks.peer(face);
        if (other == null || !(face.tile() instanceof TileEntityTransmitter source)
                || !(source.getTransmitter() instanceof LogisticalTransporterBase from)
                || !(other.tile() instanceof TileEntityTransmitter target)
                || !(target.getTransmitter() instanceof LogisticalTransporterBase to)
                || !from.hasTransmitterNetwork() || !to.hasTransmitterNetwork()
                || !from.canEmitTo(face.side()) || !to.canReceiveFrom(other.face().side())) return stack;
        if (color == null) color = from.getColor();
        if (color != null && to.getColor() != null && color != to.getColor()) return stack;
        var visited = ROUTING.get();
        UUID here = from.getTransmitterNetwork().getUUID();
        if (visited.size() >= 32 || !visited.add(here)) return stack;
        try {
            if (visited.contains(to.getTransmitterNetwork().getUUID())) return stack;
            long entrance = other.face().pos().relative(other.face().side()).asLong();
            var result = to.insertUnchecked(entrance, TransitRequest.simple(stack.copy()),
                    color == null ? to.getColor() : color, !simulate, 1);
            return result.isEmpty() ? stack : stack.copyWithCount(stack.getCount() - result.getSendingAmount());
        } finally {
            visited.remove(here);
            if (visited.isEmpty()) ROUTING.remove();
        }
    }

    @Override public int getSlots() { return 1; }
    @Override public ItemStack getStackInSlot(int slot) { return ItemStack.EMPTY; }
    @Override public ItemStack extractItem(int slot, int count, boolean simulate) { return ItemStack.EMPTY; }
    @Override public int getSlotLimit(int slot) { return 64; }
    @Override public boolean isItemValid(int slot, ItemStack stack) { return slot == 0; }
}

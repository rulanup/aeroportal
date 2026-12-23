package com.aeroportal.net;

import io.netty.buffer.Unpooled;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PlotDriveTest {
    @Test void roundTripPreservesPlotPositionAnglesAndRemoval() {
        var arm = new PlotDrive.Arm(.75f, -170, 130, 68, 29, true, false, true, 73);
        for (var sample : new PlotDrive.Sample[]{new PlotDrive.Sample(5, -48, arm),
                new PlotDrive.Sample(23, 0, null), null}) {
            var packet = new PlotDrive(ResourceLocation.withDefaultNamespace("the_end"), UUID.randomUUID(),
                    new BlockPos(20481033, 129, 20481034), sample);
            var buf = new FriendlyByteBuf(Unpooled.buffer());
            try {
                PlotDrive.CODEC.encode(buf, packet);
                assertEquals(packet, PlotDrive.CODEC.decode(buf));
                assertFalse(buf.isReadable());
            } finally {
                buf.release();
            }
        }
    }

    @Test void rejectsInvalidAnimationData() {
        assertThrows(IllegalArgumentException.class, () -> new PlotDrive.Sample(1, Float.NaN, null));
        assertThrows(IllegalArgumentException.class,
                () -> new PlotDrive.Arm(2, 0, 0, 0, 0, true, false, true, 0));
        assertThrows(IllegalArgumentException.class,
                () -> new PlotDrive.Arm(.5f, 0, Float.POSITIVE_INFINITY, 0, 0, true, false, true, 0));
    }
}

package com.aeroportal.net;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.util.UUID;
import net.minecraft.resources.ResourceLocation;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PortalPredictPreflightAbortPayloadTest {
    @Test
    void abortRoundTripPreservesCrossingAndSourceRecoveryEvidence() {
        var link = UUID.fromString("2d7a8efc-a966-4e61-bfd1-3861e8b0386c");
        var dimension = ResourceLocation.parse("minecraft:overworld");
        var input = new PortalPredictPreflightAbortPayload(11, link, true, dimension,
                20.0, 21.0, new Vector3d(1, -59.4, -1), new Vector3d(1, -59.6, -1),
                new Vector3d(1, 0.5, 0), PortalPredictPreflightAbortPayload.DESTINATION_APERTURE_NOT_FIT);
        ByteBuf buffer = Unpooled.buffer();
        try {
            PortalPredictPreflightAbortPayload.STREAM_CODEC.encode(buffer, input);
            var output = PortalPredictPreflightAbortPayload.STREAM_CODEC.decode(buffer);
            assertEquals(input, output);
            assertFalse(buffer.isReadable());
        } finally {
            buffer.release();
        }
    }
}

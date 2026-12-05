package com.aeroportal.net;

import io.netty.buffer.Unpooled;
import java.util.List;
import java.util.UUID;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.RegistryFriendlyByteBuf;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class RemoteEntityPayloadCodecTest {
    @Test
    void spawnRoundTripPreservesDistinctHeadAndBodyYaw() {
        RemoteEntitySpawnPayload payload = new RemoteEntitySpawnPayload(
                "minecraft:the_nether", 52, UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"),
                "TestBot", "minecraft:player", 1.0, 65.0, -2.0,
                15.0F, -8.0F, 75.0F, 21.0F, 0, (byte) 0, (byte) 0, 20.0F, List.of());
        RegistryFriendlyByteBuf buffer = new RegistryFriendlyByteBuf(Unpooled.buffer(), RegistryAccess.EMPTY);
        try {
            RemoteEntitySpawnPayload.STREAM_CODEC.encode(buffer, payload);
            int written = buffer.writerIndex();
            buffer.readerIndex(0);
            RemoteEntitySpawnPayload decoded = RemoteEntitySpawnPayload.STREAM_CODEC.decode(buffer);
            assertEquals(written, buffer.readerIndex(), "spawn decode 必须消费全部字段");
            assertFalse(buffer.isReadable());
            assertEquals(75.0F, decoded.yHeadRot(), 0.0F);
            assertEquals(21.0F, decoded.yBodyRot(), 0.0F, "spawn 必须携带服务端身体朝向");
        } finally {
            buffer.release();
        }
    }
}

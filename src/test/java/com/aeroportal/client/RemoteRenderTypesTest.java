package com.aeroportal.client;

import java.lang.reflect.Field;
import net.minecraft.client.renderer.RenderStateShard;
import net.minecraft.client.renderer.RenderType;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class RemoteRenderTypesTest {
    @Test
    void everyRemoteLayerKeepsTheBoundPortalTargetAndLightmap() throws Exception {
        for (RenderType source : RenderType.chunkBufferLayers()) {
            RenderType remote = RemoteRenderTypes.forLayer(source);
            assertNotSame(source, remote);
            assertSame(source.format(), remote.format());
            assertEquals(source.mode(), remote.mode());
            // Execute the actual submission states without a ClientLevel or main LevelRenderer.
            // Vanilla lightmap/translucent states consult that source world and fail here.
            Object state = field(remote, "state");
            for (String name : new String[]{"outputState", "lightmapState"}) {
                RenderStateShard shard = (RenderStateShard) field(state, name);
                assertDoesNotThrow(() -> {
                    shard.setupRenderState();
                    shard.clearRenderState();
                }, source + " must not bind source output/lightmap state");
            }
        }
    }

    private static Object field(Object instance, String name) throws Exception {
        Field field = instance.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(instance);
    }
}

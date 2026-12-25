package com.aeroportal.manager;

import com.aeroportal.manager.ManagerProtocol.Action;
import com.aeroportal.manager.ManagerProtocol.Cavities;
import com.aeroportal.manager.ManagerProtocol.End;
import com.aeroportal.manager.ManagerProtocol.Entry;
import com.aeroportal.manager.ManagerProtocol.Filter;
import com.aeroportal.manager.ManagerProtocol.Reply;
import com.aeroportal.manager.ManagerProtocol.Request;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.DecoderException;
import java.util.List;
import java.util.UUID;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.neoforged.neoforge.network.connection.ConnectionType;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ManagerProtocolTest {
    @Test void roundTripEveryActionIncludingUnicodeAndUnresolvedFrames() {
        var id = UUID.randomUUID();
        var token = UUID.randomUUID();
        var from = new End("minecraft:overworld", -15.5, 60, 12.75, 2, 3, null, true);
        var to = new End("custom:orbit", 12345, 67, 89012.25, 4, 6, UUID.randomUUID(), false);
        var row = new Entry(id, "南站", from, to, UUID.randomUUID(), "Return");
        var single = new Entry(UUID.randomUUID(), "", to, from, null, "");
        assertEquals(single.id().toString().substring(0, 8), single.label());
        var buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), RegistryAccess.EMPTY, ConnectionType.NEOFORGE);
        try {
            for (var action : Action.values()) {
                var req = new Request(42, action, action == Action.LIST ? null : id, "门".repeat(PortalNames.LIMIT),
                        action == Action.CONFIRM ? token : null, "船".repeat(ManagerProtocol.MAX_SEARCH), Filter.MOVING, 6, 4);
                Request.CODEC.encode(buf, req);
                assertEquals(req, Request.CODEC.decode(buf));
                boolean preview = action == Action.PREVIEW_ONE || action == Action.PREVIEW_PAIR;
                var reply = new Reply(42, action, "", 6, 26, true, List.of(row, single), preview ? token : null,
                        preview || action == Action.LOCATE ? row : null, preview ? Cavities.SOURCE : Cavities.NONE);
                Reply.CODEC.encode(buf, reply);
                assertEquals(reply, Reply.CODEC.decode(buf));
                assertEquals(0, buf.readableBytes());
            }
        } finally { buf.release(); }
    }

    @Test void oversizedPageIsRejectedBeforeAllocatingRows() {
        var buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), RegistryAccess.EMPTY, ConnectionType.NEOFORGE);
        try {
            buf.writeVarInt(1);
            buf.writeEnum(Action.LIST);
            buf.writeUtf("");
            buf.writeVarInt(0);
            buf.writeVarInt(Integer.MAX_VALUE);
            buf.writeBoolean(false);
            buf.writeVarInt(Integer.MAX_VALUE);
            assertThrows(DecoderException.class, () -> Reply.CODEC.decode(buf));
        } finally { buf.release(); }
    }

    @Test void namesRejectControlFormattingAndBrokenUnicode() {
        for (String name : List.of("", "  ", "\u00A0", "a\nb", "a\u2028b", "a\u202Eb", "a\u0000b", "§ka", "\uD800", "a".repeat(33)))
            assertFalse(PortalNames.valid(name));
        assertTrue(PortalNames.valid("主城 · Dock #2"));
        assertTrue(PortalNames.valid("界".repeat(32)));
    }
}

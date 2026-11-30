package com.aeroportal.command;

import java.util.Optional;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CommandParseTest {

    @Test
    void testParseCreate() {
        Optional<AeroPortalsCommand.CreateArgs> parsed =
                AeroPortalsCommand.parseCreate(new String[]{"0", "64", "0", "0", "64", "10"});
        assertTrue(parsed.isPresent());
        assertEquals(new BlockPos(0, 64, 0), parsed.get().a());
        assertEquals(new BlockPos(0, 64, 10), parsed.get().b());
        assertEquals(Direction.NORTH, parsed.get().facing());
    }

    @Test
    void testParseCreateWithFacing() {
        Optional<AeroPortalsCommand.CreateArgs> parsed =
                AeroPortalsCommand.parseCreate(new String[]{"0", "64", "0", "0", "64", "10", "south"});
        assertTrue(parsed.isPresent());
        assertEquals(Direction.SOUTH, parsed.get().facing());
    }

    @Test
    void testParseCreateRejectsTooFewArgs() {
        assertTrue(AeroPortalsCommand.parseCreate(new String[]{"0", "64"}).isEmpty());
    }

    @Test
    void testParseCreateRejectsNonNumbers() {
        assertTrue(AeroPortalsCommand.parseCreate(new String[]{"a", "b", "c", "d", "e", "f"}).isEmpty());
    }
}

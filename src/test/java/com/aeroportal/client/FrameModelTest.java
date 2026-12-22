package com.aeroportal.client;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;

class FrameModelTest {
    @Test void everyFaceIgnoresDepthAndPreservesOppositeEdges() {
        for (int mask = 0; mask < 64; mask++) {
            for (int face = 0; face < 6; face++) {
                int visible = mask & ~(3 << (face & ~1));
                int tile = FrameModel.project(mask, face);
                assertEquals(Integer.bitCount(visible), Integer.bitCount(tile));
                assertEquals(tile, FrameModel.project(visible, face));
                if (visible == 3 || visible == 12 || visible == 48) {
                    org.junit.jupiter.api.Assertions.assertTrue(tile == 5 || tile == 10);
                }
            }
        }
    }

    @Test void frontAndBackUseMirroredLocalCoordinates() {
        int upEast = 2 | 32;
        assertEquals(3, FrameModel.project(upEast, 3));
        assertEquals(9, FrameModel.project(upEast, 2));
        int northEast = 4 | 32;
        assertEquals(3, FrameModel.project(northEast, 1));
        assertEquals(6, FrameModel.project(northEast, 0));
    }
}

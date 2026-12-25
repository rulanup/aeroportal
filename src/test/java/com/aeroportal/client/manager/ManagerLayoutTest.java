package com.aeroportal.client.manager;

import com.aeroportal.manager.ManagerProtocol;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ManagerLayoutTest {
    @Test void compactAndWideGuiScalesKeepControlsAndEndpointLinesSeparate() {
        for (int width : new int[]{320, 355, 427, 640, 1920}) {
            for (int height = 240; height <= 380; height++) {
                var box = ManagerLayout.center(width, height);
                assertTrue(box.x() >= 0 && box.x() + box.width() <= width);
                assertTrue(box.y() >= 0 && box.y() + box.height() <= height);
                assertTrue(box.searchWidth() >= 120);
                assertTrue(box.filterWidth() >= 94);
                assertTrue(box.listWidth() >= 105);
                assertTrue(box.actionStep() - 3 >= 54);
                assertTrue(box.details() + 2 * box.actionStep() + 54 <= box.right());
                assertTrue(box.pageSize() >= 4 && box.pageSize() <= ManagerProtocol.MAX_ROWS);
                assertEquals(box.top(), box.row(0));
                for (int i = 0; i < box.pageSize(); i++) assertTrue(box.row(i + 1) - box.row(i) >= 30);
                assertTrue(box.row(box.pageSize()) <= box.bottom() - 22);
                assertTrue(box.endpointHeight() >= 48);
                assertTrue(box.top() + 30 + 2 * box.endpointHeight() <= box.bottom() - 22);
            }
        }
    }

    @Test void resizeKeepsTheFirstPreviouslyDisplayedEntranceOnTheNewPage() {
        var compact = ManagerLayout.center(320, 240);
        var tall = ManagerLayout.center(860, 520);
        assertEquals(4, compact.pageSize());
        assertEquals(8, tall.pageSize());
        assertEquals(1, tall.resizedPage(3, compact));
        assertEquals(6, compact.resizedPage(3, tall));
    }
}

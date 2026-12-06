package com.siroloki.slmusic.ui.player

import org.junit.Assert.*
import org.junit.Test

class QueueDialogTest {
    @Test fun televisionUsesMoreVerticalSpaceAndResizesWithTheScreen() {
        assertTrue(queueListHeight(720, true) > 260)
        assertTrue(queueListHeight(1080, true) > queueListHeight(720, true))
        assertTrue(queueListHeight(720, true) > queueListHeight(720, false))
    }
    @Test fun smallDisplaysReserveSpaceForTitleAndActions() {
        for (height in listOf(320, 480, 720)) {
            assertTrue(queueListHeight(height, false) <= height - 180)
            assertTrue(queueListHeight(height, true) <= height - 180)
        }
    }
}

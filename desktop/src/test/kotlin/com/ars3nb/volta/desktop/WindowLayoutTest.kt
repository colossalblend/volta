package com.ars3nb.volta.desktop

import java.awt.Rectangle
import org.junit.Assert.assertEquals
import org.junit.Test

class WindowLayoutTest {
    private val primary = Rectangle(0, 0, 1920, 1040)
    private val left = Rectangle(-1280, 0, 1280, 984)

    @Test
    fun keepsPositionOnASecondaryDisplayWithNegativeCoordinates() {
        val saved = Rectangle(-1100, 100, 900, 700)
        assertEquals(saved, WindowLayout.restore(WindowLayout.encode(saved), listOf(primary, left)))
    }

    @Test
    fun unpluggedDisplayRecentersOnPrimary() {
        assertEquals(Rectangle(510, 170, 900, 700), WindowLayout.restore("-1100 100 900 700", listOf(primary)))
    }

    @Test
    fun fitsTheWorkAreaAfterAScaleChange() {
        val small = Rectangle(20, 50, 760, 520)
        assertEquals(small, WindowLayout.restore("100 -40 1024 740", listOf(small)))
        assertEquals(small, WindowLayout.restore(null, listOf(small)))
    }

    @Test
    fun ignoresTruncatedOrInvalidSettings() {
        for (invalid in listOf(null, "", "0 1 800", "0 0 -500 600", "0 0 12345678901234 800", "0 x 800 600")) {
            assertEquals(Rectangle(460, 160, 1000, 720), WindowLayout.restore(invalid, listOf(primary)))
        }
    }

    @Test
    fun aWindowStraddlingMonitorsUsesTheLargerOverlap() {
        assertEquals(Rectangle(-900, 100, 900, 700), WindowLayout.restore("-650 100 900 700", listOf(primary, left)))
    }
}

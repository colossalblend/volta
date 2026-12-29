package com.ars3nb.volta.desktop

import org.junit.Assert.assertEquals
import org.junit.Test

class LaunchSummaryTest {
    @Test
    fun neverLogsSubscriptionUrlsOrUnknownArguments() {
        val args = arrayOf("--autostart", "VOLTA://import/test?key=private", "--unknown=private\nforged")
        assertEquals("autostart=true, quit=false, links=1", launchSummary(args))
        assertEquals("autostart=false, quit=true, links=0", launchSummary(arrayOf("--quit")))
    }
}

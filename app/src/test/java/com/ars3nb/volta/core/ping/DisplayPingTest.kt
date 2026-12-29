package com.ars3nb.volta.core.ping

import com.ars3nb.volta.data.model.ServerEntity
import org.junit.Assert.assertEquals
import org.junit.Test

class DisplayPingTest {
    private val node = ServerEntity(id = 7, remark = "FI", address = "test.invalid", port = 443,
        latencyMs = 47, ewmaMs = 381, lastPingAt = 100)

    @Test fun lastSampleWinsOverHistoryAndOlderSweep() {
        assertEquals(47L, node.displayPing())
        assertEquals(47L, node.displayPing(LiveCheck(false, 378, true, at = 99)))
        assertEquals(77L, node.displayPing(LiveCheck(false, 77, true, at = 101)))
    }

    @Test fun failureDoesNotResurrectOldAverage() {
        assertEquals(-1L, node.copy(latencyMs = -1, failStreak = 1).displayPing())
        assertEquals(-2L, node.displayPing(LiveCheck.PENDING))
    }
}

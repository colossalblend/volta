package com.ars3nb.volta.worker

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class ConnectionGuardResumeTest {
    @Test
    fun sleepCancelsWorkBeforeWakeAndNewExitStartsFresh() = runBlocking {
        val events = mutableListOf<String>()
        var now = 0L
        val first = GuardExit(1, 100)
        val second = GuardExit(2, 100) // core swap, same VPN start
        flow<Pair<GuardExit?, Boolean>> {
            emit(first to true)
            now = 60_000L
            emit(first to false)
            emit(first to true)
            emit(null to true)
            emit(second to true)
            emit(second to false)
            emit(second to true)
        }.watchGuard({ now }) { exit, schedule ->
            events += "${exit.id}:${schedule.waitMs(now, 120_000)}"
            if (events.size == 1) {
                try {
                    awaitCancellation()
                } finally {
                    events += "cancelled"
                }
            }
        }
        assertEquals(listOf("1:120000", "cancelled", "1:0", "2:120000", "2:30000"), events)
    }
}

package com.ars3nb.volta.core.vpn

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TunnelStallPolicyTest {
    private val policy = TunnelStallPolicy()

    @Test
    fun sustainedUnansweredTrafficOnTheSamePathRequestsOneFastCheckEvenInBackground() {
        assertNull(policy.sample(2_000, 320, 0))
        val signal = checkNotNull(policy.sample(4_000, 512, 0))
        assertTrue(signal.current)
        assertNull(policy.sample(6_000, 512, 0))
        assertNull(policy.sample(8_000, 512, 0))
        assertTrue(signal.current)
    }

    @Test
    fun silenceAndSmallBackgroundPacketsDoNotTriggerRecovery() {
        repeat(90) { tick ->
            assertNull(policy.sample(2_000L * tick, if (tick < 60) 0 else 24, 0))
        }
    }

    @Test
    fun aBriefLossOrAnIdleTickCannotAccumulateAcrossBursts() {
        assertNull(policy.sample(2_000, 512, 0))
        assertNull(policy.sample(4_000, 512, 1))
        assertNull(policy.sample(6_000, 512, 0))
        assertNull(policy.sample(8_000, 0, 0))
        assertNull(policy.sample(10_000, 512, 0))
    }

    @Test
    fun delayedSamplesAfterSleepCannotConfirmAnOldStall() {
        assertNull(policy.sample(2_000, 512, 0))
        assertNull(policy.sample(90_000, 512, 0))
        assertNotNull(policy.sample(92_000, 512, 0))
    }

    @Test
    fun trafficRecoveryOrSilenceInvalidatesAnInFlightFailure() {
        for (down in listOf(0L, 1L)) {
            val detector = TunnelStallPolicy()
            detector.sample(2_000, 512, 0)
            val signal = checkNotNull(detector.sample(4_000, 512, 0))
            detector.sample(6_000, 0, down)
            assertFalse(signal.current)
        }
    }

    @Test
    fun continuousUploadIsRateLimitedButCanBeRechecked() {
        val checks = (1..17).mapNotNull { tick -> policy.sample(tick * 2_000L, 100_000, 0) }
        assertEquals(2, checks.size)
        assertFalse(checks.first().current)
        assertTrue(checks.last().current)
    }

    @Test
    fun probesOwnReplyCannotCauseRepeatedChecksDuringAnUpload() {
        policy.sample(2_000, 100_000, 0)
        val signal = checkNotNull(policy.sample(4_000, 100_000, 0))
        assertNull(policy.sample(6_000, 100_000, 256))
        assertFalse(signal.current)
        assertNull(policy.sample(8_000, 100_000, 0))
        assertNull(policy.sample(10_000, 100_000, 0))
    }
}

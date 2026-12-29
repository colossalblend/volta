package com.ars3nb.volta.core.vpn

/** One writer: the existing two-second traffic sampler. A check may finish on another thread. */
internal class TunnelStallPolicy {
    inner class Signal {
        val current: Boolean get() = active === this
    }

    @Volatile private var active: Signal? = null
    private var lastSample = 0L
    private var consecutive = 0
    private var nextCheck = 0L

    fun sample(nowMs: Long, up: Long, down: Long): Signal? {
        if (nowMs - lastSample !in 1L..5_000L) reset()
        lastSample = nowMs
        // Isolated keepalives, a quiet phone and a burst followed by a reply aren't a stall.
        if (up < 64) {
            reset()
            return null
        }
        if (down > 0) {
            // A probe's own reply appears in these counters too. Keep the upload cooldown.
            active = null
            consecutive = 0
            return null
        }
        if (++consecutive < 2 || nowMs < nextCheck) return null
        // A legitimate one-way upload should not generate a pair of HTTPS calls every tick.
        nextCheck = nowMs + 30_000
        return Signal().also { active = it }
    }

    fun reset() {
        active = null
        consecutive = 0
        nextCheck = 0L
    }
}

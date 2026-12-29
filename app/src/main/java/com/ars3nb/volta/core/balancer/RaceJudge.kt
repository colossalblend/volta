package com.ars3nb.volta.core.balancer

/**
 * Referee of the connect-time race between a few ranked contenders (rank 0 is the one
 * the record likes best: the node that worked here last, then the fastest measured).
 *
 * Compare successful samples within [graceMs] of the first reply. Rank breaks ties.
 *
 * Fed with events and asked for a verdict; it never reads a clock, so it can be tested.
 */
class RaceJudge(private val size: Int, private val graceMs: Long) {

    private val resolved = BooleanArray(size)
    private val answered = BooleanArray(size)
    private val latency = LongArray(size) { -1 }
    private var firstAnswerAt = -1L

    /** Contender [rank] answered ([ok]) or gave up, at [at] ms since the start. */
    fun record(rank: Int, ok: Boolean, latencyMs: Long, at: Long) {
        if (rank !in 0 until size || resolved[rank]) return
        resolved[rank] = true
        if (ok && latencyMs >= 0) {
            answered[rank] = true
            latency[rank] = latencyMs
            if (firstAnswerAt < 0) firstAnswerAt = at
        }
    }

    fun leader(): Int? = (0 until size).filter { answered[it] }.minByOrNull { latency[it] }

    fun latencyOf(rank: Int): Long = latency.getOrElse(rank) { -1 }

    val answers: Int get() = answered.count { it }

    /** Whether the race is decided at [now]: no point in waiting any longer. */
    fun decided(now: Long): Boolean {
        if (resolved.all { it }) return true
        return firstAnswerAt >= 0 && now - firstAnswerAt >= graceMs
    }

    /** How long to wait for the next event at [now] before deciding anyway; null: no limit. */
    fun waitLimit(now: Long): Long? =
        if (firstAnswerAt < 0) null else (firstAnswerAt + graceMs - now).coerceAtLeast(0)
}

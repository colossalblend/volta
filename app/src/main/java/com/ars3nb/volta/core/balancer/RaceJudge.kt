package com.ars3nb.volta.core.balancer

/**
 * Referee of the connect-time race between a few ranked contenders (rank 0 is the one
 * the record likes best: the node that worked here last, then the fastest measured).
 *
 * The first answer does not win outright: a better-ranked contender that answers within
 * [graceMs] of it still takes the race, since a handshake a few dozen ms slower says
 * nothing against a node with a good record. A confirmed round trip through a candidate
 * beats every handshake. Only [confirmationRanks] can still deliver such a result, so
 * a race of plain handshakes keeps its original early exit.
 *
 * Fed with events and asked for a verdict; it never reads a clock, so it can be tested.
 */
class RaceJudge(
    private val size: Int,
    private val graceMs: Long,
    private val confirmationRanks: Set<Int> = emptySet()
) {

    private val resolved = BooleanArray(size)
    private val answered = BooleanArray(size)
    private val verified = BooleanArray(size)
    private val latency = LongArray(size) { -1 }
    private var firstAnswerAt = -1L

    /** Contender [rank] answered ([ok]) or gave up, at [at] ms since the start. */
    fun record(rank: Int, ok: Boolean, latencyMs: Long, at: Long, confirmed: Boolean = false) {
        if (rank !in 0 until size || resolved[rank]) return
        if (firstAnswerAt >= 0 && at - firstAnswerAt >= graceMs) return
        resolved[rank] = true
        if (ok && latencyMs >= 0) {
            answered[rank] = true
            verified[rank] = confirmed
            latency[rank] = latencyMs
            if (firstAnswerAt < 0) firstAnswerAt = at
        }
    }

    /** Best rank within the strongest evidence available. */
    fun leader(): Int? = verified.indices.firstOrNull { verified[it] }
        ?: answered.indices.firstOrNull { answered[it] }

    fun latencyOf(rank: Int): Long = latency.getOrElse(rank) { -1 }

    val answers: Int get() = answered.count { it }

    /** Whether the race is decided at [now]: no point in waiting any longer. */
    fun decided(now: Long): Boolean {
        if (resolved.all { it }) return true
        val lead = leader() ?: return false
        if (now - firstAnswerAt >= graceMs) return true
        return resolved.indices.none { rank ->
            !resolved[rank] && if (verified[lead]) {
                rank < lead && rank in confirmationRanks
            } else {
                rank < lead || rank in confirmationRanks
            }
        }
    }

    /** How long to wait for the next event at [now] before deciding anyway; null: no limit. */
    fun waitLimit(now: Long): Long? =
        if (firstAnswerAt < 0) null else (firstAnswerAt + graceMs - now).coerceAtLeast(0)
}

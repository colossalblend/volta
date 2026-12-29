package com.ars3nb.volta.ui

import com.ars3nb.volta.core.link.VoltaLinks
import com.ars3nb.volta.data.model.ConnectMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoltaViewModelRepickTest {
    private val mode = ConnectMode.AUTO_HOME_LTE

    @Test
    fun tenTapsGiveImmediateFeedbackAndOneFreshPick(): Unit = runBlocking {
        val events = mutableListOf<String>()
        val gate = CompletableDeferred<Unit>()
        val work = ConnectWork(this) { throw it }
        fun tap() = work.select(mode, { 1L }, { gate.await(); mode }, { events += "save" },
            { events += "forget" }, { events += "pick" })
        tap()
        assertEquals(ConnectPhase.RECHECKING, work.phase.value)
        yield()
        repeat(9) { tap() }
        gate.complete(Unit)
        yield()
        assertEquals(listOf("forget", "pick"), events)
        assertEquals(ConnectPhase.IDLE, work.phase.value)
    }

    @Test
    fun cancellationDuringWriteAndLateCleanupCannotOverrideTheNextRequest(): Unit = runBlocking {
        val work = ConnectWork(this) { throw it }
        val gate = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        work.select(mode, { 1L }, { ConnectMode.MANUAL }, { gate.await() },
            { events += "forget" }, { events += "pick" })
        yield()
        work.cancel()
        assertEquals(ConnectPhase.IDLE, work.phase.value)
        work.start { gate.await() }
        yield()
        assertEquals(ConnectPhase.PREPARING, work.phase.value)
        gate.complete(Unit)
        yield()
        assertTrue(events.isEmpty())
    }

    @Test
    fun stoppedTunnelIsNotRaisedByALateSelection(): Unit = runBlocking {
        val work = ConnectWork(this) { throw it }
        var session: Long? = 1L
        work.select(mode, { session }, { ConnectMode.AUTO_HOME }, { session = null },
            { error("stale invalidation") }, { error("late connect") })
        yield()
        assertEquals(ConnectPhase.IDLE, work.phase.value)
    }

    @Test
    fun aNewGroupCancelsTheOldPickAndDoesNotReuseItsCleanup(): Unit = runBlocking {
        val work = ConnectWork(this) { throw it }
        val events = mutableListOf<String>()
        val gate = CompletableDeferred<Unit>()
        work.select(mode, { 3L }, { mode }, {}, { events += "forget" }, {
            gate.await()
            events += "old"
        })
        yield()
        work.select(ConnectMode.AUTO_LTE, { 3L }, { mode }, { events += it.name },
            { error("not a repeat") }, { gate.await(); events += "new" })
        yield()
        assertEquals(ConnectPhase.RECHECKING, work.phase.value)
        gate.complete(Unit)
        yield()
        assertEquals(listOf("forget", "AUTO_LTE", "new"), events)
        assertEquals(ConnectPhase.IDLE, work.phase.value)
    }

    @Test
    fun disconnectedModeTapOnlyStoresThePreference(): Unit = runBlocking {
        val work = ConnectWork(this) { throw it }
        var stored = ConnectMode.MANUAL
        work.select(mode, { null }, { stored }, { stored = it },
            { error("offline invalidation") }, { error("unexpected connect") })
        assertEquals(ConnectPhase.IDLE, work.phase.value)
        yield()
        assertEquals(mode, stored)
    }

    @Test
    fun sameModeLinkKeepsAnExistingTunnel(): Unit = runBlocking {
        val action = VoltaLinks.parse("volta://connect?mode=home+lte") as VoltaLinks.Connect
        val work = ConnectWork(this) { throw it }
        work.select(requireNotNull(action.mode), { 1L }, { mode }, { error("duplicate write") },
            { error("link invalidated the cache") }, { error("link restarted the tunnel") }, link = true)
        yield()
        assertEquals(ConnectPhase.IDLE, work.phase.value)
    }
}

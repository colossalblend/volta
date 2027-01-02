package com.ars3nb.volta.worker

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.ars3nb.volta.core.balancer.GuardPolicy
import com.ars3nb.volta.core.vpn.DeviceState
import com.ars3nb.volta.core.vpn.ScreenState
import com.ars3nb.volta.core.vpn.VoltaVpnService
import com.ars3nb.volta.data.model.VpnConnectionState
import com.ars3nb.volta.data.repository.VoltaRepository
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

// connectedSince is an identity only: wall-clock changes must not affect deadlines.
internal data class GuardExit(val id: Long, val connectedSince: Long)

internal suspend fun Flow<Pair<GuardExit?, Boolean>>.watchGuard(
    now: () -> Long,
    watch: suspend (GuardExit, GuardPolicy.Schedule) -> Unit
) {
    var previous: GuardExit? = null
    var schedule: GuardPolicy.Schedule? = null
    distinctUntilChanged().collectLatest { (exit, screenOn) ->
        if (previous != exit) {
            previous = exit
            schedule = exit?.let { GuardPolicy.Schedule(now()) }
        }
        val timer = schedule ?: return@collectLatest
        if (!screenOn) timer.pause() else if (exit != null) watch(exit, timer)
    }
}

/** Rare maintenance only. Route events use onNetworkChanged; stalls belong to the service. */
class ConnectionGuard(
    private val scope: CoroutineScope,
    private val repository: VoltaRepository
) {
    private val started = AtomicBoolean(false)

    fun start(context: Context) {
        if (!started.compareAndSet(false, true)) return
        val app = context.applicationContext
        ScreenState.start(app)
        scope.launch {
            val exit = combine(
                repository.vpnState, repository.liveServerId, repository.connectedSince,
                repository.autoPicking, repository.switching
            ) { state, id, since, picking, switching ->
                if (state == VpnConnectionState.CONNECTED && id > 0 && since > 0 && !picking && switching == null)
                    GuardExit(id, since) else null
            }
            val sessions = combine(exit, ScreenState.on) { live, on -> live to on }
            launch {
                sessions.distinctUntilChanged().collectLatest { (live, on) ->
                    if (live != null && !on) watchSleeping(app, live)
                }
            }
            sessions.watchGuard(SystemClock::elapsedRealtime) { live, schedule -> watch(app, live, schedule) }
        }
    }

    // No wake lock or alarm. A screen/session change cancels the timer and its in-flight check.
    private suspend fun watchSleeping(app: Context, exit: GuardExit) {
        while (current(exit, false)) {
            val power = DeviceState.power(app)
            delay(GuardPolicy.screenOffInterval(power.batteryLow || power.powerSave || repository.batterySaver.first(), power.charging))
            if (!current(exit, false) || DeviceState.underlying(app) != DeviceState.Underlying.OK) continue
            val traffic = repository.traffic.value
            if (GuardPolicy.defer(VoltaVpnService.tunnelCheckInProgress, traffic.uplinkSpeed, traffic.downlinkSpeed)) continue
            coroutineScope {
                launch {
                    try {
                        if (current(exit, false)) repository.guardCheck(full = false)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w("ConnectionGuard", "Screen-off check skipped: ${e.javaClass.simpleName}")
                    }
                }
            }
        }
    }

    private fun current(exit: GuardExit, screenOn: Boolean = true) = ScreenState.on.value == screenOn && repository.isConnected() &&
        repository.liveServerId.value == exit.id && repository.connectedSince.value == exit.connectedSince &&
        !repository.autoPicking.value && repository.switching.value == null

    private suspend fun watch(app: Context, exit: GuardExit, schedule: GuardPolicy.Schedule) {
        while (current(exit)) {
            currentCoroutineContext().ensureActive()
            val power = DeviceState.power(app)
            val interval = GuardPolicy.interval(power.powerSave, power.batteryLow, power.charging)
            val wait = schedule.waitMs(SystemClock.elapsedRealtime(), interval)
            if (wait > 0) {
                delay(wait)
                continue // re-read power and session after sleeping
            }
            if (DeviceState.underlying(app) != DeviceState.Underlying.OK) {
                schedule.offline(SystemClock.elapsedRealtime())
                continue
            }

            var full = false
            // A route change may cancel just the repository operation. Keep the timer alive;
            // cancelling this screen/session still cancels and joins its child.
            coroutineScope {
                launch {
                    try {
                        val compare = GuardPolicy.fullAllowed(power.batteryLow || power.powerSave, power.charging) &&
                            schedule.fullDue(SystemClock.elapsedRealtime(), repository.batterySaver.first()) &&
                            (repository.autoRecheck.first() || repository.gaming.first())
                        val traffic = repository.traffic.value
                        currentCoroutineContext().ensureActive()
                        val defer = GuardPolicy.defer(
                            VoltaVpnService.tunnelCheckInProgress, traffic.uplinkSpeed, traffic.downlinkSpeed
                        )
                        if (defer || !current(exit)) return@launch
                        // Rate-limit even a check interrupted by another screen-off broadcast.
                        schedule.checked(SystemClock.elapsedRealtime(), full = false)
                        repository.guardCheck(full = compare)
                        full = compare
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w("ConnectionGuard", "Background check skipped: ${e.javaClass.simpleName}")
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            if (current(exit)) schedule.checked(SystemClock.elapsedRealtime(), full)
        }
    }
}

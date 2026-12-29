package com.ars3nb.volta.core.gemini

import com.ars3nb.volta.core.server.ServerClassifier
import com.ars3nb.volta.data.model.ConnectMode
import com.ars3nb.volta.data.model.ServerEntity
import com.ars3nb.volta.data.model.VpnConnectionState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Issued by the connection owner only on a usable network. Revoke before any transition. */
data class GeminiAccess(
    val networkGeneration: Long,
    val attemptId: Long,
    val mode: ConnectMode,
    val subscriptionId: Long?,
    val configurationGeneration: Long,
    val vpnState: VpnConnectionState,
    val serverId: Long? = null,
    val checkPort: Int? = null,
    val directAllowed: Boolean = false
) {
    internal val valid: Boolean get() = networkGeneration >= 0 && attemptId >= 0 && configurationGeneration >= 0 &&
        when (vpnState) {
            VpnConnectionState.DISCONNECTED -> serverId == null && checkPort == null
            VpnConnectionState.CONNECTED -> (serverId ?: 0) > 0 && (checkPort ?: 0) in 1..65535
            else -> false
        }

    val canCompare: Boolean get() = valid && vpnState == VpnConnectionState.DISCONNECTED && directAllowed
}

/** One explicit check or one settled exit, never a queue of checks from the server list. */
internal class GeminiSession(
    private val scope: CoroutineScope,
    private val serverById: suspend (Long) -> ServerEntity?,
    private val permitted: (GeminiAccess) -> Boolean,
    private val request: suspend (ServerEntity?, GeminiAccess, () -> Unit) -> GeminiResult,
    private val save: suspend (Map<Long, GeminiResult>) -> Unit,
    private val elapsed: () -> Long
) {
    private val current = MutableStateFlow<GeminiAccess?>(null)
    val access = current.asStateFlow()
    private val verdicts = MutableStateFlow<Map<Long, GeminiResult>>(emptyMap())
    val results = verdicts.asStateFlow()
    private val direct = MutableStateFlow<GeminiResult?>(null)
    val directResult = direct.asStateFlow()
    private val busy = MutableStateFlow<Set<Long>>(emptySet())
    val running = busy.asStateFlow()
    private val writes = Mutex()
    private val expirations = mutableMapOf<Long, Job>()
    private var active: Job? = null

    @Synchronized fun restore(history: Map<Long, GeminiResult>) {
        verdicts.value = history.mapValues { it.value.stale() } + verdicts.value
    }

    @Synchronized fun pretend(results: Map<Long, GeminiResult>) { verdicts.value = results }

    @Synchronized fun forget(keep: Set<Long>) {
        if (busy.value.any { it != DIRECT && it !in keep }) active?.cancel()
        val remaining = verdicts.value.filterKeys { it in keep }
        if (remaining.size == verdicts.value.size) return
        verdicts.value = remaining
        scope.launch { writes.withLock { save(verdicts.value) } }
    }

    @Synchronized fun updateAccess(next: GeminiAccess?) {
        val valid = next?.takeIf { it.valid }
        if (valid == current.value) return
        val previous = active
        active = null
        expirations.values.forEach { it.cancel() }
        expirations.clear()
        busy.value = emptySet()
        direct.value = null
        verdicts.value = verdicts.value.mapValues { it.value.stale() }
        // A -> null -> A must invalidate a dialog or request holding the first A.
        current.value = valid?.copy()
        previous?.cancel()
    }

    fun check(serverId: Long) {
        val snapshot = current.value ?: return
        if (serverId > 0 && (snapshot.serverId == null || snapshot.serverId == serverId)) start(serverId, snapshot)
    }

    fun checkDirect(confirmed: GeminiAccess) {
        if (confirmed.canCompare) start(DIRECT, confirmed)
    }

    suspend fun follow(connectedWithCheck: Flow<Long>) {
        combine(access, connectedWithCheck) { snapshot, id -> snapshot?.takeIf { it.serverId == id } }
            .distinctUntilChanged().collectLatest { snapshot ->
                val id = snapshot?.serverId ?: return@collectLatest
                delay(2_500)
                val known = results.value[id]
                if (known?.path == GeminiPath.TUNNEL && known.isFresh(elapsed(), GeminiChecks.AUTO_FRESH_MS))
                    return@collectLatest
                val job = start(id, snapshot, automatic = true) ?: return@collectLatest
                try { job.join() } finally { job.cancel() }
            }
    }

    private fun start(id: Long, snapshot: GeminiAccess, automatic: Boolean = false): Job? {
        val job = synchronized(this) {
            if (active != null || current.value !== snapshot) return null
            val task = scope.launch(start = CoroutineStart.LAZY) { run(id, snapshot, automatic) }
            active = task
            busy.value = setOf(id)
            task.invokeOnCompletion {
                synchronized(this) {
                    if (active === task) {
                        active = null
                        busy.value = emptySet()
                    }
                }
            }
            task
        }
        job.start()
        return job
    }

    private suspend fun run(id: Long, snapshot: GeminiAccess, automatic: Boolean) {
        val context = currentCoroutineContext()
        fun guard() {
            context.ensureActive()
            if (snapshot !== current.value || !permitted(snapshot)) throw CancellationException("Gemini route changed")
        }
        guard()
        val server = if (id == DIRECT) null else (serverById(id)?.takeIf { it.id == id } ?: return)
        guard()
        if (automatic && (server == null || !ServerClassifier.isAutoCandidate(server))) return
        val path = when {
            id == DIRECT -> GeminiPath.DIRECT
            snapshot.serverId == id -> GeminiPath.TUNNEL
            else -> GeminiPath.OWN_CORE
        }
        var result = request(server, snapshot, ::guard)
        guard()
        if (automatic && (result.reason == GeminiReason.TIMEOUT || result.reason == GeminiReason.NETWORK)) {
            delay(3_000)
            guard()
            if (serverById(id)?.configuration() != server?.configuration()) return
            guard()
            result = request(server, snapshot, ::guard)
            guard()
        }
        val found = result.copy(path = path)
        writes.withLock {
            guard()
            if (server != null && serverById(id)?.configuration() != server.configuration()) return
            guard()
            if (!found.isFresh(elapsed(), GeminiChecks.AUTO_FRESH_MS)) return
            synchronized(this) {
                context.ensureActive()
                if (current.value !== snapshot) return
                if (id == DIRECT) direct.value = found else verdicts.value += id to found
                expire(id, found)
            }
            if (id != DIRECT) {
                guard()
                save(verdicts.value)
            }
        }
    }

    private fun expire(id: Long, found: GeminiResult) {
        expirations.remove(id)?.cancel()
        expirations[id] = scope.launch {
            delay(GeminiChecks.AUTO_FRESH_MS - (elapsed() - checkNotNull(found.measuredAtMs)))
            synchronized(this@GeminiSession) {
                if (expirations[id] !== coroutineContext[Job]) return@synchronized
                expirations.remove(id)
                if (id == DIRECT && direct.value === found) direct.value = null
                if (verdicts.value[id] === found) verdicts.value += id to found.stale()
            }
        }
    }

    private fun ServerEntity.configuration() = copy(latencyMs = -1, ewmaMs = -1, failStreak = 0,
        lastPingAt = 0, isFavorite = false, isSelected = false, sortOrder = 0)

    companion object { const val DIRECT = 0L }
}

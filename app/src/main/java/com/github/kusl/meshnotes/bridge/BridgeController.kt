package com.github.kusl.meshnotes.bridge

import android.database.SQLException
import android.os.SystemClock
import com.github.kusl.meshnotes.core.BridgeBackoff
import com.github.kusl.meshnotes.core.BridgeException
import com.github.kusl.meshnotes.core.BridgeProblem
import com.github.kusl.meshnotes.core.Logger
import com.github.kusl.meshnotes.data.BridgeLedger
import com.github.kusl.meshnotes.data.Settings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

data class BridgeState(
    val syncing: Boolean = false,
    val online: Boolean = true,
    val address: String? = null,
    val source: BridgeSource? = null,
    val lastSyncMs: Long? = null,
    val problem: BridgeProblem? = null,
    val retryAtMs: Long? = null,
    val received: Int = 0,
    val sent: Int = 0,
    val rejected: Int = 0,
    val waiting: Long = 0,
)

class BridgeController(
    private val ledger: BridgeLedger,
    private val settings: StateFlow<Settings>,
    private val changes: StateFlow<Long>,
    private val open: suspend (custom: String, lookAgain: Boolean) -> BridgeServer,
    private val sync: suspend (BridgeServer) -> BridgeOutcome,
    private val isOnline: () -> Boolean,
    private val scheduleJob: () -> Unit,
    private val scope: CoroutineScope,
    private val timing: Timing = Timing(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val uptime: () -> Long = SystemClock::elapsedRealtime,
) {
    data class Timing(
        val settleMs: Long = 3_000,
        val newRecordsGapMs: Long = 10_000,
        val gapMs: Long = 60_000,
        val visiblePeriodMs: Long = 5 * 60_000L,
        val relayPeriodMs: Long = 15 * 60_000L,
        val jobMs: Long = 4 * 60_000L,
    )

    private enum class Want { NOTHING, SYNC, NEW_RECORDS, NOW, LOOK_AGAIN }

    private val log = Logger("Bridge")
    private val _state = MutableStateFlow(BridgeState())
    private val _synced = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
    private val want = MutableStateFlow(Want.NOTHING)
    private val runs = MutableStateFlow(0L)
    private val wake = Channel<Unit>(Channel.CONFLATED)

    @Volatile private var visible = false
    @Volatile private var relaying = false
    @Volatile private var lastRunAt: Long? = null
    @Volatile private var notBefore = 0L
    @Volatile private var pausedUntil = 0L
    @Volatile private var failures = 0

    val state: StateFlow<BridgeState> = _state.asStateFlow()
    val synced: SharedFlow<Unit> = _synced.asSharedFlow()

    fun setVisible(isVisible: Boolean) {
        visible = isVisible
        if (isVisible) {
            ask(Want.SYNC)
        } else {
            scope.launch {
                val waiting = if (settings.value.bridgeOn) countWaiting() else 0
                if (waiting > 0) {
                    log.i { "$waiting records still wait to be sent; the system finishes that once there is a network" }
                    scheduleJob()
                }
            }
        }
    }

    fun setRelaying(isRelaying: Boolean) {
        relaying = isRelaying
        wake.trySend(Unit)
    }

    fun networkReturned() {
        if (uptime() >= pausedUntil) notBefore = 0
        ask(if (failures > 0) Want.NEW_RECORDS else Want.SYNC)
    }

    fun syncNow() = ask(Want.NOW)

    fun findServer() = ask(Want.LOOK_AGAIN)

    @OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
    fun start() {
        scope.launch {
            val last = ledger.get(BridgeLedger.LAST_SYNC)?.toLongOrNull()
            _state.update { it.copy(lastSyncMs = it.lastSyncMs ?: last) }
        }
        scope.launch {
            settings.map { it.bridgeOn to it.bridgeCustomUrl }.distinctUntilChanged().collectLatest { (on, custom) ->
                failures = 0
                notBefore = 0
                pausedUntil = 0
                lastRunAt = null
                val source = if (custom.isBlank()) BridgeSource.DISCOVERED else BridgeSource.CUSTOM
                val address = custom.ifBlank { ledger.get(BridgeLedger.ADDRESS) }
                _state.update { it.copy(syncing = false, problem = null, retryAtMs = null, address = address, source = source) }
                if (on) {
                    log.i { "Bridge on, ${if (custom.isBlank()) "server found through GitHub" else "server $custom"}" }
                    want.value = Want.SYNC
                    keepSyncing(custom)
                }
            }
        }
        scope.launch {
            changes.debounce(timing.settleMs).collect {
                if (countWaiting() > 0 && settings.value.bridgeOn) ask(Want.NEW_RECORDS)
            }
        }
    }

    suspend fun finishSending(): Boolean {
        if (ledger.unsentCount() == 0L) return true
        withTimeoutOrNull(timing.jobMs) {
            settings.first { it.bridgeOn }
            if (uptime() < notBefore) return@withTimeoutOrNull
            val before = runs.value
            ask(Want.NEW_RECORDS)
            combine(settings, runs) { s, n -> !s.bridgeOn || n != before }.first { it }
        }
        return ledger.unsentCount() == 0L
    }

    private suspend fun countWaiting(): Long = try {
        ledger.unsentCount().also { waiting -> _state.update { it.copy(waiting = waiting) } }
    } catch (e: SQLException) {
        log.w(e) { "Counting unsent records failed" }
        0
    }

    private fun ask(wanted: Want) {
        want.update { maxOf(it, wanted) }
        wake.trySend(Unit)
    }

    private suspend fun keepSyncing(custom: String) {
        while (true) {
            val wait = dueAt(want.value) - uptime()
            when {
                wait > 0 -> withTimeoutOrNull(wait) { wake.receive() }
                !isOnline() -> {
                    if (_state.value.online) log.i { "No network; syncing when it returns" }
                    _state.update { it.copy(online = false) }
                    withTimeoutOrNull(timing.gapMs) { wake.receive() }
                }
                else -> {
                    val wanted = want.value
                    want.value = Want.NOTHING
                    run(custom, wanted)
                }
            }
        }
    }

    private fun dueAt(wanted: Want): Long {
        val last = lastRunAt
        val period = if (visible) timing.visiblePeriodMs else timing.relayPeriodMs
        val gap = when (wanted) {
            Want.NOW, Want.LOOK_AGAIN -> return pausedUntil
            Want.NEW_RECORDS -> timing.newRecordsGapMs
            Want.SYNC -> timing.gapMs
            Want.NOTHING -> if (visible || relaying) period else return Long.MAX_VALUE
        }
        return maxOf(notBefore, if (last == null) 0 else last + gap)
    }

    private suspend fun run(custom: String, wanted: Want) {
        val started = uptime()
        lastRunAt = started
        log.i { "Sync starts ($wanted)" }
        _state.update { it.copy(syncing = true, online = true) }
        try {
            val server = open(custom, wanted == Want.LOOK_AGAIN)
            _state.update { it.copy(address = server.address, source = server.source) }
            val outcome = sync(server)
            val now = clock()
            ledger.put(BridgeLedger.LAST_SYNC to now.toString())
            failures = 0
            notBefore = 0
            pausedUntil = 0
            _state.update {
                it.copy(
                    lastSyncMs = now,
                    problem = null,
                    retryAtMs = null,
                    received = it.received + outcome.received.added,
                    sent = it.sent + outcome.sent,
                    rejected = it.rejected + outcome.received.rejected,
                )
            }
            if (!outcome.complete) want.update { maxOf(it, Want.NEW_RECORDS) }
            if (outcome.received.added > 0 || outcome.sent > 0) _synced.tryEmit(Unit)
            log.i { "Sync done in ${uptime() - started} ms" }
        } catch (e: CancellationException) {
            log.i { "Sync stopped after ${uptime() - started} ms" }
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            failed(e, uptime() - started)
        } finally {
            lastRunAt = uptime()
            _state.update { it.copy(syncing = false) }
            runs.update { it + 1 }
        }
        countWaiting()
    }

    private fun failed(e: Exception, tookMs: Long) {
        failures++
        val retryAfter = (e as? BridgeException)?.retryAfterMs
        val wait = BridgeBackoff.delayMs(failures, retryAfter)
        notBefore = uptime() + wait
        pausedUntil = if (retryAfter == null) 0 else uptime() + retryAfter
        log.w(e) { "Sync failed after $tookMs ms (failure $failures in a row); next try in ${wait / 1_000} s" }
        _state.update { it.copy(problem = (e as? BridgeException)?.problem ?: BridgeProblem.FAILED, retryAtMs = clock() + wait) }
    }
}

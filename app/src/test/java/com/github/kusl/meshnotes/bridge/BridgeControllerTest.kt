package com.github.kusl.meshnotes.bridge

import android.app.Application
import com.github.kusl.meshnotes.core.BridgeClient
import com.github.kusl.meshnotes.core.BridgeException
import com.github.kusl.meshnotes.core.BridgeInfo
import com.github.kusl.meshnotes.core.BridgeProblem
import com.github.kusl.meshnotes.core.Fixtures
import com.github.kusl.meshnotes.core.Fixtures.alice
import com.github.kusl.meshnotes.core.Records
import com.github.kusl.meshnotes.data.BridgeLedger
import com.github.kusl.meshnotes.data.IngestResult
import com.github.kusl.meshnotes.data.NoteStore
import com.github.kusl.meshnotes.data.Origin
import com.github.kusl.meshnotes.data.Settings
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class BridgeControllerTest {
    private val on = Settings(bridgeEnabled = true, bridgeConsent = true)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val settings = MutableStateFlow(Settings())
    private val opened = CopyOnWriteArrayList<Pair<String, Boolean>>()
    private val runs = AtomicInteger()
    private val jobs = AtomicInteger()
    private val skipped = AtomicLong()
    @Volatile private var online = true
    @Volatile private var work: suspend () -> BridgeOutcome = { BridgeOutcome() }
    private lateinit var store: NoteStore
    private lateinit var ledger: BridgeLedger
    private lateinit var controller: BridgeController

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        app.deleteDatabase("controller.db")
        store = NoteStore(app, "controller.db")
        ledger = BridgeLedger(store)
        controller = BridgeController(
            ledger = ledger,
            settings = settings,
            changes = store.changes,
            open = { custom, again ->
                opened += custom to again
                BridgeServer(BridgeClient(URI(custom.ifBlank { "https://found.example" })) { error("unused") }, BridgeInfo("p", 1), if (custom.isBlank()) BridgeSource.DISCOVERED else BridgeSource.CUSTOM)
            },
            sync = {
                runs.incrementAndGet()
                work()
            },
            isOnline = { online },
            scheduleJob = { jobs.incrementAndGet() },
            scope = scope,
            timing = BridgeController.Timing(settleMs = 20, newRecordsGapMs = 1),
            uptime = { System.nanoTime() / 1_000_000 + skipped.get() },
        )
    }

    @After
    fun tearDown() {
        runBlocking { scope.coroutineContext[kotlinx.coroutines.Job]!!.let { it.cancel(); it.join() } }
        store.close()
    }

    private suspend fun eventually(what: String, condition: (BridgeState) -> Boolean) = try {
        withTimeout(5_000) { while (!condition(controller.state.value)) delay(5) }
    } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
        throw AssertionError("$what never happened: ${controller.state.value}, $runs runs", e)
    }

    private suspend fun write(second: Long) = store.insert(listOf(Records.signNote(alice, Fixtures.id(second), Fixtures.bareBody("n"))), Origin.WRITTEN_HERE)

    private suspend fun sendEverything(): BridgeOutcome {
        val keys = ledger.unsent(null, 100)
        ledger.recordsSent(keys)
        return BridgeOutcome(sent = keys.size)
    }

    @Test
    fun `nothing happens until the bridge is on and the notice accepted`() = runBlocking<Unit> {
        controller.start()
        controller.setVisible(true)
        write(1)
        controller.syncNow()
        settings.value = Settings(bridgeEnabled = true)
        delay(200)
        assertEquals(0, runs.get() + opened.size)
        controller.setVisible(false)
        delay(100)
        assertEquals(0, jobs.get())
        settings.value = on
        eventually("the first sync") { it.lastSyncMs != null }
        assertEquals("" to false, opened.first())
    }

    @Test
    fun `it syncs when turned on and shortly after a note is written`() = runBlocking<Unit> {
        work = { sendEverything() }
        settings.value = on
        controller.start()
        eventually("the first sync") { it.lastSyncMs != null && !it.syncing }
        assertEquals("https://found.example" to BridgeSource.DISCOVERED, controller.state.value.let { it.address to it.source })
        write(1)
        eventually("the note leaving") { it.sent == 1 && it.waiting == 0L }
        val before = runs.get()
        delay(300)
        assertEquals(before, runs.get())
        assertEquals(controller.state.value.lastSyncMs.toString(), ledger.get(BridgeLedger.LAST_SYNC))
    }

    @Test
    fun `a failure is quiet, backs off, and yields to a tap or a returning network`() = runBlocking<Unit> {
        work = { throw BridgeException(BridgeProblem.AWAY, "gone") }
        settings.value = on
        controller.start()
        controller.setVisible(true)
        eventually("the failure") { it.problem == BridgeProblem.AWAY && !it.syncing }
        assertTrue(controller.state.value.retryAtMs!! > System.currentTimeMillis() + 50_000)
        controller.setVisible(true)
        write(1)
        delay(200)
        assertEquals(1, runs.get())
        controller.syncNow()
        eventually("the tap") { runs.get() == 2 }
        work = { sendEverything() }
        controller.networkReturned()
        eventually("the recovery") { it.problem == null && it.sent == 1 }
        assertNull(controller.state.value.retryAtMs)
    }

    @Test
    fun `a pause the server asked for holds even for a tap`() = runBlocking<Unit> {
        work = { throw BridgeException(BridgeProblem.BUSY, "later", retryAfterMs = 600_000) }
        settings.value = on
        controller.start()
        eventually("the pause") { it.problem == BridgeProblem.BUSY && !it.syncing }
        controller.syncNow()
        controller.networkReturned()
        delay(200)
        assertEquals(1, runs.get())
        work = { BridgeOutcome() }
        skipped.addAndGet(600_001)
        controller.syncNow()
        eventually("the sync after the pause") { it.problem == null && it.lastSyncMs != null }
    }

    @Test
    fun `offline it waits without counting failures`() = runBlocking<Unit> {
        online = false
        settings.value = on
        controller.start()
        eventually("noticing") { !it.online }
        assertEquals(0, opened.size)
        assertNull(controller.state.value.problem)
        online = true
        controller.networkReturned()
        eventually("the sync") { it.online && it.lastSyncMs != null }
    }

    @Test
    fun `turning it off stops a running sync, and another server starts afresh`() = runBlocking<Unit> {
        work = { awaitCancellation() }
        settings.value = on
        controller.start()
        eventually("the start") { it.syncing && runs.get() == 1 }
        settings.value = on.copy(bridgeEnabled = false)
        eventually("the stop") { !it.syncing }
        work = { BridgeOutcome() }
        settings.value = on.copy(bridgeCustomUrl = "https://mine.example")
        eventually("the other server") { it.address == "https://mine.example" && it.source == BridgeSource.CUSTOM && it.lastSyncMs != null }
        assertEquals("https://mine.example" to false, opened.last())
    }

    @Test
    fun `an unfinished sync goes on by itself and looking again is passed on`() = runBlocking<Unit> {
        val parts = AtomicInteger()
        work = { BridgeOutcome(received = IngestResult(1, 0, 1), complete = parts.incrementAndGet() >= 3) }
        settings.value = on
        controller.start()
        eventually("three portions") { it.received == 3 && it.rejected == 3 && !it.syncing }
        controller.findServer()
        eventually("the lookup") { opened.lastOrNull() == "" to true }
    }

    @Test
    fun `leaving the app hands unsent notes to the system, which finishes them`() = runBlocking<Unit> {
        work = { throw BridgeException(BridgeProblem.AWAY, "gone") }
        settings.value = on
        write(1)
        controller.start()
        eventually("the failure") { it.problem != null && !it.syncing }
        controller.setVisible(false)
        withTimeout(10_000) { while (jobs.get() == 0) delay(5) }
        assertFalse(controller.finishSending())
        work = { sendEverything() }
        skipped.addAndGet(3 * 60_000)
        assertTrue(controller.finishSending())
        assertEquals(0L, ledger.unsentCount())
        val before = runs.get()
        assertTrue(controller.finishSending())
        assertEquals(before, runs.get())
    }

    @Test
    fun `unexpected errors are survived like any other`() = runBlocking<Unit> {
        work = { error("surprise") }
        settings.value = on
        controller.start()
        eventually("the failure") { it.problem == BridgeProblem.FAILED && !it.syncing }
        work = { BridgeOutcome() }
        controller.syncNow()
        eventually("the recovery") { it.problem == null && it.lastSyncMs != null }
    }
}

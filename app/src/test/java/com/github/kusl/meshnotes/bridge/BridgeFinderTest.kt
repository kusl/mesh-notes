package com.github.kusl.meshnotes.bridge

import android.app.Application
import com.github.kusl.meshnotes.core.BridgeException
import com.github.kusl.meshnotes.core.BridgeProblem
import com.github.kusl.meshnotes.core.BridgeRequest
import com.github.kusl.meshnotes.core.BridgeTransport
import com.github.kusl.meshnotes.core.Fixtures
import com.github.kusl.meshnotes.core.HttpResult
import com.github.kusl.meshnotes.data.BridgeLedger
import com.github.kusl.meshnotes.data.NoteStore
import java.net.UnknownHostException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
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
class BridgeFinderTest {
    private val hour = 60 * 60_000L
    private val hosts = HashMap<String, BridgeTransport>()
    private val asked = ArrayList<BridgeRequest>()
    private val direct = ArrayList<String>()
    private var github: (BridgeRequest) -> HttpResult = { throw UnknownHostException("api.github.com") }
    private var now = Fixtures.T0
    private lateinit var store: NoteStore
    private lateinit var ledger: BridgeLedger
    private lateinit var finder: BridgeFinder

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        app.deleteDatabase("finder.db")
        store = NoteStore(app, "finder.db")
        ledger = BridgeLedger(store)
        val guarded = BridgeTransport { request ->
            if (request.url.host == "api.github.com") {
                asked += request
                github(request)
            } else {
                (hosts[request.url.host] ?: throw UnknownHostException(request.url.host)).send(request)
            }
        }
        val open = BridgeTransport { request ->
            direct += request.url.toString()
            (hosts[request.url.host] ?: throw UnknownHostException(request.url.host)).send(request)
        }
        finder = BridgeFinder(ledger, guarded, open) { now }
    }

    @After
    fun tearDown() {
        store.close()
    }

    private fun names(homepage: String?, etag: String = "\"1\"") {
        val value = if (homepage == null) "null" else "\"$homepage\""
        github = { request ->
            if (request.headers["If-None-Match"] == etag) HttpResult(304, emptyMap(), ByteArray(0))
            else FakeBridge.json(200, """{"name":"myblazorplayground","homepage":$value}""", mapOf("etag" to etag))
        }
    }

    private suspend fun problem(custom: String = "", again: Boolean = false): BridgeProblem = try {
        finder.open(custom, again)
        throw AssertionError("Expected no server")
    } catch (e: BridgeException) {
        e.problem
    }

    @Test
    fun `the default server is found through GitHub without a token and then remembered for a day`() = runBlocking<Unit> {
        hosts["one.example"] = FakeBridge()
        names("https://one.example/")
        val server = finder.open("", false)
        assertEquals("https://one.example" to BridgeSource.DISCOVERED, server.address to server.source)
        assertEquals("https://api.github.com/repos/kusl/myblazorplayground", asked.single().url.toString())
        assertEquals("application/vnd.github+json", asked.single().accept)
        assertEquals(emptyMap<String, String>(), asked.single().headers)
        now += 23 * hour
        finder.open("", false)
        assertEquals(1, asked.size)
        now += hour
        finder.open("", false)
        assertEquals(2, asked.size)
        assertEquals("\"1\"", asked.last().headers["If-None-Match"])
        assertTrue(direct.isEmpty())
    }

    @Test
    fun `when the tunnel moves, the new address is found right away, but at most hourly`() = runBlocking<Unit> {
        hosts["one.example"] = FakeBridge()
        names("https://one.example")
        finder.open("", false)
        hosts.remove("one.example")
        now += 2 * hour
        assertEquals(BridgeProblem.AWAY, problem())
        assertEquals(2, asked.size)
        hosts["two.example"] = FakeBridge()
        names("https://two.example", etag = "\"2\"")
        now += 10 * 60_000
        assertEquals(BridgeProblem.AWAY, problem())
        assertEquals(2, asked.size)
        now += hour
        assertEquals("https://two.example", finder.open("", false).address)
        assertEquals("https://two.example", ledger.get(BridgeLedger.ADDRESS))
        assertEquals(3, asked.size)
    }

    @Test
    fun `a new address must prove itself, and the old one stays until then`() = runBlocking<Unit> {
        hosts["one.example"] = FakeBridge()
        names("https://one.example")
        finder.open("", false)
        hosts["parked.example"] = BridgeTransport { FakeBridge.html(200) }
        names("https://parked.example", etag = "\"2\"")
        now += 25 * hour
        assertEquals("https://one.example", finder.open("", false).address)
        assertEquals("https://one.example", ledger.get(BridgeLedger.ADDRESS))
        hosts["parked.example"] = FakeBridge()
        hosts.remove("one.example")
        assertEquals("https://parked.example", finder.open("", false).address)
        assertEquals(2, asked.size)
    }

    @Test
    fun `a named server that is still starting is tried again without asking GitHub again`() = runBlocking<Unit> {
        names("https://late.example")
        assertEquals(BridgeProblem.AWAY, problem())
        hosts["late.example"] = FakeBridge()
        assertEquals("https://late.example", finder.open("", false).address)
        assertEquals(1, asked.size)
    }

    @Test
    fun `GitHub being away, refusing or naming nothing useful never loses a working address`() = runBlocking<Unit> {
        hosts["one.example"] = FakeBridge()
        names("https://one.example")
        finder.open("", false)
        val bad = listOf<(BridgeRequest) -> HttpResult>(
            { throw UnknownHostException("api.github.com") },
            { FakeBridge.json(403, """{"message":"API rate limit exceeded"}""") },
            { FakeBridge.html(502) },
            { FakeBridge.html(200) },
            { FakeBridge.json(200, """{"homepage":null}""") },
            { FakeBridge.json(200, """{"homepage":"http://one.example"}""") },
            { FakeBridge.json(200, """{"homepage":"https://me:pw@one.example"}""") },
            { FakeBridge.json(200, """{"homepage":"https://one.example:8443"}""") },
            { HttpResult(301, mapOf("location" to it.url.toString()), ByteArray(0)) },
        )
        for (answer in bad) {
            github = answer
            now += 25 * hour
            assertEquals("https://one.example", finder.open("", false).address)
        }
    }

    @Test
    fun `with no address at all the reason is plain and GitHub isn't pestered`() = runBlocking<Unit> {
        assertEquals(BridgeProblem.NO_ADDRESS, problem())
        assertEquals(1, asked.size)
        assertNull(ledger.get(BridgeLedger.LOOKED_AT))
        names(null)
        assertEquals(BridgeProblem.NO_ADDRESS, problem())
        assertEquals(BridgeProblem.NO_ADDRESS, problem())
        assertEquals(2, asked.size)
        hosts["one.example"] = FakeBridge()
        names("https://one.example", etag = "\"2\"")
        now += 30_000
        assertEquals(BridgeProblem.NO_ADDRESS, problem(again = true))
        now += 30_000
        assertEquals("https://one.example", finder.open("", true).address)
        assertEquals(3, asked.size)
    }

    @Test
    fun `a renamed repository is followed`() = runBlocking<Unit> {
        hosts["one.example"] = FakeBridge()
        github = {
            if (it.url.path == "/repositories/7") FakeBridge.json(200, """{"homepage":"https://one.example"}""")
            else HttpResult(301, mapOf("location" to "https://api.github.com/repositories/7"), ByteArray(0))
        }
        assertEquals("https://one.example", finder.open("", false).address)
    }

    @Test
    fun `a busy server is waited for, not replaced`() = runBlocking<Unit> {
        hosts["one.example"] = FakeBridge()
        names("https://one.example")
        finder.open("", false)
        hosts["one.example"] = BridgeTransport { FakeBridge.html(429, mapOf("retry-after" to "9")) }
        now += 2 * hour
        assertEquals(BridgeProblem.BUSY, problem())
        assertEquals(1, asked.size)
    }

    @Test
    fun `a chosen server wins, GitHub isn't asked and the default stays known`() = runBlocking<Unit> {
        hosts["one.example"] = FakeBridge()
        names("https://one.example")
        finder.open("", false)
        assertEquals(BridgeProblem.AWAY, problem("https://mine.example:8443"))
        hosts["mine.example"] = FakeBridge()
        now += 48 * hour
        val server = finder.open("mine.example:8443", true)
        assertEquals("https://mine.example:8443" to BridgeSource.CUSTOM, server.address to server.source)
        assertEquals("https://mine.example:8443/bridge/v1", direct.last())
        assertEquals(1, asked.size)
        assertEquals("https://one.example", ledger.get(BridgeLedger.ADDRESS))
        assertEquals(BridgeProblem.NO_ADDRESS, problem("http://mine.example"))
    }
}

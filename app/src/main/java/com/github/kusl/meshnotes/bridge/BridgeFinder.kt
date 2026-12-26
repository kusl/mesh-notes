package com.github.kusl.meshnotes.bridge

import com.github.kusl.meshnotes.core.BridgeAddress
import com.github.kusl.meshnotes.core.BridgeClient
import com.github.kusl.meshnotes.core.BridgeException
import com.github.kusl.meshnotes.core.BridgeInfo
import com.github.kusl.meshnotes.core.BridgeProblem
import com.github.kusl.meshnotes.core.BridgeProtocol
import com.github.kusl.meshnotes.core.BridgeRequest
import com.github.kusl.meshnotes.core.BridgeTransport
import com.github.kusl.meshnotes.core.HttpResult
import com.github.kusl.meshnotes.core.Logger
import com.github.kusl.meshnotes.data.BridgeLedger
import java.io.IOException
import java.net.URI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible

enum class BridgeSource { CUSTOM, DISCOVERED }

class BridgeServer(val client: BridgeClient, val info: BridgeInfo, val source: BridgeSource) {
    val address: String get() = client.base.toString()
}

class BridgeFinder(
    private val ledger: BridgeLedger,
    private val guarded: BridgeTransport,
    private val direct: BridgeTransport,
    private val discoveryUrl: String = DISCOVERY_URL,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val log = Logger("BridgeFinder")

    suspend fun open(custom: String, lookAgain: Boolean): BridgeServer {
        if (custom.isNotBlank()) {
            val base = try {
                BridgeAddress.custom(custom)
            } catch (e: IllegalArgumentException) {
                throw BridgeException(BridgeProblem.NO_ADDRESS, "The chosen address can't be used: ${e.message}", cause = e)
            }
            return connect(base, direct, BridgeSource.CUSTOM)
        }
        val known = ledger.get(BridgeLedger.ADDRESS)
        var asked = false

        suspend fun lookOnce(gapMs: Long): Boolean {
            if (asked || !isDue(gapMs)) return false
            asked = true
            return look()
        }

        val looked = lookOnce(if (lookAgain) ASKED_GAP_MS else if (known == null) RETRY_GAP_MS else DAILY_GAP_MS)
        val found = ledger.get(BridgeLedger.FOUND)
        val tried = HashSet<String>()
        var failure: BridgeException? = null

        suspend fun attempt(address: String?): BridgeServer? {
            if (address == null || !tried.add(address)) return null
            return try {
                connect(URI(address), guarded, BridgeSource.DISCOVERED).also {
                    if (address != known) {
                        ledger.put(BridgeLedger.ADDRESS to address)
                        log.i { "The bridge is now at $address (was ${known ?: "unknown"})" }
                    }
                }
            } catch (e: BridgeException) {
                currentCoroutineContext().ensureActive()
                if (e.problem == BridgeProblem.BUSY) throw e
                log.w { "No bridge at $address: ${e.message}" }
                failure = failure ?: e
                null
            }
        }

        for (address in if (looked) listOf(found, known) else listOf(known, found)) attempt(address)?.let { return it }
        if (lookOnce(RETRY_GAP_MS)) attempt(ledger.get(BridgeLedger.FOUND))?.let { return it }
        throw failure ?: BridgeException(BridgeProblem.NO_ADDRESS, "No address is known and GitHub names none")
    }

    private suspend fun connect(base: URI, transport: BridgeTransport, source: BridgeSource): BridgeServer {
        val client = BridgeClient(base, transport)
        val info = runInterruptible(Dispatchers.IO) { client.info() }
        log.d { "$base is ${info.server} with ${info.channels.size} channels" }
        return BridgeServer(client, info, source)
    }

    private suspend fun isDue(gapMs: Long): Boolean {
        val lookedAt = ledger.get(BridgeLedger.LOOKED_AT)?.toLongOrNull() ?: return true
        return clock() - lookedAt !in 0 until gapMs
    }

    private suspend fun look(): Boolean {
        val found = ledger.get(BridgeLedger.FOUND)
        val etag = ledger.get(BridgeLedger.ETAG)
        val response = try {
            runInterruptible(Dispatchers.IO) { ask(etag) }
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            log.w(e) { "Asking GitHub for the bridge's address failed" }
            return false
        }
        val now = clock().toString()
        if (response.status == 200) {
            val homepage = try {
                BridgeProtocol.homepage(response.body)
            } catch (e: BridgeException) {
                log.w { "GitHub's answer couldn't be read: ${e.message}" }
                ledger.put(BridgeLedger.LOOKED_AT to now)
                return false
            }
            val address = homepage?.let {
                try {
                    BridgeAddress.discovered(it).toString()
                } catch (e: IllegalArgumentException) {
                    log.w { "GitHub names ${it.take(200)}, which can't be used: ${e.message}" }
                    null
                }
            }
            log.i { "GitHub names ${address ?: "no usable address"} (before: ${found ?: "none"})" }
            ledger.put(BridgeLedger.FOUND to address, BridgeLedger.ETAG to response.headers["etag"], BridgeLedger.LOOKED_AT to now)
            return true
        }
        ledger.put(BridgeLedger.LOOKED_AT to now)
        if (response.status == 304) {
            log.i { "GitHub still names ${found ?: "no usable address"}" }
            return true
        }
        log.w { "GitHub answered HTTP ${response.status}; keeping ${found ?: "no address"}" }
        return false
    }

    private fun ask(etag: String?): HttpResult {
        var url = URI(discoveryUrl)
        val headers = if (etag == null) emptyMap() else mapOf("If-None-Match" to etag)
        repeat(MAX_REDIRECTS) {
            val response = guarded.send(BridgeRequest("GET", url, MAX_ANSWER_BYTES, "application/vnd.github+json", headers = headers))
            val location = response.location
            if (response.status !in REDIRECTS || location == null) return response
            url = try {
                url.resolve(location)
            } catch (e: IllegalArgumentException) {
                throw IOException("GitHub redirects to an unreadable address", e)
            }
            log.i { "GitHub redirects to $url" }
        }
        throw IOException("GitHub redirects too often")
    }

    companion object {
        const val DISCOVERY_URL = "https://api.github.com/repos/kusl/myblazorplayground"
        const val ASKED_GAP_MS = 60_000L
        const val RETRY_GAP_MS = 60 * 60_000L
        const val DAILY_GAP_MS = 24 * 60 * 60_000L
        private const val MAX_REDIRECTS = 4
        private const val MAX_ANSWER_BYTES = 256 * 1024
        private val REDIRECTS = setOf(301, 302, 307, 308)
    }
}

package com.github.kusl.meshnotes.core

import java.io.IOException
import java.net.URI

class BridgeRequest(
    val method: String,
    val url: URI,
    val maxBytes: Int,
    val accept: String = "application/json",
    val body: ByteArray? = null,
    val headers: Map<String, String> = emptyMap(),
)

class AnswerTooLargeException(maxBytes: Int) : IOException("The answer is over $maxBytes bytes")

fun interface BridgeTransport {
    fun send(request: BridgeRequest): HttpResult
}

class BridgeClient(val base: URI, private val transport: BridgeTransport) {
    private val log = Logger("BridgeClient")

    fun info(): BridgeInfo {
        val response = send("GET", BridgeProtocol.PATH_INFO, MAX_INFO_BYTES)
        if (response.status == 404) throw BridgeException(BridgeProblem.NOT_A_BRIDGE, "$base has no bridge")
        val info = BridgeProtocol.parseInfo(accepted(response).body)
        if (info.protocol != BridgeProtocol.PROTOCOL || info.version != BridgeProtocol.VERSION) {
            throw BridgeException(BridgeProblem.NOT_A_BRIDGE, "$base speaks ${info.protocol.take(40)} ${info.version}, not ${BridgeProtocol.PROTOCOL} ${BridgeProtocol.VERSION}")
        }
        return info
    }

    fun pull(channel: String, cursor: String?, limit: Int): BridgePage =
        BridgeProtocol.parsePage(accepted(send("GET", BridgeProtocol.pullPath(channel, cursor, limit), MAX_PAGE_BYTES)).body)

    fun push(channel: String, records: List<ByteArray>): BridgePushAnswer {
        val body = BridgeProtocol.encodePush(records)
        return BridgeProtocol.parsePushAnswer(accepted(send("POST", BridgeProtocol.recordsPath(channel), MAX_INFO_BYTES, body)).body)
    }

    fun record(channel: String, id: String, maxBytes: Int): ByteArray? {
        val response = send("GET", BridgeProtocol.recordPath(channel, id), maxBytes, accept = "application/octet-stream", quiet = true)
        if (response.status == 404 && BridgeProtocol.errorCode(response.body) == UNKNOWN_RECORD) return null
        return accepted(response).body
    }

    fun has(channel: String, id: String): Boolean {
        val response = send("HEAD", BridgeProtocol.recordPath(channel, id), MAX_INFO_BYTES, quiet = true)
        if (response.status == 404) return false
        accepted(response)
        return true
    }

    private fun send(method: String, path: String, maxBytes: Int, body: ByteArray? = null, accept: String = "application/json", quiet: Boolean = false): HttpResult {
        val started = System.nanoTime()
        val level = if (quiet) LogLevel.DEBUG else LogLevel.INFO
        try {
            val response = transport.send(BridgeRequest(method, URI(base.toString() + path), maxBytes, accept, body))
            log.at(level, null) { "$method $path: ${response.status}, sent ${body?.size ?: 0}, got ${response.body.size} bytes in ${elapsed(started)} ms" }
            return response
        } catch (e: AnswerTooLargeException) {
            throw BridgeException(BridgeProblem.TOO_LARGE, "$method $path: ${e.message}", cause = e)
        } catch (e: IOException) {
            throw BridgeException(BridgeProblem.AWAY, "$method $base$path failed after ${elapsed(started)} ms: ${e.message ?: e.javaClass.simpleName}", cause = e)
        }
    }

    private fun accepted(response: HttpResult): HttpResult {
        val status = response.status
        if (status in 200..299) return response
        val code = BridgeProtocol.errorCode(response.body)
        val said = "$base answered HTTP $status${code?.let { " ($it)" } ?: ""}"
        val retryAfter = response.headers["retry-after"]?.trim()?.toLongOrNull()?.coerceIn(0, MAX_RETRY_AFTER_SECONDS)?.times(1_000)
        throw when {
            status == 429 -> BridgeException(BridgeProblem.BUSY, said, retryAfter ?: DEFAULT_RETRY_AFTER_MS)
            status == 503 && retryAfter != null -> BridgeException(BridgeProblem.BUSY, said, retryAfter)
            status == 413 -> BridgeException(BridgeProblem.TOO_LARGE, said)
            status == 404 && code == UNKNOWN_CHANNEL -> BridgeException(BridgeProblem.CHANNEL_CLOSED, said)
            status == 404 || status in 300..399 -> BridgeException(BridgeProblem.NOT_A_BRIDGE, said + (response.location?.let { ", pointing to ${it.take(200)}" } ?: ""))
            status >= 500 -> BridgeException(BridgeProblem.AWAY, said)
            else -> BridgeException(BridgeProblem.REFUSED, said)
        }
    }

    private fun elapsed(started: Long) = (System.nanoTime() - started) / 1_000_000

    companion object {
        const val MAX_INFO_BYTES = 512 * 1024
        const val MAX_PAGE_BYTES = 8 * 1024 * 1024
        private const val UNKNOWN_RECORD = "unknown_record"
        private const val UNKNOWN_CHANNEL = "unknown_channel"
        private const val MAX_RETRY_AFTER_SECONDS = 86_400L
        private const val DEFAULT_RETRY_AFTER_MS = 60_000L
    }
}

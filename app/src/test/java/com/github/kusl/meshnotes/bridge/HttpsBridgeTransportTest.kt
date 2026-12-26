package com.github.kusl.meshnotes.bridge

import com.github.kusl.meshnotes.core.AnswerTooLargeException
import com.github.kusl.meshnotes.core.BridgeRequest
import com.github.kusl.meshnotes.core.FakeDns
import com.github.kusl.meshnotes.core.PublicAddressPolicy
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class HttpsBridgeTransportTest {
    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val received = CopyOnWriteArrayList<String>()
    private var answer: (String) -> ByteArray = { http("200 OK", "ok") }
    private val base = URI("http://127.0.0.1:${server.localPort}")

    init {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = try {
                    server.accept()
                } catch (_: IOException) {
                    return@thread
                }
                thread(isDaemon = true) {
                    socket.use {
                        val request = readRequest(it.getInputStream())
                        if (request.isNotEmpty()) {
                            received += request
                            it.getOutputStream().write(answer(request))
                            it.getOutputStream().flush()
                        }
                    }
                }
            }
        }
    }

    @After
    fun tearDown() {
        server.close()
    }

    private fun readRequest(input: InputStream): String {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return out.toString("ISO-8859-1")
            out.write(b)
            val text = out.toString("ISO-8859-1")
            val end = text.indexOf("\r\n\r\n")
            if (end < 0) continue
            val length = Regex("(?i)content-length: (\\d+)").find(text)?.groupValues?.get(1)?.toInt() ?: 0
            if (text.length >= end + 4 + length) return text
        }
    }

    private fun http(status: String, body: String, vararg headers: String) =
        ("HTTP/1.1 $status\r\nContent-Length: ${body.length}\r\nConnection: close\r\n" + headers.joinToString("") { "$it\r\n" } + "\r\n" + body).toByteArray(Charsets.ISO_8859_1)

    private fun transport(readTimeoutMs: Int = 5_000, answerTimeoutMs: Long = 5_000) = HttpsBridgeTransport(
        policy = null,
        connectTimeoutMs = 5_000,
        readTimeoutMs = readTimeoutMs,
        answerTimeoutMs = answerTimeoutMs,
        connect = { it.toURL().openConnection(Proxy.NO_PROXY) as HttpURLConnection },
    )

    private fun get(path: String = "/x", maxBytes: Int = 1_000) = BridgeRequest("GET", URI("$base$path"), maxBytes)

    @Test
    fun `requests carry what the bridge needs and answers come back whole`() {
        answer = { http("200 OK", "hello", "ETag: W/\"abc\"") }
        val result = transport().send(BridgeRequest("POST", URI("$base/p?a=1"), 100, body = "{}".encodeToByteArray(), headers = mapOf("If-None-Match" to "\"1\"")))
        assertEquals(200 to "hello", result.status to result.body.decodeToString())
        assertEquals("W/\"abc\"", result.headers["etag"])
        val request = received.single()
        assertTrue(request, request.startsWith("POST /p?a=1 HTTP/1.1\r\n") && request.endsWith("\r\n\r\n{}"))
        for (header in listOf("Accept: application/json", "Content-Type: application/json", "User-Agent: MeshNotes (+https://github.com/kusl/mesh-notes)", "If-None-Match: \"1\"")) {
            assertTrue(header, request.contains(header + "\r\n"))
        }
    }

    @Test
    fun `chunked answers, as tunnels send them, are read`() {
        answer = { "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n3\r\nabc\r\n2\r\nde\r\n0\r\n\r\n".encodeToByteArray() }
        assertEquals("abcde", transport().send(get()).body.decodeToString())
    }

    @Test
    fun `errors keep their status, headers and body, and redirects are not followed`() {
        answer = { http("429 Too Many Requests", "Too many requests.", "Retry-After: 7") }
        val busy = transport().send(get())
        assertEquals(Triple(429, "7", "Too many requests."), Triple(busy.status, busy.headers["retry-after"], busy.body.decodeToString()))
        answer = { http("530 ", "x".repeat(40_000)) }
        assertEquals(530 to 16 * 1024, transport().send(get()).let { it.status to it.body.size })
        answer = { http("302 Found", "", "Location: $base/elsewhere") }
        assertEquals("$base/elsewhere", transport().send(get()).location)
        assertEquals(3, received.size)
        answer = { http("304 Not Modified", "") }
        assertEquals(304, transport().send(get()).status)
    }

    @Test
    fun `HEAD answers have no body`() {
        answer = { "HTTP/1.1 200 OK\r\nContent-Length: 5000\r\nConnection: close\r\n\r\n".encodeToByteArray() }
        val result = transport().send(BridgeRequest("HEAD", URI("$base/x"), 10))
        assertEquals(200 to 0, result.status to result.body.size)
    }

    @Test
    fun `an answer over the limit is refused, a cut-off or silent one fails`() {
        answer = { http("200 OK", "x".repeat(1_001)) }
        try {
            transport().send(get())
            fail("Expected a refusal")
        } catch (_: AnswerTooLargeException) {
        }
        answer = { "HTTP/1.1 200 OK\r\nContent-Length: 50\r\nConnection: close\r\n\r\nshort".encodeToByteArray() }
        try {
            assertFalse(transport().send(get()).body.size == 50)
        } catch (_: IOException) {
        }
        answer = {
            Thread.sleep(2_000)
            http("200 OK", "late")
        }
        try {
            transport(readTimeoutMs = 200).send(get())
            fail("Expected a timeout")
        } catch (_: SocketTimeoutException) {
        }
    }

    @Test
    fun `a discovered name that points into a private network is never contacted`() {
        val guarded = HttpsBridgeTransport(PublicAddressPolicy, FakeDns(mapOf("inside.example" to listOf("192.168.1.10"), "both.example" to listOf("93.184.216.34", "127.0.0.1"))))
        for (url in listOf("https://inside.example/bridge/v1", "https://both.example/bridge/v1", "https://127.0.0.1/", "https://169.254.169.254/", "https://[::1]/", "https://a.example:8443/", "http://a.example/")) {
            try {
                guarded.send(BridgeRequest("GET", URI(url), 10))
                fail("Expected $url to be refused")
            } catch (e: IOException) {
                assertTrue(e.message, listOf("non-public", "standard https port", "Only https").any { it in e.message.orEmpty() })
            }
        }
    }
}

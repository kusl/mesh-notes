package com.github.kusl.meshnotes.bridge

import com.github.kusl.meshnotes.core.AddressPolicy
import com.github.kusl.meshnotes.core.AnswerTooLargeException
import com.github.kusl.meshnotes.core.BridgeRequest
import com.github.kusl.meshnotes.core.BridgeTransport
import com.github.kusl.meshnotes.core.DnsResolver
import com.github.kusl.meshnotes.core.HttpResult
import com.github.kusl.meshnotes.core.SystemDns
import com.github.kusl.meshnotes.core.UrlPolicy
import com.github.kusl.meshnotes.preview.GuardedSslSocketFactory
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.URI
import javax.net.ssl.HttpsURLConnection

class HttpsBridgeTransport(
    private val policy: AddressPolicy?,
    private val dns: DnsResolver = SystemDns,
    private val connectTimeoutMs: Int = 10_000,
    private val readTimeoutMs: Int = 60_000,
    private val answerTimeoutMs: Long = 180_000,
    private val connect: ((URI) -> HttpURLConnection)? = null,
) : BridgeTransport {
    private val guarded by lazy { policy?.let { GuardedSslSocketFactory(HttpsURLConnection.getDefaultSSLSocketFactory(), it) } }

    override fun send(request: BridgeRequest): HttpResult {
        val connection = (connect ?: ::open)(request.url)
        var finished = false
        try {
            connection.instanceFollowRedirects = false
            connection.requestMethod = request.method
            connection.connectTimeout = connectTimeoutMs
            connection.readTimeout = readTimeoutMs
            connection.useCaches = false
            connection.setRequestProperty("Accept", request.accept)
            connection.setRequestProperty("User-Agent", USER_AGENT)
            if (request.method == "HEAD") connection.setRequestProperty("Accept-Encoding", "identity")
            for ((name, value) in request.headers) connection.setRequestProperty(name, value)
            request.body?.let { body ->
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(body) }
            }
            val status = connection.responseCode
            val headers = connection.headerFields.orEmpty().entries.mapNotNull { (name, values) -> name?.let { it to values?.lastOrNull().orEmpty() } }.toMap()
            val stream: InputStream? = if (status < 400) connection.inputStream else connection.errorStream
            val body = stream?.use { if (status in 200..299) read(it, request.maxBytes, reject = true) else read(it, MAX_ERROR_BYTES, reject = false) }
            finished = true
            return HttpResult(status, headers, body ?: ByteArray(0))
        } catch (e: RuntimeException) {
            throw IOException("The connection failed: ${e.message ?: e.javaClass.simpleName}", e)
        } finally {
            if (!finished) connection.disconnect()
        }
    }

    private fun open(url: URI): HttpURLConnection {
        if (policy != null) {
            UrlPolicy.check(url)
            UrlPolicy.resolveAllowed(url.host, dns, policy)
        }
        val connection = (if (policy != null) url.toURL().openConnection(Proxy.NO_PROXY) else url.toURL().openConnection()) as? HttpsURLConnection
            ?: throw IOException("Only https:// is used")
        guarded?.let { connection.sslSocketFactory = it }
        return connection
    }

    private fun read(input: InputStream, maxBytes: Int, reject: Boolean): ByteArray {
        val deadline = System.nanoTime() + answerTimeoutMs * 1_000_000
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) return out.toByteArray()
            out.write(buffer, 0, n)
            if (out.size() > maxBytes) {
                if (reject) throw AnswerTooLargeException(maxBytes)
                return out.toByteArray().copyOf(maxBytes)
            }
            if (System.nanoTime() > deadline) throw SocketTimeoutException("The answer took too long")
        }
    }

    private companion object {
        const val USER_AGENT = "MeshNotes (+https://github.com/kusl/mesh-notes)"
        const val MAX_ERROR_BYTES = 16 * 1024
    }
}

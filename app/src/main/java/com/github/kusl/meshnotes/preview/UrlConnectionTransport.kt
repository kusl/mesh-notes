package com.github.kusl.meshnotes.preview

import com.github.kusl.meshnotes.core.AddressPolicy
import com.github.kusl.meshnotes.core.BodyReader
import com.github.kusl.meshnotes.core.FetchException
import com.github.kusl.meshnotes.core.HttpGet
import com.github.kusl.meshnotes.core.HttpResult
import com.github.kusl.meshnotes.core.HttpTransport
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.Socket
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocketFactory

/**
 * The real transport: one `HttpsURLConnection` per hop, redirects never followed by the
 * connection itself (the fetcher checks every hop first), no proxy, no transparent gzip (so the
 * byte limits are real), and a socket factory that refuses a connection whose actual peer isn't
 * allowed, which closes the gap between the fetcher's DNS check and the connection's own lookup.
 */
class UrlConnectionTransport(
    policy: AddressPolicy,
    private val connectTimeoutMs: Int = 5_000,
    private val readTimeoutMs: Int = 8_000,
) : HttpTransport {
    private val sockets = GuardedSslSocketFactory(HttpsURLConnection.getDefaultSSLSocketFactory(), policy)

    override fun get(request: HttpGet): HttpResult {
        val connection = request.url.toURL().openConnection(Proxy.NO_PROXY) as? HttpsURLConnection
            ?: throw FetchException("Only https:// is fetched", permanent = true)
        try {
            connection.instanceFollowRedirects = false
            connection.sslSocketFactory = sockets
            connection.connectTimeout = connectTimeoutMs
            connection.readTimeout = readTimeoutMs
            connection.useCaches = false
            connection.setRequestProperty("Accept", request.accept)
            connection.setRequestProperty("Accept-Encoding", "identity")
            connection.setRequestProperty("User-Agent", USER_AGENT)
            val status = connection.responseCode
            val headers = connection.headerFields.orEmpty()
                .filterKeys { it != null }
                .mapKeys { it.key!! }
                .mapValues { it.value?.lastOrNull().orEmpty() }
            val body = if (status in 200..299) {
                connection.inputStream.use { BodyReader.read(it, request, connection.contentLengthLong.takeIf { n -> n >= 0 }) }
            } else {
                ByteArray(0)
            }
            return HttpResult(status, headers, body)
        } finally {
            connection.disconnect()
        }
    }

    private companion object {
        const val USER_AGENT = "MeshNotes link preview (+https://github.com/kusl/mesh-notes)"
    }
}

/** Delegates TLS to the platform, but only over sockets connected to an allowed address. */
class GuardedSslSocketFactory(private val delegate: SSLSocketFactory, private val policy: AddressPolicy) : SSLSocketFactory() {
    override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites

    override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

    // How Android's HttpsURLConnection layers TLS over the TCP socket it already connected.
    override fun createSocket(s: Socket, host: String?, port: Int, autoClose: Boolean): Socket {
        check(s.inetAddress, s)
        return delegate.createSocket(s, host, port, autoClose)
    }

    override fun createSocket(host: String?, port: Int): Socket = delegate.createSocket(host, port).also { check(it.inetAddress, it) }

    override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
        delegate.createSocket(host, port, localHost, localPort).also { check(it.inetAddress, it) }

    override fun createSocket(address: InetAddress, port: Int): Socket {
        check(address, null)
        return delegate.createSocket(address, port)
    }

    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress?, localPort: Int): Socket {
        check(address, null)
        return delegate.createSocket(address, port, localAddress, localPort)
    }

    private fun check(address: InetAddress?, socket: Socket?) {
        if (address != null && policy.isAllowed(address)) return
        try {
            socket?.close()
        } catch (e: java.io.IOException) {
            // Already refusing it; a failed close changes nothing.
        }
        throw FetchException("Refused to connect to a non-public address (${address?.hostAddress})", permanent = true)
    }
}

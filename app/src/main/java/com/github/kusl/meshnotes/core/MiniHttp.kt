package com.github.kusl.meshnotes.core

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** A request or response the other side got wrong, with the HTTP status to answer with. */
class HttpException(val status: Int, message: String) : IOException(message)

class HttpRequest(val method: String, val path: String, val headers: Map<String, String>, val body: ByteArray)

class HttpResponse(val status: Int, val reason: String, val contentType: String, val body: ByteArray, val headers: Map<String, String> = emptyMap())

/**
 * Just enough HTTP/1.1 for the mesh: one request per connection, `Content-Length` bodies, no
 * chunking. Raw sockets on purpose: Android blocks cleartext `HttpURLConnection` traffic for
 * apps that target API 28+, and these peers are on the local network with no certificates.
 * Records are signed, so the transport doesn't need to be trusted.
 */
object MiniHttp {
    private const val MAX_HEAD_BYTES = 16 * 1024

    fun readRequest(input: InputStream, maxBody: Int): HttpRequest {
        val lines = readHead(input)
        val parts = lines.first().split(' ')
        if (parts.size != 3 || !parts[2].startsWith("HTTP/1.")) throw HttpException(400, "Bad request line")
        val headers = headers(lines.drop(1))
        return HttpRequest(parts[0].uppercase(), parts[1], headers, readBody(input, headers, maxBody))
    }

    fun readResponse(input: InputStream, maxBody: Int): HttpResponse {
        val lines = readHead(input)
        val parts = lines.first().split(' ', limit = 3)
        if (parts.size < 2 || !parts[0].startsWith("HTTP/1.")) throw HttpException(502, "Bad status line")
        val status = parts[1].toIntOrNull() ?: throw HttpException(502, "Bad status code")
        val headers = headers(lines.drop(1))
        return HttpResponse(status, parts.getOrElse(2) { "" }, headers["content-type"] ?: "", readBody(input, headers, maxBody), headers)
    }

    fun writeRequest(output: OutputStream, method: String, host: String, path: String, body: ByteArray?, contentType: String) {
        val head = buildString {
            append(method).append(' ').append(path).append(" HTTP/1.1\r\n")
            append("Host: ").append(host).append("\r\n")
            append("User-Agent: MeshNotes\r\n")
            append("Connection: close\r\n")
            append("Accept: ").append(contentType).append("\r\n")
            if (body != null) {
                append("Content-Type: ").append(contentType).append("\r\n")
                append("Content-Length: ").append(body.size).append("\r\n")
            }
            append("\r\n")
        }
        output.write(head.encodeToByteArray())
        if (body != null) output.write(body)
        output.flush()
    }

    fun writeResponse(output: OutputStream, response: HttpResponse) {
        val head = buildString {
            append("HTTP/1.1 ").append(response.status).append(' ').append(response.reason).append("\r\n")
            append("Content-Type: ").append(response.contentType).append("\r\n")
            append("Content-Length: ").append(response.body.size).append("\r\n")
            append("Connection: close\r\n")
            for ((k, v) in response.headers) append(k).append(": ").append(v).append("\r\n")
            append("\r\n")
        }
        output.write(head.encodeToByteArray())
        output.write(response.body)
        output.flush()
    }

    /** The request or status line and the header lines, without the blank line that ends them. */
    private fun readHead(input: InputStream): List<String> {
        val buffer = ByteArrayOutputStream()
        var matched = 0
        val end = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte(), '\r'.code.toByte(), '\n'.code.toByte())
        while (matched < 4) {
            val b = input.read()
            if (b < 0) throw HttpException(400, if (buffer.size() == 0) "Connection closed" else "Head cut short")
            buffer.write(b)
            matched = if (b.toByte() == end[matched]) matched + 1 else if (b.toByte() == end[0]) 1 else 0
            if (buffer.size() > MAX_HEAD_BYTES) throw HttpException(431, "Head too large")
        }
        val text = buffer.toByteArray().decodeToString().removeSuffix("\r\n\r\n")
        val lines = text.split("\r\n")
        if (lines.isEmpty() || lines.first().isBlank()) throw HttpException(400, "Empty head")
        return lines
    }

    private fun headers(lines: List<String>): Map<String, String> = lines.associate { line ->
        val colon = line.indexOf(':')
        if (colon <= 0) throw HttpException(400, "Bad header line")
        line.substring(0, colon).trim().lowercase() to line.substring(colon + 1).trim()
    }

    private fun readBody(input: InputStream, headers: Map<String, String>, maxBody: Int): ByteArray {
        if (headers["transfer-encoding"] != null) throw HttpException(501, "Chunked bodies are not supported")
        val length = headers["content-length"]?.let { it.toLongOrNull() ?: throw HttpException(400, "Bad Content-Length") } ?: 0L
        if (length < 0) throw HttpException(400, "Bad Content-Length")
        if (length > maxBody) throw HttpException(413, "Body too large")
        val body = ByteArray(length.toInt())
        var read = 0
        while (read < body.size) {
            val n = input.read(body, read, body.size - read)
            if (n < 0) throw HttpException(400, "Body cut short")
            read += n
        }
        return body
    }
}

package com.github.kusl.meshnotes.bridge

import com.github.kusl.meshnotes.core.AnswerTooLargeException
import com.github.kusl.meshnotes.core.BridgeProtocol
import com.github.kusl.meshnotes.core.BridgeRequest
import com.github.kusl.meshnotes.core.BridgeTransport
import com.github.kusl.meshnotes.core.HttpResult
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class FakeBridge(private val maxPullBytes: Int = 8 * 1024 * 1024) : BridgeTransport {
    class Stored(val seq: Long, val id: String, val data: ByteArray)

    class Channel(val name: String, var maxRecordBytes: Int) {
        var epoch: String = UUID.randomUUID().toString()
        var lastSeq = 0L
        val records = ArrayList<Stored>()
        val removed = HashSet<String>()

        fun add(data: ByteArray, id: String = BridgeProtocol.idOf(data)) {
            records += Stored(++lastSeq, id, data)
        }

        fun cursor(seq: Long = lastSeq) = epoch.replace("-", "") + "." + seq

        fun restart() {
            epoch = UUID.randomUUID().toString()
            records.clear()
            lastSeq = 0
        }
    }

    val records = Channel(BridgeProtocol.RECORDS, 131_072)
    val previews = Channel(BridgeProtocol.PREVIEWS, 262_144)
    val requests = ArrayList<String>()
    var maxPushRecords = 500
    var maxRequestBytes = 16 * 1024 * 1024
    var before: (BridgeRequest) -> HttpResult? = { null }

    fun count(prefix: String) = requests.count { it.startsWith(prefix) }

    override fun send(request: BridgeRequest): HttpResult {
        requests += "${request.method} ${request.url.rawPath}${request.url.rawQuery?.let { "?$it" }.orEmpty()}"
        val answer = before(request) ?: answer(request)
        if (answer.body.size > request.maxBytes) throw AnswerTooLargeException(request.maxBytes)
        return answer
    }

    private fun answer(request: BridgeRequest): HttpResult {
        val path = request.url.path
        if (path == "/bridge/v1") return json(200, info())
        val channel = listOf(records, previews).firstOrNull { path.startsWith("/bridge/v1/mesh-notes/${it.name}/records") }
            ?: return error(404, "unknown_channel")
        val id = path.substringAfter("/${channel.name}/records").removePrefix("/")
        return when {
            id.isNotEmpty() -> {
                val found = channel.records.firstOrNull { it.id == id }
                if (found == null) error(404, "unknown_record") else HttpResult(200, emptyMap(), if (request.method == "HEAD") ByteArray(0) else found.data)
            }
            request.method == "POST" -> push(channel, request.body!!)
            else -> pull(channel, query(request.url.rawQuery.orEmpty()))
        }
    }

    private fun info() = """{"protocol":"opaque-record-bridge","version":1,"server":"fake","source":"x","guide":"/bridge/client.md","openApi":"/bridge/openapi.json",
        "limits":{"maxRequestBytes":$maxRequestBytes,"maxPushRecords":$maxPushRecords,"maxPullRecords":500,"defaultPullRecords":200,"maxPullBytes":$maxPullBytes,"uploadBytesPerClient":1,"uploadBytesPerClientPerHour":1},
        "channels":[${listOf(previews, records).joinToString(",", transform = ::describe)}]}"""

    private fun describe(c: Channel) = """{"app":"mesh-notes","channel":"${c.name}","description":"d","epoch":"${c.epoch}","cursor":"${c.cursor()}",
        "records":${c.records.size},"usedBytes":0,"capacityBytes":268435456,"maxRecordBytes":${c.maxRecordBytes}}"""

    private fun pull(c: Channel, query: Map<String, String>): HttpResult {
        val after = query["after"]
        val seq = after?.takeIf { it.substringBefore('.') == c.epoch.replace("-", "") }?.substringAfter('.')?.toLongOrNull()?.takeIf { it <= c.lastSeq }
        val start = seq ?: 0
        val page = ArrayList<Stored>()
        var bytes = 0
        for (record in c.records.filter { it.seq > start }.take(query.getValue("limit").toInt())) {
            bytes += record.data.size
            if (page.isNotEmpty() && bytes > maxPullBytes) break
            page += record
        }
        val end = page.lastOrNull()?.seq ?: c.lastSeq
        val items = page.joinToString(",") { """{"id":"${it.id}","data":"${BridgeProtocol.encodeData(it.data)}"}""" }
        return json(200, """{"epoch":"${c.epoch}","reset":${after != null && seq == null},"records":[$items],"cursor":"${c.cursor(end)}","more":${end < c.lastSeq}}""")
    }

    private fun push(c: Channel, body: ByteArray): HttpResult {
        if (body.size > maxRequestBytes) return error(413, "request_too_large")
        val batch = Json.parseToJsonElement(body.decodeToString()).jsonObject.getValue("records").jsonArray.map { BridgeProtocol.decodeData(it.jsonPrimitive.content)!! }
        if (batch.size > maxPushRecords) return error(413, "too_many_records")
        val results = batch.joinToString(",") { data ->
            val id = BridgeProtocol.idOf(data)
            val status = when {
                data.isEmpty() -> "empty"
                data.size > c.maxRecordBytes -> "too_large"
                id in c.removed -> "removed"
                c.records.any { it.id == id } -> "known"
                else -> "stored".also { c.add(data) }
            }
            """{"id":"$id","status":"$status"}"""
        }
        return json(200, """{"epoch":"${c.epoch}","results":[$results]}""")
    }

    private fun query(raw: String): Map<String, String> =
        raw.split('&').filter { it.isNotEmpty() }.associate { it.substringBefore('=') to java.net.URLDecoder.decode(it.substringAfter('='), "UTF-8") }

    companion object {
        fun json(status: Int, text: String, headers: Map<String, String> = emptyMap()) =
            HttpResult(status, mapOf("content-type" to "application/json; charset=utf-8") + headers, text.encodeToByteArray())

        fun error(status: Int, code: String, retryAfter: String? = null) =
            json(status, """{"error":"$code","message":"m"}""", if (retryAfter == null) emptyMap() else mapOf("retry-after" to retryAfter))

        fun html(status: Int, headers: Map<String, String> = emptyMap()) =
            HttpResult(status, mapOf("content-type" to "text/html") + headers, "<!DOCTYPE html><html><body>Hello</body></html>".encodeToByteArray())
    }
}

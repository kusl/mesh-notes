package com.github.kusl.meshnotes.core

import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.net.URLEncoder
import java.util.Base64
import java.util.Locale
import kotlin.random.Random
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

enum class BridgeProblem(val calm: String) {
    NO_ADDRESS("The server's address isn't known yet."),
    AWAY("The server can't be reached right now."),
    BUSY("The server asked for a pause."),
    NOT_A_BRIDGE("There is no bridge at this address."),
    CHANNEL_CLOSED("The server isn't taking Mesh Notes at the moment."),
    REFUSED("The server refused the request."),
    TOO_LARGE("The server's answer was too large."),
    STORAGE_LOW("This phone is almost out of storage."),
    FAILED("Something went wrong on this phone."),
}

class BridgeException(
    val problem: BridgeProblem,
    message: String,
    val retryAfterMs: Long? = null,
    cause: Throwable? = null,
) : IOException(message, cause)

@Serializable
data class BridgeInfo(
    val protocol: String,
    val version: Int,
    val server: String = "",
    val limits: BridgeLimits = BridgeLimits(),
    val channels: List<BridgeChannel> = emptyList(),
) {
    fun channel(name: String): BridgeChannel? = channels.firstOrNull { it.app == BridgeProtocol.APP && it.channel == name }
}

@Serializable
data class BridgeLimits(
    val maxRequestBytes: Long = 16L * 1024 * 1024,
    val maxPushRecords: Int = 500,
    val maxPullRecords: Int = 500,
)

@Serializable
data class BridgeChannel(
    val app: String,
    val channel: String,
    val epoch: String,
    val cursor: String,
    val records: Long = 0,
    val maxRecordBytes: Long,
)

@Serializable
data class BridgePage(
    val epoch: String,
    val reset: Boolean = false,
    val records: List<BridgeItem>,
    val cursor: String,
    val more: Boolean,
)

@Serializable
data class BridgeItem(val id: String, val data: String)

@Serializable
data class BridgePush(val records: List<String>)

@Serializable
data class BridgePushAnswer(val epoch: String, val results: List<BridgePushResult>)

@Serializable
data class BridgePushResult(val id: String, val status: String)

@Serializable
private data class BridgeError(val error: String, val message: String = "")

object BridgeProtocol {
    const val PROTOCOL = "opaque-record-bridge"
    const val VERSION = 1
    const val APP = "mesh-notes"
    const val RECORDS = "records"
    const val PREVIEWS = "previews"
    const val PATH_INFO = "/bridge/v1"

    private val json = Json { ignoreUnknownKeys = true }

    fun recordsPath(channel: String): String = "$PATH_INFO/$APP/$channel/records"

    fun recordPath(channel: String, id: String): String = "${recordsPath(channel)}/$id"

    fun pullPath(channel: String, cursor: String?, limit: Int): String =
        "${recordsPath(channel)}?limit=$limit" + if (cursor.isNullOrEmpty()) "" else "&after=" + URLEncoder.encode(cursor, "UTF-8")

    fun idOf(record: ByteArray): String = Hex.encode(Hashes.sha256(record))

    fun encodeData(record: ByteArray): String = Base64.getEncoder().encodeToString(record)

    fun decodeData(text: String): ByteArray? {
        if (text.length % 4 != 0) return null
        return try {
            Base64.getDecoder().decode(text)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    fun intactData(item: BridgeItem): ByteArray? = decodeData(item.data)?.takeIf { it.isNotEmpty() && idOf(it) == item.id }

    fun parseInfo(body: ByteArray): BridgeInfo = parse(BridgeInfo.serializer(), body)

    fun parsePage(body: ByteArray): BridgePage = parse(BridgePage.serializer(), body)

    fun parsePushAnswer(body: ByteArray): BridgePushAnswer = parse(BridgePushAnswer.serializer(), body)

    fun encodePush(records: List<ByteArray>): ByteArray =
        json.encodeToString(BridgePush.serializer(), BridgePush(records.map(::encodeData))).encodeToByteArray()

    fun errorCode(body: ByteArray): String? = try {
        json.decodeFromString(BridgeError.serializer(), body.decodeToString()).error
    } catch (_: IllegalArgumentException) {
        null
    }

    fun homepage(body: ByteArray): String? {
        val repository = try {
            json.parseToJsonElement(body.decodeToString()) as? JsonObject
        } catch (_: IllegalArgumentException) {
            null
        } ?: throw BridgeException(BridgeProblem.NO_ADDRESS, "GitHub's answer isn't a JSON object")
        val field = repository["homepage"] as? JsonPrimitive ?: return null
        return field.content.trim().takeIf { field.isString && it.isNotEmpty() }
    }

    private fun <T> parse(serializer: KSerializer<T>, body: ByteArray): T = try {
        json.decodeFromString(serializer, body.decodeToString())
    } catch (e: IllegalArgumentException) {
        throw BridgeException(BridgeProblem.NOT_A_BRIDGE, "The answer isn't what a bridge sends (${body.size} bytes)", cause = e)
    }
}

object BridgeAddress {
    fun custom(input: String): URI {
        val text = input.trim()
        require(text.isNotEmpty()) { "Enter the server's address." }
        val uri = parse(if ("://" in text) text else "https://$text")
        require("https".equals(uri.scheme, ignoreCase = true)) { "The address must start with https://." }
        return origin(uri)
    }

    fun discovered(homepage: String): URI {
        val uri = parse(homepage.trim())
        try {
            UrlPolicy.check(uri)
        } catch (e: FetchException) {
            throw IllegalArgumentException(e.message, e)
        }
        return origin(uri)
    }

    private fun parse(text: String): URI = try {
        URI(text)
    } catch (e: URISyntaxException) {
        throw IllegalArgumentException("That isn't a valid address.", e)
    }

    private fun origin(uri: URI): URI {
        val host = uri.host
        require(!host.isNullOrEmpty()) { "That isn't a valid address." }
        require(uri.rawUserInfo == null) { "An address with a user name or password isn't accepted." }
        require(uri.port == -1 || uri.port in 1..65_535) { "That port doesn't exist." }
        return URI("https", null, host.lowercase(Locale.ROOT), if (uri.port == 443) -1 else uri.port, null, null, null)
    }
}

object BridgeBackoff {
    private const val MINUTE = 60_000L
    private val STEPS = longArrayOf(MINUTE, 5 * MINUTE, 30 * MINUTE, 120 * MINUTE)
    private const val SPREAD = 0.2

    fun delayMs(failures: Int, retryAfterMs: Long?, random: Random = Random.Default): Long {
        val step = STEPS[(failures - 1).coerceIn(STEPS.indices)]
        val spread = step + (step * SPREAD * random.nextDouble()).toLong()
        return maxOf(spread, retryAfterMs ?: 0)
    }
}

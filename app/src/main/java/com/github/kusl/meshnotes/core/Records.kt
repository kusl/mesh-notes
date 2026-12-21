package com.github.kusl.meshnotes.core

/**
 * The kinds of signed record this version understands. [code] is the wire value. Records of
 * other codes (from newer versions) are still verified, stored and relayed byte for byte.
 */
enum class RecordType(val code: Int) {
    NOTE(1),
    WEATHER_ANNOTATION(2),
    LINK_PREVIEW(3),
    PREVIEW_REMOVAL(4),
    ;

    companion object {
        fun fromCode(code: Long?): RecordType? = entries.firstOrNull { it.code.toLong() == code }
        fun fromCode(code: Int): RecordType? = entries.firstOrNull { it.code == code }
    }
}

/** An Ed25519 public key, which is an author's whole identity. Held as 64 lowercase hex digits. */
@JvmInline
value class AuthorKey private constructor(val hex: String) : Comparable<AuthorKey> {
    fun bytes(): ByteArray = Hex.decode(hex)

    /** First 8 bytes of SHA-256 of the key, as four groups: "3FA2-91BC-04DE-77A1". */
    val fingerprint: String
        get() = Hex.encode(Hashes.sha256(bytes()).copyOf(8)).uppercase().chunked(4).joinToString("-")

    /** The first two groups, for tight spaces. */
    val shortFingerprint: String get() = fingerprint.substring(0, 9)

    override fun compareTo(other: AuthorKey): Int = hex.compareTo(other.hex)

    override fun toString(): String = hex

    companion object {
        const val SIZE = 32

        fun of(bytes: ByteArray): AuthorKey {
            require(bytes.size == SIZE) { "An Ed25519 public key is $SIZE bytes, not ${bytes.size}" }
            return AuthorKey(Hex.encode(bytes))
        }

        fun parse(hex: String): AuthorKey = of(Hex.decode(hex.trim().lowercase()))
    }
}

/** Wire type codes are positive and fit an Int; anything else is not a record. */
internal fun checkTypeCode(code: Long?): Int {
    if (code == null || code < 1 || code > Int.MAX_VALUE) throw CborException("Bad record type ${code ?: "(missing)"}")
    return code.toInt()
}

/**
 * How every record is identified, in sync manifests and in the database. [typeCode] may be one
 * this version doesn't know; [knownType] is then null.
 */
data class RecordKey(val typeCode: Int, val author: AuthorKey, val uuid: Uuid7) {
    constructor(type: RecordType, author: AuthorKey, uuid: Uuid7) : this(type.code, author, uuid)

    val knownType: RecordType? get() = RecordType.fromCode(typeCode)

    /** Same as [knownType]. */
    val type: RecordType? get() = knownType
}

/**
 * A record exactly as it travels: its type code, the canonical CBOR payload and the Ed25519
 * signature over [Records.signingPreimage] of that payload. Relays pass these on byte for byte,
 * including records of types this version doesn't understand.
 */
class SignedRecord(val typeCode: Int, val payload: ByteArray, val signature: ByteArray) {
    constructor(type: RecordType, payload: ByteArray, signature: ByteArray) : this(type.code, payload, signature)

    init {
        require(typeCode > 0) { "Record types are positive" }
    }

    val knownType: RecordType? get() = RecordType.fromCode(typeCode)

    /** Same as [knownType]. */
    val type: RecordType? get() = knownType

    override fun equals(other: Any?): Boolean =
        other is SignedRecord && other.typeCode == typeCode && other.payload.contentEquals(payload) && other.signature.contentEquals(signature)

    override fun hashCode(): Int = (typeCode * 31 + payload.contentHashCode()) * 31 + signature.contentHashCode()

    override fun toString(): String = "SignedRecord(${knownType ?: "type $typeCode"}, ${payload.size} bytes)"

    fun toCbor(): CborMap = cborMap {
        uint(0, typeCode.toLong())
        bytes(1, payload)
        bytes(2, signature)
    }

    companion object {
        fun fromCbor(item: CborItem): SignedRecord {
            val map = item as? CborMap ?: throw CborException("A record is a map")
            return SignedRecord(checkTypeCode(map.uint(0)), map.requireBytes(1), map.requireBytes(2))
        }
    }
}

data class Note(
    val author: AuthorKey,
    val id: Uuid7,
    val schemaVersion: Int,
    val body: NoteBody,
) {
    val key: RecordKey get() = RecordKey(RecordType.NOTE, author, id)
    val createdAtMs: Long get() = id.timestampMillis
}

/** A late weather lookup for someone's note, signed by whoever looked it up. */
data class WeatherAnnotation(
    val author: AuthorKey,
    val id: Uuid7,
    val schemaVersion: Int,
    val targetAuthor: AuthorKey,
    val targetId: Uuid7,
    val weather: WeatherReading,
) {
    val key: RecordKey get() = RecordKey(RecordType.WEATHER_ANNOTATION, author, id)
    val target: RecordKey get() = RecordKey(RecordType.NOTE, targetAuthor, targetId)
}

/**
 * A link preview the note's author fetched for one `https://` URL in their note: an immutable
 * snapshot, never refreshed. Only the note's author may sign one ([author] == [targetAuthor]).
 */
data class LinkPreview(
    val author: AuthorKey,
    val id: Uuid7,
    val schemaVersion: Int,
    val targetAuthor: AuthorKey,
    val targetId: Uuid7,
    val content: PreviewContent,
) {
    val key: RecordKey get() = RecordKey(RecordType.LINK_PREVIEW, author, id)
    val target: RecordKey get() = RecordKey(RecordType.NOTE, targetAuthor, targetId)
    val url: String get() = content.url
}

/** The note's author withdrawing the preview card for [url] on one of their notes. */
data class PreviewRemoval(
    val author: AuthorKey,
    val id: Uuid7,
    val schemaVersion: Int,
    val targetAuthor: AuthorKey,
    val targetId: Uuid7,
    val url: String,
) {
    val key: RecordKey get() = RecordKey(RecordType.PREVIEW_REMOVAL, author, id)
    val target: RecordKey get() = RecordKey(RecordType.NOTE, targetAuthor, targetId)
}

/** A record whose signature checked out, with what it says. */
sealed interface VerifiedRecord {
    val record: SignedRecord
    val key: RecordKey
}

data class VerifiedNote(val note: Note, override val record: SignedRecord) : VerifiedRecord {
    override val key: RecordKey get() = note.key
}

data class VerifiedAnnotation(val annotation: WeatherAnnotation, override val record: SignedRecord) : VerifiedRecord {
    override val key: RecordKey get() = annotation.key
}

data class VerifiedLinkPreview(val preview: LinkPreview, override val record: SignedRecord) : VerifiedRecord {
    override val key: RecordKey get() = preview.key
}

data class VerifiedRemoval(val removal: PreviewRemoval, override val record: SignedRecord) : VerifiedRecord {
    override val key: RecordKey get() = removal.key
}

/** A signed record of a type this version doesn't know: kept and relayed exactly as received. */
data class VerifiedUnknown(override val key: RecordKey, override val record: SignedRecord) : VerifiedRecord

/** Signs as one author. The app's implementation holds the Ed25519 private key. */
interface Signer {
    val publicKey: AuthorKey
    fun sign(message: ByteArray): ByteArray
}

fun interface SignatureVerifier {
    fun verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean
}

/** A record that failed a check. It is dropped and logged, never stored or relayed. */
class InvalidRecordException(message: String) : Exception(message)

/**
 * Encoding, signing and verification of every record type. The field maps are documented in
 * docs/wire-format.md; the keys here must never be renumbered.
 */
object Records {
    const val SCHEMA_VERSION = 1
    const val KEY_TYPE = "ED25519"
    const val SIGNATURE_SIZE = 64
    const val MAX_TEXT_LENGTH = 10_000

    /** Largest payload accepted for a record type this version doesn't know. */
    const val MAX_UNKNOWN_PAYLOAD = 64 * 1024

    /** Domain separation: a Mesh Notes signature can't be replayed as a signature over anything else. */
    private val CONTEXT = "MeshNotes/v1/record\u0000".encodeToByteArray()

    // Fields shared by every payload.
    private const val F_SCHEMA = 0
    private const val F_TYPE = 1
    private const val F_KEY_TYPE = 2
    private const val F_AUTHOR = 3
    private const val F_UUID = 4

    // Note.
    private const val N_TEXT = 5
    private const val N_LOCATION = 6
    private const val N_SENSORS = 7
    private const val N_BATTERY = 8
    private const val N_NETWORK = 9
    private const val N_WEATHER = 10

    // WeatherAnnotation.
    private const val A_TARGET_AUTHOR = 5
    private const val A_TARGET_UUID = 6
    private const val A_WEATHER = 7

    // LinkPreview and PreviewRemoval (5-7 are shared).
    private const val P_TARGET_AUTHOR = 5
    private const val P_TARGET_UUID = 6
    private const val P_URL = 7
    private const val P_RESOLVED_URL = 8
    private const val P_FETCHED_AT = 9
    private const val P_TITLE = 10
    private const val P_DESCRIPTION = 11
    private const val P_SITE_NAME = 12
    private const val P_IMAGE_SHA256 = 13
    private const val P_IMAGE_BYTES = 14
    private const val P_IMAGE_WIDTH = 15
    private const val P_IMAGE_HEIGHT = 16

    fun signingPreimage(payload: ByteArray): ByteArray = CONTEXT + payload

    /**
     * [text] cut to at most [max] UTF-16 units without splitting a surrogate pair. A lone high
     * surrogate would be encoded as U+FFFD, so the signed text would differ from what was typed.
     */
    fun clampText(text: String, max: Int = MAX_TEXT_LENGTH): String {
        if (text.length <= max) return text
        val end = if (max > 0 && Character.isHighSurrogate(text[max - 1])) max - 1 else max
        return text.substring(0, end)
    }

    fun notePayload(author: AuthorKey, id: Uuid7, body: NoteBody): ByteArray {
        require(body.text.length <= MAX_TEXT_LENGTH) { "A note holds at most $MAX_TEXT_LENGTH characters" }
        return Cbor.encode(
            cborMap {
                header(this, RecordType.NOTE, author, id)
                text(N_TEXT, body.text)
                put(N_LOCATION, body.location.toCbor())
                put(N_SENSORS, CborArray(body.sensors.sortedBy { it.code }.map { it.toCbor() }))
                put(N_BATTERY, body.battery.toCbor())
                put(N_NETWORK, body.network.toCbor())
                put(N_WEATHER, body.weather.toCbor())
            },
        )
    }

    fun annotationPayload(author: AuthorKey, id: Uuid7, target: RecordKey, weather: WeatherReading): ByteArray {
        require(target.knownType == RecordType.NOTE) { "Annotations point at notes" }
        require(weather.captured) { "An annotation carries captured weather" }
        return Cbor.encode(
            cborMap {
                header(this, RecordType.WEATHER_ANNOTATION, author, id)
                bytes(A_TARGET_AUTHOR, target.author.bytes())
                bytes(A_TARGET_UUID, target.uuid.toBytes())
                put(A_WEATHER, weather.toCbor())
            },
        )
    }

    /** The content is sanitized and bounded here, so whatever a web page said, the signed bytes are clean. */
    fun linkPreviewPayload(author: AuthorKey, id: Uuid7, target: RecordKey, content: PreviewContent): ByteArray {
        require(target.knownType == RecordType.NOTE) { "Previews point at notes" }
        require(author == target.author) { "Only a note's author can attach a link preview" }
        val c = content.sanitized()
        return Cbor.encode(
            cborMap {
                header(this, RecordType.LINK_PREVIEW, author, id)
                bytes(P_TARGET_AUTHOR, target.author.bytes())
                bytes(P_TARGET_UUID, target.uuid.toBytes())
                text(P_URL, c.url)
                text(P_RESOLVED_URL, c.resolvedUrl)
                uint(P_FETCHED_AT, c.fetchedAtMs)
                text(P_TITLE, c.title)
                text(P_DESCRIPTION, c.description)
                text(P_SITE_NAME, c.siteName)
                c.image?.let { image ->
                    bytes(P_IMAGE_SHA256, Hex.decode(image.sha256))
                    uint(P_IMAGE_BYTES, image.byteSize)
                    uint(P_IMAGE_WIDTH, image.width.toLong())
                    uint(P_IMAGE_HEIGHT, image.height.toLong())
                }
            },
        )
    }

    fun removalPayload(author: AuthorKey, id: Uuid7, target: RecordKey, url: String): ByteArray {
        require(target.knownType == RecordType.NOTE) { "Removals point at notes" }
        require(author == target.author) { "Only a note's author can remove its link previews" }
        require(PreviewContent.isPreviewUrl(url)) { "Not a previewable URL" }
        return Cbor.encode(
            cborMap {
                header(this, RecordType.PREVIEW_REMOVAL, author, id)
                bytes(P_TARGET_AUTHOR, target.author.bytes())
                bytes(P_TARGET_UUID, target.uuid.toBytes())
                text(P_URL, url)
            },
        )
    }

    private fun header(b: CborMapBuilder, type: RecordType, author: AuthorKey, id: Uuid7) {
        b.uint(F_SCHEMA, SCHEMA_VERSION.toLong())
        b.uint(F_TYPE, type.code.toLong())
        b.text(F_KEY_TYPE, KEY_TYPE)
        b.bytes(F_AUTHOR, author.bytes())
        b.bytes(F_UUID, id.toBytes())
    }

    fun signNote(signer: Signer, id: Uuid7, body: NoteBody): VerifiedNote {
        // The wire lists sensors by code; the returned note matches what any reader will decode.
        val canonical = body.copy(sensors = body.sensors.sortedBy { it.code })
        val payload = notePayload(signer.publicKey, id, canonical)
        val record = SignedRecord(RecordType.NOTE, payload, signer.sign(signingPreimage(payload)))
        return VerifiedNote(Note(signer.publicKey, id, SCHEMA_VERSION, canonical), record)
    }

    fun signAnnotation(signer: Signer, id: Uuid7, target: RecordKey, weather: WeatherReading): VerifiedAnnotation {
        val payload = annotationPayload(signer.publicKey, id, target, weather)
        val record = SignedRecord(RecordType.WEATHER_ANNOTATION, payload, signer.sign(signingPreimage(payload)))
        return VerifiedAnnotation(WeatherAnnotation(signer.publicKey, id, SCHEMA_VERSION, target.author, target.uuid, weather), record)
    }

    fun signLinkPreview(signer: Signer, id: Uuid7, target: RecordKey, content: PreviewContent): VerifiedLinkPreview {
        val payload = linkPreviewPayload(signer.publicKey, id, target, content)
        val record = SignedRecord(RecordType.LINK_PREVIEW, payload, signer.sign(signingPreimage(payload)))
        // Read back what was signed, so the returned preview is exactly what every reader sees.
        return decodeUnverified(record) as VerifiedLinkPreview
    }

    fun signRemoval(signer: Signer, id: Uuid7, target: RecordKey, url: String): VerifiedRemoval {
        val payload = removalPayload(signer.publicKey, id, target, url)
        val record = SignedRecord(RecordType.PREVIEW_REMOVAL, payload, signer.sign(signingPreimage(payload)))
        return decodeUnverified(record) as VerifiedRemoval
    }

    /**
     * Checks everything about a received record: canonical CBOR, a type that matches the
     * envelope, the key type, the Ed25519 signature by the author named inside the payload, and
     * for link previews and removals that the signer is the note's author. Records of unknown
     * types get the same envelope, header and signature checks against the exact bytes received.
     */
    fun verify(record: SignedRecord, verifier: SignatureVerifier): VerifiedRecord {
        if (record.signature.size != SIGNATURE_SIZE) throw InvalidRecordException("Signature is ${record.signature.size} bytes, not $SIGNATURE_SIZE")
        val decoded = try {
            decodeUnverified(record)
        } catch (e: CborException) {
            throw InvalidRecordException("Unreadable payload: ${e.message}")
        } catch (e: IllegalArgumentException) {
            throw InvalidRecordException("Invalid payload: ${e.message}")
        }
        val ok = try {
            verifier.verify(decoded.key.author.bytes(), signingPreimage(record.payload), record.signature)
        } catch (e: Exception) {
            false
        }
        val name = decoded.key.knownType?.name ?: "type ${decoded.key.typeCode}"
        if (!ok) throw InvalidRecordException("Bad signature on $name ${decoded.key.uuid} by ${decoded.key.author.shortFingerprint}")
        return decoded
    }

    /** Parses without checking the signature. Use [verify] for anything received. */
    fun decodeUnverified(record: SignedRecord): VerifiedRecord {
        if (record.knownType == null && record.payload.size > MAX_UNKNOWN_PAYLOAD) {
            throw CborException("A record of unknown type ${record.typeCode} is ${record.payload.size} bytes, over $MAX_UNKNOWN_PAYLOAD")
        }
        val map = Cbor.decode(record.payload) as? CborMap ?: throw CborException("A payload is a map")
        val schema = map.requireUint(F_SCHEMA)
        if (schema < 1 || schema > Int.MAX_VALUE) throw CborException("Bad schema version $schema")
        val typeCode = checkTypeCode(map.uint(F_TYPE))
        if (typeCode != record.typeCode) throw CborException("Payload says type $typeCode but the envelope says ${record.typeCode}")
        val keyType = map.requireText(F_KEY_TYPE)
        if (keyType != KEY_TYPE) throw CborException("Unsupported key type $keyType")
        val author = AuthorKey.of(map.requireBytes(F_AUTHOR))
        val id = Uuid7.fromBytes(map.requireBytes(F_UUID))
        return when (RecordType.fromCode(typeCode)) {
            null -> VerifiedUnknown(RecordKey(typeCode, author, id), record)
            RecordType.NOTE -> {
                val text = map.requireText(N_TEXT)
                if (text.length > MAX_TEXT_LENGTH * 4) throw CborException("Note text is too long")
                val sensors = (map.array(N_SENSORS) ?: emptyList()).map {
                    SensorReading.fromCbor(it as? CborMap ?: throw CborException("A sensor reading is a map"))
                }
                val body = NoteBody(
                    text = text,
                    location = LocationReading.fromCbor(map.map(N_LOCATION)),
                    sensors = sensors,
                    battery = BatteryReading.fromCbor(map.map(N_BATTERY)),
                    network = NetworkReading.fromCbor(map.map(N_NETWORK)),
                    weather = WeatherReading.fromCbor(map.map(N_WEATHER)),
                )
                VerifiedNote(Note(author, id, schema.toInt(), body), record)
            }
            RecordType.WEATHER_ANNOTATION -> {
                val weather = WeatherReading.fromCbor(map.requireMap(A_WEATHER))
                if (!weather.captured) throw CborException("An annotation must carry captured weather")
                val annotation = WeatherAnnotation(
                    author = author,
                    id = id,
                    schemaVersion = schema.toInt(),
                    targetAuthor = AuthorKey.of(map.requireBytes(A_TARGET_AUTHOR)),
                    targetId = Uuid7.fromBytes(map.requireBytes(A_TARGET_UUID)),
                    weather = weather,
                )
                VerifiedAnnotation(annotation, record)
            }
            RecordType.LINK_PREVIEW -> {
                val targetAuthor = requireNoteAuthor(author, map)
                val preview = LinkPreview(author, id, schema.toInt(), targetAuthor, Uuid7.fromBytes(map.requireBytes(P_TARGET_UUID)), previewContent(map))
                VerifiedLinkPreview(preview, record)
            }
            RecordType.PREVIEW_REMOVAL -> {
                val targetAuthor = requireNoteAuthor(author, map)
                val url = previewUrl(map.requireText(P_URL), "url")
                VerifiedRemoval(PreviewRemoval(author, id, schema.toInt(), targetAuthor, Uuid7.fromBytes(map.requireBytes(P_TARGET_UUID)), url), record)
            }
        }
    }

    /** Previews and removals are the note author's alone; anyone else's are refused outright. */
    private fun requireNoteAuthor(author: AuthorKey, map: CborMap): AuthorKey {
        val target = AuthorKey.of(map.requireBytes(P_TARGET_AUTHOR))
        if (target != author) throw InvalidRecordException("Only the note's author may sign previews or removals for it (signer ${author.shortFingerprint}, note by ${target.shortFingerprint})")
        return target
    }

    private fun previewUrl(url: String, field: String): String {
        if (url.length > PreviewContent.MAX_URL) throw CborException("The preview's $field is longer than ${PreviewContent.MAX_URL} characters")
        if (!PreviewContent.isPreviewUrl(url)) throw CborException("The preview's $field is not an https:// URL")
        return url
    }

    private fun boundedText(map: CborMap, key: Int, max: Int, name: String): String? {
        val raw = map.text(key) ?: return null
        if (raw.length > max) throw CborException("The preview's $name is longer than $max characters")
        // Sanitized again on the way in: signed text from someone else is still untrusted.
        return TextSanitizer.clean(raw, max)
    }

    private fun previewContent(map: CborMap): PreviewContent {
        val url = previewUrl(map.requireText(P_URL), "url")
        val resolved = map.text(P_RESOLVED_URL)?.let { previewUrl(it, "resolved url") }
        val imageFields = listOf(P_IMAGE_SHA256, P_IMAGE_BYTES, P_IMAGE_WIDTH, P_IMAGE_HEIGHT).count { it in map }
        if (imageFields != 0 && imageFields != 4) throw CborException("A preview's image fields come all together or not at all")
        val image = if (imageFields == 4) {
            val sha = map.requireBytes(P_IMAGE_SHA256)
            if (sha.size != 32) throw CborException("An image hash is 32 bytes")
            val size = map.requireUint(P_IMAGE_BYTES)
            val width = map.requireUint(P_IMAGE_WIDTH)
            val height = map.requireUint(P_IMAGE_HEIGHT)
            if (size !in 1..PreviewImage.MAX_BYTES.toLong()) throw CborException("Image size $size is out of range")
            if (width !in 1..PreviewImage.MAX_SIDE.toLong() || height !in 1..PreviewImage.MAX_SIDE.toLong()) throw CborException("Image dimensions are out of range")
            PreviewImage(Hex.encode(sha), size, width.toInt(), height.toInt())
        } else {
            null
        }
        return PreviewContent(
            url = url,
            resolvedUrl = resolved,
            fetchedAtMs = map.requireUint(P_FETCHED_AT),
            title = boundedText(map, P_TITLE, PreviewContent.MAX_TITLE, "title"),
            description = boundedText(map, P_DESCRIPTION, PreviewContent.MAX_DESCRIPTION, "description"),
            siteName = boundedText(map, P_SITE_NAME, PreviewContent.MAX_SITE_NAME, "site name"),
            image = image,
        )
    }
}

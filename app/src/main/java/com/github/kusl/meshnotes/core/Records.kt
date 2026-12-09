package com.github.kusl.meshnotes.core

/** The two kinds of signed record. [code] is the wire value. */
enum class RecordType(val code: Int) {
    NOTE(1),
    WEATHER_ANNOTATION(2),
    ;

    companion object {
        fun fromCode(code: Long?): RecordType? = entries.firstOrNull { it.code.toLong() == code }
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

/** How every record is identified, in sync manifests and in the database. */
data class RecordKey(val type: RecordType, val author: AuthorKey, val uuid: Uuid7)

/**
 * A record exactly as it travels: its type, the canonical CBOR payload and the Ed25519 signature
 * over [Records.signingPreimage] of that payload. Relays pass these on byte for byte.
 */
class SignedRecord(val type: RecordType, val payload: ByteArray, val signature: ByteArray) {
    override fun equals(other: Any?): Boolean =
        other is SignedRecord && other.type == type && other.payload.contentEquals(payload) && other.signature.contentEquals(signature)

    override fun hashCode(): Int = (type.hashCode() * 31 + payload.contentHashCode()) * 31 + signature.contentHashCode()

    override fun toString(): String = "SignedRecord($type, ${payload.size} bytes)"

    fun toCbor(): CborMap = cborMap {
        uint(0, type.code.toLong())
        bytes(1, payload)
        bytes(2, signature)
    }

    companion object {
        fun fromCbor(item: CborItem): SignedRecord {
            val map = item as? CborMap ?: throw CborException("A record is a map")
            val type = RecordType.fromCode(map.uint(0)) ?: throw CborException("Unknown record type ${map.uint(0)}")
            return SignedRecord(type, map.requireBytes(1), map.requireBytes(2))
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
 * Encoding, signing and verification of both record types. The field maps are documented in
 * docs/wire-format.md; the keys here must never be renumbered.
 */
object Records {
    const val SCHEMA_VERSION = 1
    const val KEY_TYPE = "ED25519"
    const val SIGNATURE_SIZE = 64
    const val MAX_TEXT_LENGTH = 10_000

    /** Domain separation: a Mesh Notes signature can't be replayed as a signature over anything else. */
    private val CONTEXT = "MeshNotes/v1/record\u0000".encodeToByteArray()

    // Fields shared by both payloads.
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

    fun signingPreimage(payload: ByteArray): ByteArray = CONTEXT + payload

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
        require(target.type == RecordType.NOTE) { "Annotations point at notes" }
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

    /**
     * Checks everything about a received record: canonical CBOR, a known type that matches the
     * envelope, the key type, and the Ed25519 signature by the author named inside the payload.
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
        if (!ok) throw InvalidRecordException("Bad signature on ${decoded.key.type} ${decoded.key.uuid} by ${decoded.key.author.shortFingerprint}")
        return decoded
    }

    /** Parses without checking the signature. Use [verify] for anything received. */
    fun decodeUnverified(record: SignedRecord): VerifiedRecord {
        val map = Cbor.decode(record.payload) as? CborMap ?: throw CborException("A payload is a map")
        val schema = map.requireUint(F_SCHEMA)
        if (schema < 1 || schema > Int.MAX_VALUE) throw CborException("Bad schema version $schema")
        val type = RecordType.fromCode(map.uint(F_TYPE)) ?: throw CborException("Unknown record type")
        if (type != record.type) throw CborException("Payload says $type but the envelope says ${record.type}")
        val keyType = map.requireText(F_KEY_TYPE)
        if (keyType != KEY_TYPE) throw CborException("Unsupported key type $keyType")
        val author = AuthorKey.of(map.requireBytes(F_AUTHOR))
        val id = Uuid7.fromBytes(map.requireBytes(F_UUID))
        return when (type) {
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
        }
    }
}

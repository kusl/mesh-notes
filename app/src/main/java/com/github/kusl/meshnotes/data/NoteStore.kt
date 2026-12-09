package com.github.kusl.meshnotes.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.database.sqlite.SQLiteStatement
import com.github.kusl.meshnotes.core.AuthorKey
import com.github.kusl.meshnotes.core.Logger
import com.github.kusl.meshnotes.core.Note
import com.github.kusl.meshnotes.core.RecordKey
import com.github.kusl.meshnotes.core.RecordType
import com.github.kusl.meshnotes.core.Records
import com.github.kusl.meshnotes.core.SignedRecord
import com.github.kusl.meshnotes.core.Uuid7
import com.github.kusl.meshnotes.core.VerifiedAnnotation
import com.github.kusl.meshnotes.core.VerifiedNote
import com.github.kusl.meshnotes.core.VerifiedRecord
import com.github.kusl.meshnotes.core.WeatherAnnotation
import java.nio.ByteBuffer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/** How a record reached this phone. */
enum class Origin(val code: Int, val label: String) {
    WRITTEN_HERE(0, "Written on this phone"),
    MESH(1, "Received over the mesh"),
    IMPORTED(2, "Imported from a bundle"),
    ;

    companion object {
        fun fromCode(code: Int) = entries.firstOrNull { it.code == code } ?: MESH
    }
}

/** Which authors the feed shows. [authors] null means everyone. */
data class FeedQuery(val search: String = "", val authors: Set<AuthorKey>? = null)

/** Where a feed page ends: the last note's sort key. */
data class FeedCursor(val createdAtMs: Long, val uuid: Uuid7, val author: AuthorKey)

data class FeedItem(
    val note: Note,
    val receivedAtMs: Long,
    val origin: Origin,
    /** A late weather lookup, when the note didn't capture weather itself. */
    val lateWeather: WeatherAnnotation?,
) {
    val cursor: FeedCursor get() = FeedCursor(note.createdAtMs, note.id, note.author)
}

data class StoredNote(
    val note: Note,
    val record: SignedRecord,
    val receivedAtMs: Long,
    val origin: Origin,
    val annotations: List<VerifiedAnnotation>,
)

data class AuthorSummary(val author: AuthorKey, val nickname: String?, val notes: Int)

data class InsertResult(val added: Int, val duplicates: Int)

data class StoreCounts(val notes: Long, val annotations: Long, val pendingWeather: Long)

/** A note waiting for a late weather lookup. */
data class WeatherJob(val target: RecordKey, val latitude: Double, val longitude: Double, val createdAtMs: Long, val attempts: Int)

/**
 * Every note and weather annotation this phone has written or received, forever, in a private
 * SQLite database (`notes.db`). Records are append-only: there is no update and no delete.
 *
 * Normalized so that columns are rarely null: the signed payload is the source of truth, and
 * `notes`, `note_sensors` and `weather_annotations` hold what the screens query. Writes go
 * through one thread; write-ahead logging lets reads run alongside.
 *
 * Author keys are 32-byte BLOBs. In SQL they appear as `X'…'` literals built from
 * [AuthorKey.hex], which is validated hex, and numbers are formatted by this class, so the only
 * bound string is the search text.
 */
class NoteStore(context: Context) : SQLiteOpenHelper(context, NAME, null, VERSION) {

    private val log = Logger("NoteStore")
    private val writer = Dispatchers.IO.limitedParallelism(1)
    private val _changes = MutableStateFlow(0L)
    private val _aliases = MutableStateFlow<Map<AuthorKey, String>>(emptyMap())

    init {
        setWriteAheadLoggingEnabled(true)
    }

    /** Goes up whenever records are added, so lists know to refresh. */
    val changes: StateFlow<Long> = _changes.asStateFlow()

    /** Local nicknames for authors. Never shared. */
    val aliases: StateFlow<Map<AuthorKey, String>> = _aliases.asStateFlow()

    override fun onCreate(db: SQLiteDatabase) {
        log.i { "Creating the notes database" }
        db.execSQL(
            """
            CREATE TABLE notes (
                author BLOB NOT NULL,
                uuid_hi INTEGER NOT NULL,
                uuid_lo INTEGER NOT NULL,
                created_at_ms INTEGER NOT NULL,
                text TEXT NOT NULL,
                payload BLOB NOT NULL,
                signature BLOB NOT NULL,
                received_at_ms INTEGER NOT NULL,
                origin INTEGER NOT NULL,
                captured_count INTEGER NOT NULL,
                location_status INTEGER NOT NULL,
                weather_status INTEGER NOT NULL,
                PRIMARY KEY (author, uuid_hi, uuid_lo)
            )
            """.trimIndent(),
        )
        // UUIDv7 creation order, newest first, whenever the note arrived; author breaks exact ties.
        db.execSQL("CREATE INDEX notes_feed ON notes (created_at_ms DESC, uuid_hi DESC, uuid_lo DESC, author DESC)")
        db.execSQL("CREATE INDEX notes_by_author ON notes (author, created_at_ms DESC, uuid_hi DESC, uuid_lo DESC)")
        db.execSQL(
            """
            CREATE TABLE note_sensors (
                author BLOB NOT NULL,
                uuid_hi INTEGER NOT NULL,
                uuid_lo INTEGER NOT NULL,
                sensor INTEGER NOT NULL,
                status INTEGER NOT NULL,
                value_count INTEGER NOT NULL,
                vals BLOB NOT NULL,
                PRIMARY KEY (author, uuid_hi, uuid_lo, sensor)
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE weather_annotations (
                author BLOB NOT NULL,
                uuid_hi INTEGER NOT NULL,
                uuid_lo INTEGER NOT NULL,
                target_author BLOB NOT NULL,
                target_hi INTEGER NOT NULL,
                target_lo INTEGER NOT NULL,
                observed_at_ms INTEGER NOT NULL,
                fetched_at_ms INTEGER NOT NULL,
                payload BLOB NOT NULL,
                signature BLOB NOT NULL,
                received_at_ms INTEGER NOT NULL,
                origin INTEGER NOT NULL,
                PRIMARY KEY (author, uuid_hi, uuid_lo)
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX annotations_by_target ON weather_annotations (target_author, target_hi, target_lo)")
        db.execSQL(
            """
            CREATE TABLE weather_queue (
                author BLOB NOT NULL,
                uuid_hi INTEGER NOT NULL,
                uuid_lo INTEGER NOT NULL,
                latitude REAL NOT NULL,
                longitude REAL NOT NULL,
                created_at_ms INTEGER NOT NULL,
                attempts INTEGER NOT NULL,
                next_attempt_at_ms INTEGER NOT NULL,
                last_error TEXT NOT NULL,
                PRIMARY KEY (author, uuid_hi, uuid_lo)
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE TABLE author_aliases (author BLOB PRIMARY KEY NOT NULL, nickname TEXT NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Version 1 is the only schema so far. Future versions migrate here and never drop records.
        log.w { "No migration from $oldVersion to $newVersion" }
    }

    /** Loads the nicknames. Call once at start-up. */
    suspend fun start() {
        withContext(writer) { reloadAliases(readableDatabase) }
    }

    // ---- Records ----

    /** Adds every record not already here. Records are matched by (type, author, uuid). */
    suspend fun insert(records: List<VerifiedRecord>, origin: Origin, nowMs: Long = System.currentTimeMillis()): InsertResult = withContext(writer) {
        if (records.isEmpty()) return@withContext InsertResult(0, 0)
        val db = writableDatabase
        var added = 0
        db.beginTransactionNonExclusive()
        try {
            val noteStmt = db.compileStatement(INSERT_NOTE)
            val sensorStmt = db.compileStatement(INSERT_SENSOR)
            val annotationStmt = db.compileStatement(INSERT_ANNOTATION)
            try {
                for (r in records) {
                    val inserted = when (r) {
                        is VerifiedNote -> insertNote(noteStmt, sensorStmt, r, origin, nowMs)
                        is VerifiedAnnotation -> insertAnnotation(annotationStmt, r, origin, nowMs)
                    }
                    if (inserted) {
                        added++
                        // The note author's own late annotation (perhaps from their other phone) ends a pending lookup.
                        if (r is VerifiedAnnotation && r.annotation.author == r.annotation.targetAuthor) deleteQueued(db, r.annotation.target)
                    }
                }
            } finally {
                noteStmt.close()
                sensorStmt.close()
                annotationStmt.close()
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        if (added > 0) _changes.value++
        log.d { "Stored $added of ${records.size} records from ${origin.name}" }
        InsertResult(added, records.size - added)
    }

    private fun insertNote(stmt: SQLiteStatement, sensorStmt: SQLiteStatement, v: VerifiedNote, origin: Origin, nowMs: Long): Boolean {
        val note = v.note
        stmt.clearBindings()
        stmt.bindBlob(1, note.author.bytes())
        stmt.bindLong(2, note.id.msb)
        stmt.bindLong(3, note.id.lsb)
        stmt.bindLong(4, note.createdAtMs)
        stmt.bindString(5, note.body.text)
        stmt.bindBlob(6, v.record.payload)
        stmt.bindBlob(7, v.record.signature)
        stmt.bindLong(8, nowMs)
        stmt.bindLong(9, origin.code.toLong())
        stmt.bindLong(10, note.body.capturedCount.toLong())
        stmt.bindLong(11, note.body.location.status.code.toLong())
        stmt.bindLong(12, note.body.weather.status.code.toLong())
        if (stmt.executeInsert() == -1L) return false
        for (s in note.body.sensors.distinctBy { it.code }) {
            sensorStmt.clearBindings()
            sensorStmt.bindBlob(1, note.author.bytes())
            sensorStmt.bindLong(2, note.id.msb)
            sensorStmt.bindLong(3, note.id.lsb)
            sensorStmt.bindLong(4, s.code.toLong())
            sensorStmt.bindLong(5, s.status.code.toLong())
            sensorStmt.bindLong(6, s.values.size.toLong())
            sensorStmt.bindBlob(7, ByteBuffer.allocate(s.values.size * 8).apply { s.values.forEach { putDouble(it) } }.array())
            sensorStmt.executeInsert()
        }
        return true
    }

    private fun insertAnnotation(stmt: SQLiteStatement, v: VerifiedAnnotation, origin: Origin, nowMs: Long): Boolean {
        val a = v.annotation
        stmt.clearBindings()
        stmt.bindBlob(1, a.author.bytes())
        stmt.bindLong(2, a.id.msb)
        stmt.bindLong(3, a.id.lsb)
        stmt.bindBlob(4, a.targetAuthor.bytes())
        stmt.bindLong(5, a.targetId.msb)
        stmt.bindLong(6, a.targetId.lsb)
        stmt.bindLong(7, a.weather.observedAtMs ?: 0)
        stmt.bindLong(8, a.weather.fetchedAtMs ?: 0)
        stmt.bindBlob(9, v.record.payload)
        stmt.bindBlob(10, v.record.signature)
        stmt.bindLong(11, nowMs)
        stmt.bindLong(12, origin.code.toLong())
        return stmt.executeInsert() != -1L
    }

    /** Newest first by creation time. Pass the cursor of the last item you have for the next page. */
    suspend fun feedPage(query: FeedQuery, after: FeedCursor?, limit: Int = PAGE): List<FeedItem> = withContext(Dispatchers.IO) {
        val where = ArrayList<String>()
        val args = ArrayList<String>()
        query.authors?.let { authors ->
            if (authors.isEmpty()) return@withContext emptyList()
            where += "author IN (${authors.joinToString(",") { blob(it) }})"
        }
        val search = query.search.trim()
        if (search.isNotEmpty()) {
            where += "text LIKE ? ESCAPE '\\'"
            args += "%" + search.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
        }
        if (after != null) {
            // Expanded rather than a row value, which old SQLite builds lack.
            val t = after.createdAtMs
            val hi = after.uuid.msb
            val lo = after.uuid.lsb
            where += "(created_at_ms < $t OR (created_at_ms = $t AND (uuid_hi < $hi OR (uuid_hi = $hi AND " +
                "(uuid_lo < $lo OR (uuid_lo = $lo AND author < ${blob(after.author)}))))))"
        }
        val sql = buildString {
            append("SELECT payload, signature, received_at_ms, origin FROM notes")
            if (where.isNotEmpty()) append(" WHERE ").append(where.joinToString(" AND "))
            append(" ORDER BY created_at_ms DESC, uuid_hi DESC, uuid_lo DESC, author DESC LIMIT ").append(limit)
        }
        val rows = readableDatabase.rawQuery(sql, args.toTypedArray()).use { c ->
            buildList {
                while (c.moveToNext()) {
                    val note = decodeNote(c.getBlob(0), c.getBlob(1)) ?: continue
                    add(Triple(note, c.getLong(2), Origin.fromCode(c.getInt(3))))
                }
            }
        }
        val needWeather = rows.map { it.first }.filter { !it.body.weather.captured }
        val late = latestAnnotations(needWeather)
        rows.map { (note, received, origin) -> FeedItem(note, received, origin, late[note.key]) }
    }

    /** One annotation per note: the note author's own if there is one, else the most recently fetched. */
    private fun latestAnnotations(notes: List<Note>): Map<RecordKey, WeatherAnnotation> {
        if (notes.isEmpty()) return emptyMap()
        val clause = notes.joinToString(" OR ") { "(target_author = ${blob(it.author)} AND target_hi = ${it.id.msb} AND target_lo = ${it.id.lsb})" }
        val out = HashMap<RecordKey, WeatherAnnotation>()
        readableDatabase.rawQuery("SELECT payload, signature FROM weather_annotations WHERE $clause ORDER BY fetched_at_ms DESC", null).use { c ->
            while (c.moveToNext()) {
                val a = decodeAnnotation(c.getBlob(0), c.getBlob(1)) ?: continue
                val current = out[a.target]
                if (current == null || (a.author == a.targetAuthor && current.author != current.targetAuthor)) out[a.target] = a
            }
        }
        return out
    }

    suspend fun findNote(author: AuthorKey, uuid: Uuid7): StoredNote? = withContext(Dispatchers.IO) {
        val db = readableDatabase
        val row = db.rawQuery(
            "SELECT payload, signature, received_at_ms, origin FROM notes WHERE author = ${blob(author)} AND uuid_hi = ${uuid.msb} AND uuid_lo = ${uuid.lsb}",
            null,
        ).use { c -> if (c.moveToFirst()) Triple(SignedRecord(RecordType.NOTE, c.getBlob(0), c.getBlob(1)), c.getLong(2), Origin.fromCode(c.getInt(3))) else null }
            ?: return@withContext null
        val note = (decode(row.first) as? VerifiedNote)?.note ?: return@withContext null
        StoredNote(note, row.first, row.second, row.third, annotationsFor(note.key))
    }

    suspend fun annotationsFor(target: RecordKey): List<VerifiedAnnotation> = withContext(Dispatchers.IO) {
        readableDatabase.rawQuery(
            "SELECT payload, signature FROM weather_annotations WHERE target_author = ${blob(target.author)} " +
                "AND target_hi = ${target.uuid.msb} AND target_lo = ${target.uuid.lsb} ORDER BY fetched_at_ms",
            null,
        ).use { c ->
            buildList {
                while (c.moveToNext()) (decode(SignedRecord(RecordType.WEATHER_ANNOTATION, c.getBlob(0), c.getBlob(1))) as? VerifiedAnnotation)?.let(::add)
            }
        }
    }

    /** Every record key held, for a sync manifest. */
    suspend fun keys(): Set<RecordKey> = withContext(Dispatchers.IO) {
        val out = HashSet<RecordKey>()
        val db = readableDatabase
        for ((table, type) in listOf("notes" to RecordType.NOTE, "weather_annotations" to RecordType.WEATHER_ANNOTATION)) {
            db.rawQuery("SELECT author, uuid_hi, uuid_lo FROM $table", null).use { c ->
                while (c.moveToNext()) {
                    try {
                        out += RecordKey(type, AuthorKey.of(c.getBlob(0)), Uuid7(c.getLong(1), c.getLong(2)))
                    } catch (e: IllegalArgumentException) {
                        log.w(e) { "Skipping an unreadable key in $table" }
                    }
                }
            }
        }
        out
    }

    /** The signed records for [keys], in the order given; keys not held are skipped. */
    suspend fun records(keys: List<RecordKey>): List<SignedRecord> = withContext(Dispatchers.IO) {
        val db = readableDatabase
        keys.mapNotNull { key ->
            val table = if (key.type == RecordType.NOTE) "notes" else "weather_annotations"
            db.rawQuery(
                "SELECT payload, signature FROM $table WHERE author = ${blob(key.author)} AND uuid_hi = ${key.uuid.msb} AND uuid_lo = ${key.uuid.lsb}",
                null,
            ).use { c -> if (c.moveToFirst()) SignedRecord(key.type, c.getBlob(0), c.getBlob(1)) else null }
        }
    }

    /** Everything, notes first then annotations, each oldest first: a full bundle export. */
    suspend fun allRecords(): List<SignedRecord> = withContext(Dispatchers.IO) {
        val db = readableDatabase
        buildList {
            db.rawQuery("SELECT payload, signature FROM notes ORDER BY created_at_ms, uuid_hi, uuid_lo", null).use { c ->
                while (c.moveToNext()) add(SignedRecord(RecordType.NOTE, c.getBlob(0), c.getBlob(1)))
            }
            db.rawQuery("SELECT payload, signature FROM weather_annotations ORDER BY fetched_at_ms, uuid_hi, uuid_lo", null).use { c ->
                while (c.moveToNext()) add(SignedRecord(RecordType.WEATHER_ANNOTATION, c.getBlob(0), c.getBlob(1)))
            }
        }
    }

    suspend fun counts(): StoreCounts = withContext(Dispatchers.IO) {
        val db = readableDatabase
        fun count(sql: String) = db.rawQuery(sql, null).use { if (it.moveToFirst()) it.getLong(0) else 0 }
        StoreCounts(count("SELECT COUNT(*) FROM notes"), count("SELECT COUNT(*) FROM weather_annotations"), count("SELECT COUNT(*) FROM weather_queue"))
    }

    /** Authors with at least one note here, most prolific first, with their local nicknames. */
    suspend fun authors(): List<AuthorSummary> = withContext(Dispatchers.IO) {
        val names = _aliases.value
        readableDatabase.rawQuery("SELECT author, COUNT(*) AS n FROM notes GROUP BY author ORDER BY n DESC", null).use { c ->
            buildList {
                while (c.moveToNext()) {
                    val author = runCatching { AuthorKey.of(c.getBlob(0)) }.getOrNull() ?: continue
                    add(AuthorSummary(author, names[author], c.getInt(1)))
                }
            }
        }
    }

    /** Sensor rows for a note, as stored: (sensor code, status code, values). */
    suspend fun sensorRows(key: RecordKey): List<Triple<Int, Int, DoubleArray>> = withContext(Dispatchers.IO) {
        readableDatabase.rawQuery(
            "SELECT sensor, status, value_count, vals FROM note_sensors WHERE author = ${blob(key.author)} " +
                "AND uuid_hi = ${key.uuid.msb} AND uuid_lo = ${key.uuid.lsb} ORDER BY sensor",
            null,
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    val buffer = ByteBuffer.wrap(c.getBlob(3))
                    add(Triple(c.getInt(0), c.getInt(1), DoubleArray(c.getInt(2)) { buffer.getDouble() }))
                }
            }
        }
    }

    // ---- Nicknames ----

    /** Sets or, with a blank [nickname], removes a local nickname. */
    suspend fun setAlias(author: AuthorKey, nickname: String?) {
        withContext(writer) {
            val db = writableDatabase
            val name = nickname?.trim().orEmpty().take(MAX_NICKNAME)
            if (name.isEmpty()) {
                db.execSQL("DELETE FROM author_aliases WHERE author = ${blob(author)}")
            } else {
                db.compileStatement("INSERT OR REPLACE INTO author_aliases (author, nickname) VALUES (?, ?)").use {
                    it.bindBlob(1, author.bytes())
                    it.bindString(2, name)
                    it.executeInsert()
                }
            }
            reloadAliases(db)
            log.i { "Nickname for ${author.shortFingerprint} ${if (name.isEmpty()) "removed" else "set"}" }
        }
    }

    private fun reloadAliases(db: SQLiteDatabase) {
        _aliases.value = db.rawQuery("SELECT author, nickname FROM author_aliases", null).use { c ->
            buildMap {
                while (c.moveToNext()) runCatching { AuthorKey.of(c.getBlob(0)) }.getOrNull()?.let { put(it, c.getString(1)) }
            }
        }
    }

    // ---- Late weather queue ----

    suspend fun enqueueWeather(target: RecordKey, latitude: Double, longitude: Double, createdAtMs: Long, nowMs: Long = System.currentTimeMillis()) {
        withContext(writer) {
            writableDatabase.compileStatement(
                "INSERT OR IGNORE INTO weather_queue (author, uuid_hi, uuid_lo, latitude, longitude, created_at_ms, attempts, next_attempt_at_ms, last_error) " +
                    "VALUES (?, ?, ?, ?, ?, ?, 0, ?, '')",
            ).use {
                it.bindBlob(1, target.author.bytes())
                it.bindLong(2, target.uuid.msb)
                it.bindLong(3, target.uuid.lsb)
                it.bindDouble(4, latitude)
                it.bindDouble(5, longitude)
                it.bindLong(6, createdAtMs)
                it.bindLong(7, nowMs)
                it.executeInsert()
            }
            log.i { "Queued a late weather lookup for note ${target.uuid}" }
        }
    }

    suspend fun dueWeather(nowMs: Long, limit: Int = 20): List<WeatherJob> = withContext(Dispatchers.IO) {
        readableDatabase.rawQuery(
            "SELECT author, uuid_hi, uuid_lo, latitude, longitude, created_at_ms, attempts FROM weather_queue " +
                "WHERE next_attempt_at_ms <= $nowMs ORDER BY next_attempt_at_ms LIMIT $limit",
            null,
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    val key = runCatching { RecordKey(RecordType.NOTE, AuthorKey.of(c.getBlob(0)), Uuid7(c.getLong(1), c.getLong(2))) }.getOrNull() ?: continue
                    add(WeatherJob(key, c.getDouble(3), c.getDouble(4), c.getLong(5), c.getInt(6)))
                }
            }
        }
    }

    suspend fun weatherAttemptFailed(job: WeatherJob, nextAttemptAtMs: Long, error: String) {
        withContext(writer) {
            writableDatabase.compileStatement(
                "UPDATE weather_queue SET attempts = attempts + 1, next_attempt_at_ms = ?, last_error = ? " +
                    "WHERE author = ? AND uuid_hi = ? AND uuid_lo = ?",
            ).use {
                it.bindLong(1, nextAttemptAtMs)
                it.bindString(2, error.take(500))
                it.bindBlob(3, job.target.author.bytes())
                it.bindLong(4, job.target.uuid.msb)
                it.bindLong(5, job.target.uuid.lsb)
                it.executeUpdateDelete()
            }
        }
    }

    suspend fun removeWeather(target: RecordKey) {
        withContext(writer) { deleteQueued(writableDatabase, target) }
    }

    private fun deleteQueued(db: SQLiteDatabase, target: RecordKey) {
        db.execSQL("DELETE FROM weather_queue WHERE author = ${blob(target.author)} AND uuid_hi = ${target.uuid.msb} AND uuid_lo = ${target.uuid.lsb}")
    }

    // ---- Decoding ----

    // Every stored record was verified before it was inserted; reading back only parses it.
    private fun decode(record: SignedRecord): VerifiedRecord? = try {
        Records.decodeUnverified(record)
    } catch (e: Exception) {
        log.w(e) { "Skipping an unreadable stored ${record.type}" }
        null
    }

    private fun decodeNote(payload: ByteArray, signature: ByteArray): Note? =
        (decode(SignedRecord(RecordType.NOTE, payload, signature)) as? VerifiedNote)?.note

    private fun decodeAnnotation(payload: ByteArray, signature: ByteArray): WeatherAnnotation? =
        (decode(SignedRecord(RecordType.WEATHER_ANNOTATION, payload, signature)) as? VerifiedAnnotation)?.annotation

    private fun blob(author: AuthorKey) = "X'${author.hex}'"

    companion object {
        const val NAME = "notes.db"
        const val PAGE = 50
        const val MAX_NICKNAME = 40
        private const val VERSION = 1
        private const val INSERT_NOTE =
            "INSERT OR IGNORE INTO notes (author, uuid_hi, uuid_lo, created_at_ms, text, payload, signature, received_at_ms, origin, " +
                "captured_count, location_status, weather_status) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
        private const val INSERT_SENSOR =
            "INSERT OR IGNORE INTO note_sensors (author, uuid_hi, uuid_lo, sensor, status, value_count, vals) VALUES (?, ?, ?, ?, ?, ?, ?)"
        private const val INSERT_ANNOTATION =
            "INSERT OR IGNORE INTO weather_annotations (author, uuid_hi, uuid_lo, target_author, target_hi, target_lo, observed_at_ms, " +
                "fetched_at_ms, payload, signature, received_at_ms, origin) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
    }
}

package com.github.kusl.meshnotes.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.database.sqlite.SQLiteStatement
import com.github.kusl.meshnotes.core.AuthorKey
import com.github.kusl.meshnotes.core.LinkPreview
import com.github.kusl.meshnotes.core.Logger
import com.github.kusl.meshnotes.core.Note
import com.github.kusl.meshnotes.core.PreviewResolver
import com.github.kusl.meshnotes.core.RecordKey
import com.github.kusl.meshnotes.core.RecordType
import com.github.kusl.meshnotes.core.Records
import com.github.kusl.meshnotes.core.SignedRecord
import com.github.kusl.meshnotes.core.Uuid7
import com.github.kusl.meshnotes.core.VerifiedAnnotation
import com.github.kusl.meshnotes.core.VerifiedLinkPreview
import com.github.kusl.meshnotes.core.VerifiedNote
import com.github.kusl.meshnotes.core.VerifiedRecord
import com.github.kusl.meshnotes.core.VerifiedRemoval
import com.github.kusl.meshnotes.core.VerifiedUnknown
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
    BRIDGE(3, "Received over the internet bridge"),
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
    /** The active preview card for each previewed link, in the order the links appear. */
    val previews: List<LinkPreview> = emptyList(),
) {
    val cursor: FeedCursor get() = FeedCursor(note.createdAtMs, note.id, note.author)
}

data class StoredNote(
    val note: Note,
    val record: SignedRecord,
    val receivedAtMs: Long,
    val origin: Origin,
    val annotations: List<VerifiedAnnotation>,
    /** Every preview and removal the note's author signed for it, active or not, as a bundle carries them. */
    val previewRecords: List<VerifiedLinkPreview> = emptyList(),
    val removals: List<VerifiedRemoval> = emptyList(),
) {
    /** One card per link: see [PreviewResolver]. */
    val activePreviews: List<LinkPreview>
        get() = PreviewResolver.active(note.key, previewRecords.map { it.preview }, removals.map { it.removal }, note.body.text)
}

data class AuthorSummary(val author: AuthorKey, val nickname: String?, val notes: Int)

/** [overCap] records of unknown types were refused because their storage budget is full. */
data class InsertResult(val added: Int, val duplicates: Int, val overCap: Int = 0)

data class StoreCounts(
    val notes: Long,
    val annotations: Long,
    val pendingWeather: Long,
    val previews: Long = 0,
    val removals: Long = 0,
    val unknown: Long = 0,
    val pendingPreviews: Long = 0,
) {
    val records: Long get() = notes + annotations + previews + removals + unknown
}

/** A link on one of this phone's own notes, waiting for its preview to be fetched. */
data class PreviewJob(val target: RecordKey, val url: String, val attempts: Int)

/** A thumbnail this phone knows of: [cached] is false once evicted or never downloaded. */
data class BlobRow(val sha256: String, val byteSize: Long, val lastAccessedAtMs: Long, val cached: Boolean)

/** A note waiting for a late weather lookup. */
data class WeatherJob(val target: RecordKey, val latitude: Double, val longitude: Double, val createdAtMs: Long, val attempts: Int)

/**
 * Every record this phone has written or received, forever, in a private SQLite database
 * (`notes.db`): notes, weather annotations, link previews, preview removals, and records of types
 * this version doesn't know (kept byte for byte to relay). Records are append-only: there is no
 * update and no delete. Version 2 added the preview tables and version 3 the bridge's
 * bookkeeping ([BridgeLedger]), without touching what was there.
 *
 * Normalized so that columns are rarely null: the signed payload is the source of truth, and
 * `notes`, `note_sensors` and `weather_annotations` hold what the screens query. Writes go
 * through one thread; write-ahead logging lets reads run alongside.
 *
 * Author keys are 32-byte BLOBs. In SQL they appear as `X'…'` literals built from
 * [AuthorKey.hex], which is validated hex, and numbers are formatted by this class, so the only
 * bound string is the search text.
 */
class NoteStore(
    context: Context,
    name: String = NAME,
    private val maxUnknownRecords: Long = MAX_UNKNOWN_RECORDS,
    private val maxUnknownBytes: Long = MAX_UNKNOWN_BYTES,
) : SQLiteOpenHelper(context, name, null, VERSION) {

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
        createVersion2(db)
        createVersion3(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Additive only: every existing table and row stays exactly as it was.
        if (oldVersion < 2) {
            log.i { "Upgrading the notes database from $oldVersion to 2: adding link preview tables" }
            createVersion2(db)
        }
        if (oldVersion < 3) {
            log.i { "Upgrading the notes database from $oldVersion to 3: adding bridge tables" }
            createVersion3(db)
        }
    }

    private fun createVersion2(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS link_previews (
                author BLOB NOT NULL,
                uuid_hi INTEGER NOT NULL,
                uuid_lo INTEGER NOT NULL,
                target_author BLOB NOT NULL,
                target_hi INTEGER NOT NULL,
                target_lo INTEGER NOT NULL,
                url TEXT NOT NULL,
                fetched_at_ms INTEGER NOT NULL,
                image_sha256 TEXT,
                payload BLOB NOT NULL,
                signature BLOB NOT NULL,
                received_at_ms INTEGER NOT NULL,
                origin INTEGER NOT NULL,
                PRIMARY KEY (author, uuid_hi, uuid_lo)
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS previews_by_target ON link_previews (target_author, target_hi, target_lo)")
        db.execSQL("CREATE INDEX IF NOT EXISTS previews_by_image ON link_previews (image_sha256)")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS preview_removals (
                author BLOB NOT NULL,
                uuid_hi INTEGER NOT NULL,
                uuid_lo INTEGER NOT NULL,
                target_author BLOB NOT NULL,
                target_hi INTEGER NOT NULL,
                target_lo INTEGER NOT NULL,
                url TEXT NOT NULL,
                payload BLOB NOT NULL,
                signature BLOB NOT NULL,
                received_at_ms INTEGER NOT NULL,
                origin INTEGER NOT NULL,
                PRIMARY KEY (author, uuid_hi, uuid_lo)
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS removals_by_target ON preview_removals (target_author, target_hi, target_lo)")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS link_preview_queue (
                author BLOB NOT NULL,
                uuid_hi INTEGER NOT NULL,
                uuid_lo INTEGER NOT NULL,
                url TEXT NOT NULL,
                attempts INTEGER NOT NULL,
                next_attempt_at_ms INTEGER NOT NULL,
                last_error TEXT NOT NULL,
                PRIMARY KEY (author, uuid_hi, uuid_lo, url)
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS image_blobs (
                sha256 TEXT PRIMARY KEY NOT NULL,
                byte_size INTEGER NOT NULL,
                last_accessed_at_ms INTEGER NOT NULL,
                cached INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS blobs_lru ON image_blobs (cached, last_accessed_at_ms)")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS unknown_records (
                type_code INTEGER NOT NULL,
                author BLOB NOT NULL,
                uuid_hi INTEGER NOT NULL,
                uuid_lo INTEGER NOT NULL,
                payload BLOB NOT NULL,
                signature BLOB NOT NULL,
                received_at_ms INTEGER NOT NULL,
                origin INTEGER NOT NULL,
                PRIMARY KEY (type_code, author, uuid_hi, uuid_lo)
            )
            """.trimIndent(),
        )
    }

    private fun createVersion3(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS bridge_channels (
                name TEXT PRIMARY KEY NOT NULL,
                epoch TEXT NOT NULL,
                cursor TEXT NOT NULL,
                started_at_ms INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS bridge_sent (
                type_code INTEGER NOT NULL,
                author BLOB NOT NULL,
                uuid_hi INTEGER NOT NULL,
                uuid_lo INTEGER NOT NULL,
                PRIMARY KEY (type_code, author, uuid_hi, uuid_lo)
            ) WITHOUT ROWID
            """.trimIndent(),
        )
        db.execSQL("CREATE TABLE IF NOT EXISTS bridge_sent_images (sha256 TEXT PRIMARY KEY NOT NULL) WITHOUT ROWID")
        db.execSQL("CREATE TABLE IF NOT EXISTS bridge_state (name TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL)")
    }

    internal suspend fun <T> read(block: (SQLiteDatabase) -> T): T = withContext(Dispatchers.IO) { block(readableDatabase) }

    internal suspend fun <T> write(block: (SQLiteDatabase) -> T): T = withContext(writer) {
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            block(db).also { db.setTransactionSuccessful() }
        } finally {
            db.endTransaction()
        }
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
        var overCap = 0
        db.beginTransactionNonExclusive()
        try {
            val noteStmt = db.compileStatement(INSERT_NOTE)
            val sensorStmt = db.compileStatement(INSERT_SENSOR)
            val annotationStmt = db.compileStatement(INSERT_ANNOTATION)
            val previewStmt = db.compileStatement(INSERT_PREVIEW)
            val removalStmt = db.compileStatement(INSERT_REMOVAL)
            val unknownStmt = db.compileStatement(INSERT_UNKNOWN)
            var (unknownCount, unknownBytes) = unknownUsage(db)
            try {
                for (r in records) {
                    val inserted = when (r) {
                        is VerifiedNote -> insertNote(noteStmt, sensorStmt, r, origin, nowMs)
                        is VerifiedAnnotation -> insertAnnotation(annotationStmt, r, origin, nowMs)
                        is VerifiedLinkPreview -> insertPreview(previewStmt, r, origin, nowMs)
                        is VerifiedRemoval -> insertRemoval(removalStmt, r, origin, nowMs)
                        is VerifiedUnknown -> {
                            val size = (r.record.payload.size + r.record.signature.size).toLong()
                            if (unknownCount + 1 > maxUnknownRecords || unknownBytes + size > maxUnknownBytes) {
                                if (!hasUnknown(db, r.key)) overCap++
                                false
                            } else {
                                insertUnknown(unknownStmt, r, origin, nowMs).also {
                                    if (it) {
                                        unknownCount++
                                        unknownBytes += size
                                    }
                                }
                            }
                        }
                    }
                    if (inserted) {
                        added++
                        // The note author's own late annotation (perhaps from their other phone) ends a pending lookup.
                        if (r is VerifiedAnnotation && r.annotation.author == r.annotation.targetAuthor) deleteQueued(db, r.annotation.target)
                        // Likewise the author's preview or removal for a link ends its pending fetch.
                        if (r is VerifiedLinkPreview) deleteQueuedPreview(db, r.preview.target, r.preview.url)
                        if (r is VerifiedRemoval) deleteQueuedPreview(db, r.removal.target, r.removal.url)
                    }
                }
            } finally {
                noteStmt.close()
                sensorStmt.close()
                annotationStmt.close()
                previewStmt.close()
                removalStmt.close()
                unknownStmt.close()
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        if (added > 0) _changes.value++
        log.d { "Stored $added of ${records.size} records from ${origin.name}" }
        if (overCap > 0) log.w { "$overCap records of unknown types refused: the store for them is full" }
        InsertResult(added, records.size - added - overCap, overCap)
    }

    private fun insertPreview(stmt: SQLiteStatement, v: VerifiedLinkPreview, origin: Origin, nowMs: Long): Boolean {
        val p = v.preview
        stmt.clearBindings()
        stmt.bindBlob(1, p.author.bytes())
        stmt.bindLong(2, p.id.msb)
        stmt.bindLong(3, p.id.lsb)
        stmt.bindBlob(4, p.targetAuthor.bytes())
        stmt.bindLong(5, p.targetId.msb)
        stmt.bindLong(6, p.targetId.lsb)
        stmt.bindString(7, p.url)
        stmt.bindLong(8, p.content.fetchedAtMs)
        p.content.image?.let { stmt.bindString(9, it.sha256) } ?: stmt.bindNull(9)
        stmt.bindBlob(10, v.record.payload)
        stmt.bindBlob(11, v.record.signature)
        stmt.bindLong(12, nowMs)
        stmt.bindLong(13, origin.code.toLong())
        return stmt.executeInsert() != -1L
    }

    private fun insertRemoval(stmt: SQLiteStatement, v: VerifiedRemoval, origin: Origin, nowMs: Long): Boolean {
        val r = v.removal
        stmt.clearBindings()
        stmt.bindBlob(1, r.author.bytes())
        stmt.bindLong(2, r.id.msb)
        stmt.bindLong(3, r.id.lsb)
        stmt.bindBlob(4, r.targetAuthor.bytes())
        stmt.bindLong(5, r.targetId.msb)
        stmt.bindLong(6, r.targetId.lsb)
        stmt.bindString(7, r.url)
        stmt.bindBlob(8, v.record.payload)
        stmt.bindBlob(9, v.record.signature)
        stmt.bindLong(10, nowMs)
        stmt.bindLong(11, origin.code.toLong())
        return stmt.executeInsert() != -1L
    }

    private fun insertUnknown(stmt: SQLiteStatement, v: VerifiedUnknown, origin: Origin, nowMs: Long): Boolean {
        stmt.clearBindings()
        stmt.bindLong(1, v.key.typeCode.toLong())
        stmt.bindBlob(2, v.key.author.bytes())
        stmt.bindLong(3, v.key.uuid.msb)
        stmt.bindLong(4, v.key.uuid.lsb)
        stmt.bindBlob(5, v.record.payload)
        stmt.bindBlob(6, v.record.signature)
        stmt.bindLong(7, nowMs)
        stmt.bindLong(8, origin.code.toLong())
        return stmt.executeInsert() != -1L
    }

    private fun unknownUsage(db: SQLiteDatabase): Pair<Long, Long> =
        db.rawQuery("SELECT COUNT(*), COALESCE(SUM(LENGTH(payload) + LENGTH(signature)), 0) FROM unknown_records", null).use {
            if (it.moveToFirst()) it.getLong(0) to it.getLong(1) else 0L to 0L
        }

    private fun hasUnknown(db: SQLiteDatabase, key: RecordKey): Boolean =
        db.rawQuery("SELECT 1 FROM unknown_records WHERE ${keyWhere(key)} AND type_code = ${key.typeCode}", null).use { it.moveToFirst() }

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
        val previews = previewsFor(rows.map { it.first })
        rows.map { (note, received, origin) ->
            val p = previews[note.key]
            val active = if (p == null) emptyList() else PreviewResolver.active(note.key, p.first.map { it.preview }, p.second.map { it.removal }, note.body.text)
            FeedItem(note, received, origin, late[note.key], active)
        }
    }

    /** Every preview and removal the authors signed for [notes], by note. Only the note author's count. */
    private fun previewsFor(notes: List<Note>): Map<RecordKey, Pair<List<VerifiedLinkPreview>, List<VerifiedRemoval>>> {
        if (notes.isEmpty()) return emptyMap()
        val clause = notes.joinToString(" OR ") { "(target_author = ${blob(it.author)} AND target_hi = ${it.id.msb} AND target_lo = ${it.id.lsb})" }
        val previews = HashMap<RecordKey, MutableList<VerifiedLinkPreview>>()
        val removals = HashMap<RecordKey, MutableList<VerifiedRemoval>>()
        val db = readableDatabase
        db.rawQuery("SELECT payload, signature FROM link_previews WHERE author = target_author AND ($clause)", null).use { c ->
            while (c.moveToNext()) {
                (decode(SignedRecord(RecordType.LINK_PREVIEW, c.getBlob(0), c.getBlob(1))) as? VerifiedLinkPreview)?.let {
                    previews.getOrPut(it.preview.target) { ArrayList() } += it
                }
            }
        }
        db.rawQuery("SELECT payload, signature FROM preview_removals WHERE author = target_author AND ($clause)", null).use { c ->
            while (c.moveToNext()) {
                (decode(SignedRecord(RecordType.PREVIEW_REMOVAL, c.getBlob(0), c.getBlob(1))) as? VerifiedRemoval)?.let {
                    removals.getOrPut(it.removal.target) { ArrayList() } += it
                }
            }
        }
        return (previews.keys + removals.keys).associateWith { (previews[it].orEmpty() to removals[it].orEmpty()) }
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
        val previews = previewsFor(listOf(note))[note.key]
        StoredNote(note, row.first, row.second, row.third, annotationsFor(note.key), previews?.first.orEmpty(), previews?.second.orEmpty())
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
        for ((table, type) in TABLES) {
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
        db.rawQuery("SELECT type_code, author, uuid_hi, uuid_lo FROM unknown_records", null).use { c ->
            while (c.moveToNext()) {
                try {
                    out += RecordKey(c.getInt(0), AuthorKey.of(c.getBlob(1)), Uuid7(c.getLong(2), c.getLong(3)))
                } catch (e: IllegalArgumentException) {
                    log.w(e) { "Skipping an unreadable key in unknown_records" }
                }
            }
        }
        out
    }

    /** The signed records for [keys], in the order given; keys not held are skipped. */
    suspend fun records(keys: List<RecordKey>): List<SignedRecord> = withContext(Dispatchers.IO) {
        val db = readableDatabase
        keys.mapNotNull { key ->
            val table = TABLES.firstOrNull { it.second == key.knownType }?.first
            val sql = if (table != null) {
                "SELECT payload, signature FROM $table WHERE ${keyWhere(key)}"
            } else {
                "SELECT payload, signature FROM unknown_records WHERE ${keyWhere(key)} AND type_code = ${key.typeCode}"
            }
            db.rawQuery(sql, null).use { c -> if (c.moveToFirst()) SignedRecord(key.typeCode, c.getBlob(0), c.getBlob(1)) else null }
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
            db.rawQuery("SELECT payload, signature FROM link_previews ORDER BY uuid_hi, uuid_lo", null).use { c ->
                while (c.moveToNext()) add(SignedRecord(RecordType.LINK_PREVIEW, c.getBlob(0), c.getBlob(1)))
            }
            db.rawQuery("SELECT payload, signature FROM preview_removals ORDER BY uuid_hi, uuid_lo", null).use { c ->
                while (c.moveToNext()) add(SignedRecord(RecordType.PREVIEW_REMOVAL, c.getBlob(0), c.getBlob(1)))
            }
            db.rawQuery("SELECT type_code, payload, signature FROM unknown_records ORDER BY type_code, uuid_hi, uuid_lo", null).use { c ->
                while (c.moveToNext()) add(SignedRecord(c.getInt(0), c.getBlob(1), c.getBlob(2)))
            }
        }
    }

    /** Thumbnail hashes referenced by previews among [records], for a bundle export. */
    fun imageHashes(records: List<SignedRecord>): List<String> = records.mapNotNull { r ->
        if (r.knownType != RecordType.LINK_PREVIEW) null else (decode(r) as? VerifiedLinkPreview)?.preview?.content?.image?.sha256
    }.distinct()

    suspend fun counts(): StoreCounts = withContext(Dispatchers.IO) {
        val db = readableDatabase
        fun count(sql: String) = db.rawQuery(sql, null).use { if (it.moveToFirst()) it.getLong(0) else 0 }
        StoreCounts(
            notes = count("SELECT COUNT(*) FROM notes"),
            annotations = count("SELECT COUNT(*) FROM weather_annotations"),
            pendingWeather = count("SELECT COUNT(*) FROM weather_queue"),
            previews = count("SELECT COUNT(*) FROM link_previews"),
            removals = count("SELECT COUNT(*) FROM preview_removals"),
            unknown = count("SELECT COUNT(*) FROM unknown_records"),
            pendingPreviews = count("SELECT COUNT(*) FROM link_preview_queue"),
        )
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

    // ---- Link preview queue ----

    /** Queues fetching a preview for [url] on this phone's own note [target]; a URL already queued keeps its place. */
    suspend fun enqueuePreview(target: RecordKey, url: String, nowMs: Long = System.currentTimeMillis()) {
        withContext(writer) {
            writableDatabase.compileStatement(
                "INSERT OR IGNORE INTO link_preview_queue (author, uuid_hi, uuid_lo, url, attempts, next_attempt_at_ms, last_error) VALUES (?, ?, ?, ?, 0, ?, '')",
            ).use {
                it.bindBlob(1, target.author.bytes())
                it.bindLong(2, target.uuid.msb)
                it.bindLong(3, target.uuid.lsb)
                it.bindString(4, url)
                it.bindLong(5, nowMs)
                it.executeInsert()
            }
            log.i { "Queued a link preview for note ${target.uuid}" }
        }
        _changes.value++
    }

    suspend fun duePreviews(nowMs: Long, limit: Int = 10): List<PreviewJob> = withContext(Dispatchers.IO) {
        readableDatabase.rawQuery(
            "SELECT author, uuid_hi, uuid_lo, url, attempts FROM link_preview_queue WHERE next_attempt_at_ms <= $nowMs ORDER BY next_attempt_at_ms LIMIT $limit",
            null,
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    val key = runCatching { RecordKey(RecordType.NOTE, AuthorKey.of(c.getBlob(0)), Uuid7(c.getLong(1), c.getLong(2))) }.getOrNull() ?: continue
                    add(PreviewJob(key, c.getString(3), c.getInt(4)))
                }
            }
        }
    }

    /** URLs of [target] still waiting for a preview. */
    suspend fun queuedPreviewUrls(target: RecordKey): Set<String> = withContext(Dispatchers.IO) {
        readableDatabase.rawQuery("SELECT url FROM link_preview_queue WHERE ${keyWhere(target)}", null).use { c ->
            buildSet { while (c.moveToNext()) add(c.getString(0)) }
        }
    }

    suspend fun previewAttemptFailed(job: PreviewJob, nextAttemptAtMs: Long, error: String) {
        withContext(writer) {
            writableDatabase.compileStatement(
                "UPDATE link_preview_queue SET attempts = attempts + 1, next_attempt_at_ms = ?, last_error = ? WHERE author = ? AND uuid_hi = ? AND uuid_lo = ? AND url = ?",
            ).use {
                it.bindLong(1, nextAttemptAtMs)
                it.bindString(2, error.take(500))
                it.bindBlob(3, job.target.author.bytes())
                it.bindLong(4, job.target.uuid.msb)
                it.bindLong(5, job.target.uuid.lsb)
                it.bindString(6, job.url)
                it.executeUpdateDelete()
            }
        }
    }

    suspend fun removeQueuedPreview(target: RecordKey, url: String) {
        withContext(writer) { deleteQueuedPreview(writableDatabase, target, url) }
        _changes.value++
    }

    private fun deleteQueuedPreview(db: SQLiteDatabase, target: RecordKey, url: String) {
        db.compileStatement("DELETE FROM link_preview_queue WHERE author = ? AND uuid_hi = ? AND uuid_lo = ? AND url = ?").use {
            it.bindBlob(1, target.author.bytes())
            it.bindLong(2, target.uuid.msb)
            it.bindLong(3, target.uuid.lsb)
            it.bindString(4, url)
            it.executeUpdateDelete()
        }
    }

    // ---- Thumbnail bookkeeping (the files themselves are BlobStore's) ----

    suspend fun blobRow(sha256: String): BlobRow? = withContext(Dispatchers.IO) {
        readableDatabase.rawQuery("SELECT sha256, byte_size, last_accessed_at_ms, cached FROM image_blobs WHERE sha256 = ?", arrayOf(sha256)).use { c ->
            if (c.moveToFirst()) BlobRow(c.getString(0), c.getLong(1), c.getLong(2), c.getInt(3) != 0) else null
        }
    }

    suspend fun markBlobCached(sha256: String, byteSize: Long, nowMs: Long) {
        withContext(writer) {
            writableDatabase.compileStatement("INSERT OR REPLACE INTO image_blobs (sha256, byte_size, last_accessed_at_ms, cached) VALUES (?, ?, ?, 1)").use {
                it.bindString(1, sha256)
                it.bindLong(2, byteSize)
                it.bindLong(3, nowMs)
                it.executeInsert()
            }
        }
    }

    suspend fun markBlobUncached(sha256: String) {
        withContext(writer) {
            writableDatabase.compileStatement("UPDATE image_blobs SET cached = 0 WHERE sha256 = ?").use {
                it.bindString(1, sha256)
                it.executeUpdateDelete()
            }
        }
    }

    suspend fun touchBlob(sha256: String, nowMs: Long) {
        withContext(writer) {
            writableDatabase.compileStatement("UPDATE image_blobs SET last_accessed_at_ms = ? WHERE sha256 = ? AND cached = 1").use {
                it.bindLong(1, nowMs)
                it.bindString(2, sha256)
                it.executeUpdateDelete()
            }
        }
    }

    suspend fun cachedBlobBytes(): Long = withContext(Dispatchers.IO) {
        readableDatabase.rawQuery("SELECT COALESCE(SUM(byte_size), 0) FROM image_blobs WHERE cached = 1", null).use { if (it.moveToFirst()) it.getLong(0) else 0 }
    }

    /** Cached thumbnails, least recently used first. */
    suspend fun cachedBlobsByAge(): List<BlobRow> = withContext(Dispatchers.IO) {
        readableDatabase.rawQuery("SELECT sha256, byte_size, last_accessed_at_ms FROM image_blobs WHERE cached = 1 ORDER BY last_accessed_at_ms, sha256", null).use { c ->
            buildList { while (c.moveToNext()) add(BlobRow(c.getString(0), c.getLong(1), c.getLong(2), true)) }
        }
    }

    suspend fun cachedBlobHashes(limit: Int = 4_096): List<String> = withContext(Dispatchers.IO) {
        readableDatabase.rawQuery("SELECT sha256 FROM image_blobs WHERE cached = 1 ORDER BY last_accessed_at_ms DESC LIMIT $limit", null).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0)) }
        }
    }

    /**
     * Thumbnails stored previews point at that this phone has never had. Evicted ones keep their
     * row, so sync doesn't download them straight back.
     */
    suspend fun wantedBlobHashes(limit: Int = 1_024): List<String> = withContext(Dispatchers.IO) {
        readableDatabase.rawQuery(
            "SELECT DISTINCT image_sha256 FROM link_previews WHERE image_sha256 IS NOT NULL AND author = target_author " +
                "AND image_sha256 NOT IN (SELECT sha256 FROM image_blobs) LIMIT $limit",
            null,
        ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
    }

    /** Whether any stored preview points at [sha256]; only such thumbnails are accepted from others. */
    suspend fun isImageReferenced(sha256: String): Boolean = withContext(Dispatchers.IO) {
        readableDatabase.rawQuery("SELECT 1 FROM link_previews WHERE image_sha256 = ? LIMIT 1", arrayOf(sha256)).use { it.moveToFirst() }
    }

    // ---- Decoding ----

    // Every stored record was verified before it was inserted; reading back only parses it.
    private fun decode(record: SignedRecord): VerifiedRecord? = try {
        Records.decodeUnverified(record)
    } catch (e: Exception) {
        log.w(e) { "Skipping an unreadable stored ${record.knownType ?: record.typeCode}" }
        null
    }

    private fun decodeNote(payload: ByteArray, signature: ByteArray): Note? =
        (decode(SignedRecord(RecordType.NOTE, payload, signature)) as? VerifiedNote)?.note

    private fun decodeAnnotation(payload: ByteArray, signature: ByteArray): WeatherAnnotation? =
        (decode(SignedRecord(RecordType.WEATHER_ANNOTATION, payload, signature)) as? VerifiedAnnotation)?.annotation

    private fun blob(author: AuthorKey) = "X'${author.hex}'"

    private fun keyWhere(key: RecordKey) = "author = ${blob(key.author)} AND uuid_hi = ${key.uuid.msb} AND uuid_lo = ${key.uuid.lsb}"

    companion object {
        const val NAME = "notes.db"
        const val PAGE = 50
        const val MAX_NICKNAME = 40
        const val VERSION = 3
        const val MAX_UNKNOWN_RECORDS = 5_000L
        const val MAX_UNKNOWN_BYTES = 16L * 1024 * 1024

        /** Tables of the known record types, keyed the same way: (author, uuid_hi, uuid_lo). */
        internal val TABLES = listOf(
            "notes" to RecordType.NOTE,
            "weather_annotations" to RecordType.WEATHER_ANNOTATION,
            "link_previews" to RecordType.LINK_PREVIEW,
            "preview_removals" to RecordType.PREVIEW_REMOVAL,
        )
        private const val INSERT_NOTE =
            "INSERT OR IGNORE INTO notes (author, uuid_hi, uuid_lo, created_at_ms, text, payload, signature, received_at_ms, origin, " +
                "captured_count, location_status, weather_status) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
        private const val INSERT_SENSOR =
            "INSERT OR IGNORE INTO note_sensors (author, uuid_hi, uuid_lo, sensor, status, value_count, vals) VALUES (?, ?, ?, ?, ?, ?, ?)"
        private const val INSERT_ANNOTATION =
            "INSERT OR IGNORE INTO weather_annotations (author, uuid_hi, uuid_lo, target_author, target_hi, target_lo, observed_at_ms, " +
                "fetched_at_ms, payload, signature, received_at_ms, origin) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
        private const val INSERT_PREVIEW =
            "INSERT OR IGNORE INTO link_previews (author, uuid_hi, uuid_lo, target_author, target_hi, target_lo, url, fetched_at_ms, image_sha256, " +
                "payload, signature, received_at_ms, origin) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
        private const val INSERT_REMOVAL =
            "INSERT OR IGNORE INTO preview_removals (author, uuid_hi, uuid_lo, target_author, target_hi, target_lo, url, payload, signature, " +
                "received_at_ms, origin) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
        private const val INSERT_UNKNOWN =
            "INSERT OR IGNORE INTO unknown_records (type_code, author, uuid_hi, uuid_lo, payload, signature, received_at_ms, origin) VALUES (?, ?, ?, ?, ?, ?, ?, ?)"
    }
}

package com.github.kusl.meshnotes.ui.detail

import android.content.ActivityNotFoundException
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.github.kusl.meshnotes.AppContainer
import com.github.kusl.meshnotes.R
import com.github.kusl.meshnotes.core.AuthorKey
import com.github.kusl.meshnotes.core.CaptureStatus
import com.github.kusl.meshnotes.core.Ed25519Verifier
import com.github.kusl.meshnotes.core.Hashes
import com.github.kusl.meshnotes.core.Hex
import com.github.kusl.meshnotes.core.InvalidRecordException
import com.github.kusl.meshnotes.core.LinkText
import com.github.kusl.meshnotes.core.Logger
import com.github.kusl.meshnotes.core.OpenMeteo
import com.github.kusl.meshnotes.core.QrPayload
import com.github.kusl.meshnotes.core.RecordKey
import com.github.kusl.meshnotes.core.Records
import com.github.kusl.meshnotes.core.SensorReading
import com.github.kusl.meshnotes.core.SignedRecord
import com.github.kusl.meshnotes.core.WeatherReading
import com.github.kusl.meshnotes.data.StoredNote
import com.github.kusl.meshnotes.identity.IdentityState
import com.github.kusl.meshnotes.share.QrCode
import com.github.kusl.meshnotes.ui.Format
import com.github.kusl.meshnotes.ui.components.AuthorLabel
import com.github.kusl.meshnotes.ui.components.IconTextButton
import com.github.kusl.meshnotes.ui.components.InfoRow
import com.github.kusl.meshnotes.ui.components.LinkPreviewCard
import com.github.kusl.meshnotes.ui.components.LinkedText
import com.github.kusl.meshnotes.ui.components.Pill
import com.github.kusl.meshnotes.ui.components.SectionCard
import com.github.kusl.meshnotes.ui.components.StatusPill
import com.github.kusl.meshnotes.ui.components.VerifiedPill
import com.github.kusl.meshnotes.ui.theme.Palette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val log = Logger("NoteDetail")

/** A stored note and the proof re-computed for display. */
data class NoteDetail(
    val stored: StoredNote,
    val signatureValid: Boolean,
    val payloadBytes: Int,
    val payloadSha256: String,
) {
    /** The note with its annotations, previews and removals, as a bundle carries them. */
    val records: List<SignedRecord>
        get() = listOf(stored.record) + stored.annotations.map { it.record } + previewRecords

    /** Every preview and removal the author signed for this note, active or not. */
    val previewRecords: List<SignedRecord>
        get() = stored.previewRecords.map { it.record } + stored.removals.map { it.record }

    companion object {
        fun of(stored: StoredNote): NoteDetail {
            val valid = try {
                Records.verify(stored.record, Ed25519Verifier)
                true
            } catch (e: InvalidRecordException) {
                log.e { "A stored note failed re-verification: ${e.message}" }
                false
            }
            return NoteDetail(stored, valid, stored.record.payload.size, Hex.encode(Hashes.sha256(stored.record.payload)))
        }
    }
}

@Composable
fun NoteDetailRoute(container: AppContainer, key: RecordKey, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val identity by container.identity.state.collectAsStateWithLifecycle()
    val aliases by container.store.aliases.collectAsStateWithLifecycle()
    val changes by container.store.changes.collectAsStateWithLifecycle()
    var detail by remember(key) { mutableStateOf<NoteDetail?>(null) }
    var missing by remember(key) { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var queued by remember(key) { mutableStateOf(emptySet<String>()) }
    val settings by container.settings.state.collectAsStateWithLifecycle()
    LaunchedEffect(key, changes) {
        val stored = container.store.findNote(key.author, key.uuid)
        detail = stored?.let { withContext(Dispatchers.Default) { NoteDetail.of(it) } }
        missing = stored == null
        queued = container.store.queuedPreviewUrls(key)
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri: Uri? ->
        val d = detail
        if (uri != null && d != null) {
            scope.launch {
                status = try {
                    container.sharing.writeBundle(uri, d.records)
                    "Saved."
                } catch (e: Exception) {
                    "Couldn't save: ${e.message}"
                }
            }
        }
    }
    val me = (identity as? IdentityState.Ready)?.publicKey
    val d = detail
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = "Back") }
            Text("Note", style = MaterialTheme.typography.titleLarge)
        }
        when {
            d != null -> NoteDetailContent(
                detail = d,
                me = me,
                aliases = aliases,
                status = status,
                onShare = {
                    scope.launch {
                        try {
                            context.startActivity(container.sharing.shareIntent(d.records, "Mesh Notes note"))
                        } catch (e: ActivityNotFoundException) {
                            status = "No app can receive the file."
                        }
                    }
                },
                onSave = { save.launch(container.sharing.fileName("meshnote")) },
                onCopyText = {
                    container.sharing.copy(d.stored.note.body.text, "Note")
                    status = "Text copied."
                },
                onCopyKey = { container.sharing.copy(it.hex, "Public key") },
                onNickname = { author, name -> scope.launch { container.store.setAlias(author, name) } },
                linkPreviewsEnabled = settings.linkPreviews,
                queuedPreviews = queued,
                onFetchPreviews = {
                    scope.launch {
                        val n = container.linkPreviews.requestMissing(d.stored)
                        status = if (n == 0) "Every link already has a preview." else "Fetching ${if (n == 1) "1 preview" else "$n previews"}…"
                    }
                },
                onRemovePreview = { url ->
                    scope.launch {
                        status = try {
                            container.linkPreviews.remove(d.stored.note.key, url)
                            "Preview removed. The removal is signed and spreads like any record."
                        } catch (e: Exception) {
                            "Couldn't remove the preview: ${e.message}"
                        }
                    }
                },
            )
            missing -> Text("This note isn't on this phone.", Modifier.padding(24.dp))
            else -> Box(Modifier.fillMaxWidth().padding(40.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun NoteDetailContent(
    detail: NoteDetail,
    me: AuthorKey?,
    aliases: Map<AuthorKey, String>,
    status: String?,
    onShare: () -> Unit,
    onSave: () -> Unit,
    onCopyText: () -> Unit,
    onCopyKey: (AuthorKey) -> Unit,
    onNickname: (AuthorKey, String?) -> Unit,
    linkPreviewsEnabled: Boolean = false,
    queuedPreviews: Set<String> = emptySet(),
    onFetchPreviews: () -> Unit = {},
    onRemovePreview: (String) -> Unit = {},
) {
    val note = detail.stored.note
    val body = note.body
    val isAuthor = me != null && note.author == me
    val active = remember(detail) { detail.stored.activePreviews }
    val missingPreviews = remember(detail, queuedPreviews) {
        val shown = active.map { it.url }.toSet()
        LinkText.previewUrls(body.text).filter { it !in shown && it !in queuedPreviews }
    }
    var showQr by remember { mutableStateOf(false) }
    var naming by remember { mutableStateOf<AuthorKey?>(null) }
    var removing by remember { mutableStateOf<String?>(null) }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(Modifier.widthIn(max = 760.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SectionCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    AuthorLabel(note.author, aliases[note.author], note.author == me, Modifier.weight(1f))
                    if (detail.signatureValid) VerifiedPill() else Pill("INVALID", Palette.rose)
                }
                LinkedText(body.text, modifier = Modifier.padding(vertical = 6.dp))
                Text(Format.full(note.createdAtMs), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    "${detail.stored.origin.label}, ${Format.ago(detail.stored.receivedAtMs)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    IconTextButton(R.drawable.ic_share, "Share", onShare)
                    IconTextButton(R.drawable.ic_save, "Save file", onSave)
                    IconTextButton(R.drawable.ic_qr_code, "QR code", { showQr = true })
                    IconTextButton(R.drawable.ic_content_copy, "Copy text", onCopyText)
                }
                status?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary) }
            }

            val canFetch = isAuthor && linkPreviewsEnabled && missingPreviews.isNotEmpty()
            if (active.isNotEmpty() || canFetch || (isAuthor && queuedPreviews.isNotEmpty())) {
                SectionCard(title = "Link previews") {
                    for (preview in active) {
                        LinkPreviewCard(preview.content, onRemove = if (isAuthor) ({ removing = preview.url }) else null)
                    }
                    if (isAuthor && queuedPreviews.isNotEmpty()) {
                        Text(
                            "Waiting to fetch ${queuedPreviews.size} ${if (queuedPreviews.size == 1) "preview" else "previews"}; this happens when the phone is online.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (canFetch) IconTextButton(R.drawable.ic_cloud, "Fetch link previews", onFetchPreviews)
                    Text(
                        "Previews are signed snapshots by the note's author. Only the author's phone ever contacts the linked sites.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            SectionCard(title = "Author") {
                InfoRow("Fingerprint", note.author.fingerprint, mono = true)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    InfoRow("Ed25519 public key", note.author.hex, Modifier.weight(1f), mono = true)
                    IconButton(onClick = { onCopyKey(note.author) }) { Icon(painterResource(R.drawable.ic_content_copy), contentDescription = "Copy public key") }
                }
                InfoRow("Nickname on this phone", aliases[note.author] ?: if (note.author == me) "You" else "None")
                if (note.author != me) TextButton(onClick = { naming = note.author }) { Text("Set nickname") }
            }

            SectionCard(title = "Signature proof") {
                InfoRow("Ed25519 signature", if (detail.signatureValid) "Valid for this author's key" else "Does NOT verify")
                InfoRow("Canonical CBOR payload", "${detail.payloadBytes} bytes, schema ${note.schemaVersion}")
                InfoRow("SHA-256 of the payload", detail.payloadSha256.chunked(16).joinToString(" "), mono = true)
                InfoRow("Signature", Hex.encode(detail.stored.record.signature).chunked(32).joinToString("\n"), mono = true)
                InfoRow("Note ID (UUIDv7)", note.id.toString(), mono = true)
                InfoRow("Created (from the ID)", Format.utc(note.createdAtMs), mono = true)
            }

            SectionCard(title = "Captured context") {
                StatusLine("Location", body.location.status) {
                    val l = body.location
                    listOfNotNull(
                        Format.coordinates(l.latitude!!, l.longitude!!),
                        l.accuracyM?.let { "±${Format.number(it, 0)} m" },
                        l.altitudeM?.let { "altitude ${Format.number(it, 0)} m" },
                        l.speedMps?.let { "${Format.number(it, 1)} m/s" },
                        l.provider?.let { "via $it" },
                        l.fixTimeMs?.let { "fix ${Format.ago(it, note.createdAtMs).replace(" ago", " before")}" },
                    ).joinToString(" · ")
                }
                HorizontalDivider()
                StatusLine("Battery", body.battery.status) {
                    "${body.battery.percent ?: "?"}%" + if (body.battery.charging == true) ", charging" else ""
                }
                StatusLine("Network", body.network.status) { body.network.kind?.label ?: "?" }
                HorizontalDivider()
                if (body.sensors.isEmpty()) Text("No sensor readings recorded.", style = MaterialTheme.typography.bodySmall)
                for (s in body.sensors) SensorLine(s)
                HorizontalDivider()
                StatusLine("Weather at writing", body.weather.status) { weatherText(body.weather) }
            }

            if (detail.stored.annotations.isNotEmpty() || !body.weather.captured) {
                SectionCard(title = "Late weather") {
                    if (detail.stored.annotations.isEmpty()) {
                        Text(
                            "None yet. The author's phone looks up the weather for this note's own hour once it is online.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    for (a in detail.stored.annotations) {
                        val w = a.annotation.weather
                        AuthorLabel(a.annotation.author, aliases[a.annotation.author], a.annotation.author == me)
                        Text(weatherText(w), style = MaterialTheme.typography.bodyMedium)
                        InfoRow("Observed (the matched hour)", w.observedAtMs?.let { "${Format.full(it)} · ${Format.utc(it)}" } ?: "?")
                        InfoRow("Fetched", w.fetchedAtMs?.let { "${Format.full(it)} · ${Format.utc(it)}" } ?: "?")
                        InfoRow("Source", w.source ?: "?")
                        HorizontalDivider()
                    }
                }
            }
        }
    }

    if (showQr) QrDialog(detail) { showQr = false }
    removing?.let { url ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text("Remove this preview?") },
            text = {
                Text(
                    "The card for ${LinkText.domain(url) ?: url} disappears here and, as your signed removal spreads, on other phones too. " +
                        "The note itself doesn't change, and you can fetch a fresh preview later.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    onRemovePreview(url)
                    removing = null
                }) { Text("Remove") }
            },
            dismissButton = { TextButton(onClick = { removing = null }) { Text("Cancel") } },
        )
    }
    naming?.let { author ->
        NicknameDialog(aliases[author], onDismiss = { naming = null }) {
            onNickname(author, it)
            naming = null
        }
    }
}

@Composable
private fun StatusLine(label: String, status: CaptureStatus, captured: () -> String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.Top) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.titleSmall)
            if (status == CaptureStatus.CAPTURED) Text(captured(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        StatusPill(status)
    }
}

@Composable
private fun SensorLine(s: SensorReading) {
    val kind = s.kind
    StatusLine(kind?.label ?: "Sensor ${s.code}", s.status) {
        val axes = kind?.axes ?: List(s.values.size) { "" }
        val unit = kind?.unit.orEmpty()
        s.values.mapIndexed { i, v ->
            val name = axes.getOrNull(i).orEmpty()
            (if (name.isEmpty()) "" else "$name ") + Format.number(v, 3)
        }.joinToString(", ") + (if (unit.isEmpty()) "" else " $unit")
    }
}

private fun weatherText(w: WeatherReading): String = listOfNotNull(
    OpenMeteo.summary(w),
    w.apparentTemperatureC?.let { "feels ${Format.number(it, 1)} °C" },
    w.relativeHumidityPct?.let { "humidity ${Format.number(it, 0)}%" },
    w.pressureHpa?.let { "${Format.number(it, 1)} hPa" },
    w.precipitationMm?.let { "rain ${Format.number(it, 1)} mm" },
    w.cloudCoverPct?.let { "cloud ${Format.number(it, 0)}%" },
    w.windSpeedKmh?.let { "wind ${Format.number(it, 1)} km/h" + (w.windDirectionDeg?.let { d -> " from ${Format.number(d, 0)}°" } ?: "") },
).joinToString(" · ")

@Composable
private fun QrDialog(detail: NoteDetail, onDismiss: () -> Unit) {
    // Prefer the note with its annotations; fall back to the note alone; else explain.
    // With annotations, previews and removals if they fit; then with annotations; then the note alone.
    val text = remember(detail) {
        QrPayload.textForNote(detail.stored.record, detail.stored.annotations.map { it.record }, detail.previewRecords)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (text != null) "Scan to receive this note" else "Too long for a QR code") },
        text = {
            if (text != null) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    QrCode(text, Modifier.fillMaxWidth())
                    Text(
                        "Scan with any QR app and share the text to Mesh Notes. ${text.length} of ${QrPayload.MAX_BYTES} characters.",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            } else {
                Text(
                    "This note is ${detail.payloadBytes} bytes signed, more than one QR code can hold (${QrPayload.MAX_BYTES} characters). " +
                        "Use Share or Save file to pass it on as a .meshnotes file instead.",
                )
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@Composable
fun NicknameDialog(current: String?, onDismiss: () -> Unit, onSave: (String?) -> Unit) {
    var name by remember { mutableStateOf(current.orEmpty()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Nickname") },
        text = {
            Column {
                Text("Only on this phone; never shared.", style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(value = name, onValueChange = { name = it.take(40) }, singleLine = true, modifier = Modifier.padding(top = 8.dp))
            }
        },
        confirmButton = { TextButton(onClick = { onSave(name.ifBlank { null }) }) { Text("Save") } },
        dismissButton = {
            Row {
                if (current != null) TextButton(onClick = { onSave(null) }) { Text("Remove") }
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        },
    )
}

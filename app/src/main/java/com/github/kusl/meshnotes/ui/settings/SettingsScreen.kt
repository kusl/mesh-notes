package com.github.kusl.meshnotes.ui.settings

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.github.kusl.meshnotes.AppContainer
import com.github.kusl.meshnotes.BuildConfig
import com.github.kusl.meshnotes.R
import com.github.kusl.meshnotes.core.AuthorKey
import com.github.kusl.meshnotes.core.Ed25519Identity
import com.github.kusl.meshnotes.core.KeyBackup
import com.github.kusl.meshnotes.core.KeyBackupException
import com.github.kusl.meshnotes.core.Logger
import com.github.kusl.meshnotes.data.Settings
import com.github.kusl.meshnotes.identity.IdentityState
import com.github.kusl.meshnotes.ui.components.AuthorLabel
import com.github.kusl.meshnotes.ui.components.IconTextButton
import com.github.kusl.meshnotes.ui.components.InfoRow
import com.github.kusl.meshnotes.ui.components.ScreenTitle
import com.github.kusl.meshnotes.ui.components.SectionCard
import com.github.kusl.meshnotes.ui.components.SwitchRow
import com.github.kusl.meshnotes.ui.detail.NicknameDialog
import com.github.kusl.meshnotes.ui.theme.Palette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val log = Logger("SettingsScreen")

@Composable
fun SettingsRoute(container: AppContainer, openBackup: Boolean, onBackupOpened: () -> Unit) {
    val settings by container.settings.state.collectAsStateWithLifecycle()
    val identity by container.identity.state.collectAsStateWithLifecycle()
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        ScreenTitle("Settings")
        Column(Modifier.widthIn(max = 760.dp).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            IdentityCard(container, identity, settings, openBackup, onBackupOpened)
            NicknamesCard(container)
            SettingsCards(settings) { change -> container.settings.edit(change) }
            LogCard(container)
            AboutCard()
        }
    }
}

/** The switches, without the rest of the app, so tests can drive them. */
@Composable
fun SettingsCards(settings: Settings, edit: ((Settings) -> Settings) -> Unit) {
    SectionCard(title = "Sights, sounds and feel") {
        SwitchRow("Sound", "Chimes for posting, peers and syncs. Follows the phone's media volume and mute.", settings.sound, { on -> edit { it.copy(sound = on) } })
        SwitchRow("Haptics", "A tap of vibration for the same moments.", settings.haptics, { on -> edit { it.copy(haptics = on) } })
        SwitchRow("Reduce motion", "Calmer animations: no bursts, shorter fades.", settings.reduceMotion, { on -> edit { it.copy(reduceMotion = on) } })
    }
    SectionCard(title = "Weather and relay") {
        SwitchRow(
            "Open-Meteo weather",
            "Look up the weather of each note's own hour at its location (sends the coordinates to open-meteo.com). Off: notes say \"Off in Settings\".",
            settings.weatherLookup,
            { on -> edit { it.copy(weatherLookup = on) } },
        )
        SwitchRow(
            "Foreground relay",
            "Keep sharing in the background, with an ongoing notification. Needs sharing to be on (Mesh tab).",
            settings.foregroundRelay,
            { on -> edit { it.copy(foregroundRelay = on) } },
            enabled = settings.sharingEnabled && settings.sharingConsent,
        )
    }
    SectionCard(title = "Links") {
        SwitchRow(
            "Link previews",
            "Fetch a title, description and small picture for https:// links in your own notes, signed and shared with the note. " +
                "Only your phone contacts the linked site. Off: no new previews; ones already here still show.",
            settings.linkPreviews,
            { on -> edit { it.copy(linkPreviews = on) } },
        )
        SwitchRow(
            "Sync preview images",
            "Download preview pictures from nearby phones and keep them from imported files. Off: previews show without pictures.",
            settings.syncPreviewImages,
            { on -> edit { it.copy(syncPreviewImages = on) } },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun IdentityCard(container: AppContainer, identity: IdentityState, settings: Settings, openBackup: Boolean, onBackupOpened: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var exporting by remember { mutableStateOf(false) }
    var backupText by remember { mutableStateOf<String?>(null) }
    var restoring by remember { mutableStateOf(false) }
    var confirmNew by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(openBackup) {
        if (openBackup) {
            exporting = true
            onBackupOpened()
        }
    }
    val saveBackup = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri: Uri? ->
        val text = backupText
        if (uri != null && text != null) {
            scope.launch {
                status = try {
                    container.sharing.writeBytes(uri, text.encodeToByteArray())
                    container.settings.edit { it.copy(keyBackedUp = true) }
                    "Key backup saved."
                } catch (e: Exception) {
                    "Couldn't save: ${e.message}"
                }
            }
        }
    }

    SectionCard(title = "Your identity") {
        when (identity) {
            IdentityState.Loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
            is IdentityState.Failed -> {
                Text("Your identity key can't be read: ${identity.message}", color = MaterialTheme.colorScheme.error)
                Text(
                    "Notes can't be written until you restore a key backup, or start a new identity (your old notes stay, signed by the old key).",
                    style = MaterialTheme.typography.bodySmall,
                )
                Row {
                    TextButton(onClick = { restoring = true }) { Text("Restore backup") }
                    TextButton(onClick = { confirmNew = true }) { Text("Start a new identity") }
                }
            }
            is IdentityState.Ready -> {
                AuthorLabel(identity.publicKey, null, isMe = true)
                InfoRow("Fingerprint", identity.publicKey.fingerprint, mono = true)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    InfoRow("Ed25519 public key (your identity)", identity.publicKey.hex, Modifier.weight(1f), mono = true)
                    IconButton(onClick = {
                        container.sharing.copy(identity.publicKey.hex, "Public key")
                        status = "Public key copied."
                    }) { Icon(painterResource(R.drawable.ic_content_copy), contentDescription = "Copy public key") }
                }
                Text(
                    if (settings.keyBackedUp) {
                        "Your private key is backed up. Keep that backup and its password safe."
                    } else {
                        "Not backed up yet. The private key is locked to this phone by the Android Keystore and is not in Android backups."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (settings.keyBackedUp) MaterialTheme.colorScheme.onSurfaceVariant else Palette.coral,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    IconTextButton(R.drawable.ic_key, "Back up key", { exporting = true })
                    IconTextButton(R.drawable.ic_upload, "Restore from backup", { restoring = true })
                }
            }
        }
        status?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    }

    if (exporting) {
        PasswordDialog(
            title = "Back up your key",
            explanation = "Choose a password of at least ${KeyBackup.MIN_PASSWORD_LENGTH} characters. The backup is encrypted with it (PBKDF2 and AES-GCM); " +
                "without it the backup is useless, and nobody can recover it for you.",
            confirmTwice = true,
            onDismiss = { exporting = false },
        ) { password ->
            scope.launch {
                val text = try {
                    val me = container.identity.require()
                    withContext(Dispatchers.Default) { KeyBackup.export(me, password) }
                } catch (e: Exception) {
                    log.e(e) { "Key backup failed" }
                    status = "The backup failed: ${e.message}"
                    null
                } finally {
                    password.fill(' ')
                }
                exporting = false
                backupText = text
            }
        }
    }
    backupText?.let { text ->
        AlertDialog(
            onDismissRequest = { backupText = null },
            title = { Text("Your key backup") },
            text = {
                Column {
                    Text("Keep this somewhere safe, away from the password. Anyone with both can write notes as you.", style = MaterialTheme.typography.bodySmall)
                    Text(text.take(64) + "…", style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace), modifier = Modifier.padding(vertical = 8.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        IconTextButton(R.drawable.ic_content_copy, "Copy", {
                            container.sharing.copy(text, "Mesh Notes key backup")
                            container.settings.edit { it.copy(keyBackedUp = true) }
                            status = "Key backup copied. Paste it somewhere safe, then clear the clipboard."
                        })
                        IconTextButton(R.drawable.ic_share, "Share", {
                            try {
                                context.startActivity(container.sharing.shareTextIntent(text, "Mesh Notes key backup"))
                                container.settings.edit { it.copy(keyBackedUp = true) }
                            } catch (_: ActivityNotFoundException) {
                                status = "No app can receive it."
                            }
                        })
                        IconTextButton(R.drawable.ic_save, "Save file", { saveBackup.launch("meshnotes-key-backup.txt") })
                    }
                }
            },
            confirmButton = { TextButton(onClick = { backupText = null }) { Text("Done") } },
        )
    }
    if (restoring) {
        RestoreDialog(container, onDismiss = { restoring = false }) { restored ->
            scope.launch {
                container.identity.replace(restored)
                container.settings.edit { it.copy(keyBackedUp = true) }
                status = "Identity restored: ${restored.publicKey.fingerprint}"
                restoring = false
            }
        }
    }
    if (confirmNew) {
        AlertDialog(
            onDismissRequest = { confirmNew = false },
            title = { Text("Start a new identity?") },
            text = { Text("You'll write as a new author. Notes signed by the old key stay, but they won't count as yours.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmNew = false
                    scope.launch {
                        container.identity.startNew()
                        container.settings.edit { it.copy(keyBackedUp = false) }
                    }
                }) { Text("Start new") }
            },
            dismissButton = { TextButton(onClick = { confirmNew = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun PasswordDialog(title: String, explanation: String, confirmTwice: Boolean, onDismiss: () -> Unit, onConfirm: (CharArray) -> Unit) {
    var password by remember { mutableStateOf("") }
    var again by remember { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    val ok = password.length >= KeyBackup.MIN_PASSWORD_LENGTH && (!confirmTwice || password == again)
    AlertDialog(
        onDismissRequest = { if (!working) onDismiss() },
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(explanation, style = MaterialTheme.typography.bodySmall)
                PasswordField("Password", password) { password = it }
                if (confirmTwice) PasswordField("Password again", again) { again = it }
                if (working) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            TextButton(enabled = ok && !working, onClick = {
                working = true
                onConfirm(password.toCharArray())
            }) { Text("Continue") }
        },
        dismissButton = { TextButton(enabled = !working, onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun PasswordField(label: String, value: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun RestoreDialog(container: AppContainer, onDismiss: () -> Unit, onRestored: (Ed25519Identity) -> Unit) {
    val scope = rememberCoroutineScope()
    var text by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) scope.launch { text = runCatching { container.sharing.readText(uri).trim() }.getOrElse { "" } }
    }
    AlertDialog(
        onDismissRequest = { if (!working) onDismiss() },
        title = { Text("Restore your key") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("This replaces the identity on this phone. Paste the backup or open its file, then enter its password.", style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text("Backup (${KeyBackup.PREFIX}…)") },
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row {
                    TextButton(onClick = { container.sharing.clipboardText()?.let { text = it.trim() } }) { Text("Paste") }
                    TextButton(onClick = { open.launch(arrayOf("text/plain", "*/*")) }) { Text("Open file") }
                }
                PasswordField("Password", password) { password = it }
                if (working) LinearProgressIndicator(Modifier.fillMaxWidth())
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            TextButton(enabled = !working && text.isNotBlank() && password.isNotEmpty(), onClick = {
                working = true
                error = null
                scope.launch {
                    val chars = password.toCharArray()
                    try {
                        onRestored(withContext(Dispatchers.Default) { KeyBackup.import(text, chars) })
                    } catch (e: KeyBackupException) {
                        error = e.message
                    } finally {
                        chars.fill(' ')
                        working = false
                    }
                }
            }) { Text("Restore") }
        },
        dismissButton = { TextButton(enabled = !working, onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun NicknamesCard(container: AppContainer) {
    val scope = rememberCoroutineScope()
    val aliases by container.store.aliases.collectAsStateWithLifecycle()
    var editing by remember { mutableStateOf<AuthorKey?>(null) }
    SectionCard(title = "Nicknames") {
        Text(
            "Names you give other authors, on this phone only. Set one from any note's detail screen.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (aliases.isEmpty()) Text("None yet.", style = MaterialTheme.typography.bodyMedium)
        for ((author, name) in aliases.entries.sortedBy { it.value.lowercase() }) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                AuthorLabel(author, name, isMe = false, modifier = Modifier.weight(1f))
                TextButton(onClick = { editing = author }) { Text("Edit") }
            }
        }
    }
    editing?.let { author ->
        NicknameDialog(aliases[author], onDismiss = { editing = null }) { name ->
            scope.launch { container.store.setAlias(author, name) }
            editing = null
        }
    }
}

@Composable
private fun LogCard(container: AppContainer) {
    val scope = rememberCoroutineScope()
    var open by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri: Uri? ->
        if (uri != null) {
            scope.launch {
                status = try {
                    container.sharing.writeBytes(uri, container.recentLogs.snapshot().joinToString("\n").encodeToByteArray())
                    "Log saved."
                } catch (e: Exception) {
                    "Couldn't save: ${e.message}"
                }
            }
        }
    }
    SectionCard(title = "Recent log") {
        Text(
            "Mesh Notes logs generously (it isn't a privacy-focused app): the last two thousand lines stay in memory for bug reports. Nothing is sent anywhere.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(onClick = { open = !open }) { Text(if (open) "Hide" else "Show") }
            TextButton(onClick = {
                container.sharing.copy(container.recentLogs.snapshot().joinToString("\n"), "Mesh Notes log")
                status = "Log copied."
            }) { Text("Copy") }
            TextButton(onClick = { export.launch("meshnotes-log.txt") }) { Text("Export") }
        }
        status?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary) }
        if (open) {
            val lines = remember { container.recentLogs.snapshot().takeLast(300) }
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(300.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                    .verticalScroll(rememberScrollState())
                    .horizontalScroll(rememberScrollState())
                    .padding(8.dp),
            ) {
                Text(
                    if (lines.isEmpty()) "(empty)" else lines.joinToString("\n"),
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 11.sp),
                    softWrap = false,
                )
            }
        }
    }
}

@Composable
private fun AboutCard() {
    val context = LocalContext.current
    SectionCard(title = "About") {
        Text("Mesh Notes ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})", style = MaterialTheme.typography.titleSmall)
        Text(
            "Notes that capture where, when and in what conditions they were written, signed with Ed25519 and passed phone to phone. " +
                "No accounts, no Google Play Services, and no server unless you turn on the internet bridge.",
            style = MaterialTheme.typography.bodySmall,
        )
        HorizontalDivider(Modifier.padding(vertical = 4.dp))
        Text(
            "Copyright © the Mesh Notes authors. Free software under the GNU Affero General Public License, version 3 or (at your option) " +
                "any later version (AGPL-3.0-or-later). It comes with ABSOLUTELY NO WARRANTY. You may use, study, share and change it; " +
                "if you distribute it, or run a changed version for others over a network, you must offer them the complete source under the same license.",
            style = MaterialTheme.typography.bodySmall,
        )
        Text("Weather data by Open-Meteo.com (CC BY 4.0). Icons: Material Symbols (Apache 2.0).", style = MaterialTheme.typography.bodySmall)
        Row {
            TextButton(onClick = { open(context, "https://github.com/kusl/mesh-notes") }) { Text("Source code") }
            TextButton(onClick = { open(context, "https://www.gnu.org/licenses/agpl-3.0.html") }) { Text("License") }
        }
    }
}

private fun open(context: android.content.Context, url: String) {
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    } catch (_: ActivityNotFoundException) {
        // No browser: nothing to do.
    }
}

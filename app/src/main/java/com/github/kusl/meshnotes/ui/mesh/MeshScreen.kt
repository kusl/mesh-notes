package com.github.kusl.meshnotes.ui.mesh

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.github.kusl.meshnotes.AppContainer
import com.github.kusl.meshnotes.R
import com.github.kusl.meshnotes.core.CaptureStatus
import com.github.kusl.meshnotes.core.RecordBundle
import com.github.kusl.meshnotes.data.Settings
import com.github.kusl.meshnotes.data.StoreCounts
import com.github.kusl.meshnotes.mesh.MeshController
import com.github.kusl.meshnotes.mesh.MeshState
import com.github.kusl.meshnotes.mesh.PeerState
import com.github.kusl.meshnotes.ui.Format
import com.github.kusl.meshnotes.ui.components.IconTextButton
import com.github.kusl.meshnotes.ui.components.Pill
import com.github.kusl.meshnotes.ui.components.ScreenTitle
import com.github.kusl.meshnotes.ui.components.SectionCard
import com.github.kusl.meshnotes.ui.components.SwitchRow
import com.github.kusl.meshnotes.ui.theme.Palette
import kotlinx.coroutines.launch

/** The words of the first-time warning. Shown once; sharing stays off unless it is accepted. */
const val SHARING_WARNING =
    "Every note you write carries your GPS location, the time, and readings from your phone's sensors, battery and network. " +
        "With sharing on, your notes and everyone else's are passed openly to and through the phones of strangers nearby, " +
        "who can keep them, pass them on and publish them on the internet. Notes can never be edited or deleted, here or anywhere they have reached."

@Composable
fun MeshRoute(container: AppContainer) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings by container.settings.state.collectAsStateWithLifecycle()
    val mesh by container.mesh.state.collectAsStateWithLifecycle()
    val bridge by container.bridge.state.collectAsStateWithLifecycle()
    val changes by container.store.changes.collectAsStateWithLifecycle()
    var counts by remember { mutableStateOf<StoreCounts?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    var askConsent by remember { mutableStateOf(false) }
    LaunchedEffect(changes) { counts = container.store.counts() }

    val localNetwork = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        container.mesh.permissionsChanged()
        if (!granted) status = "Without local network access, Mesh Notes can't find or reach nearby phones. QR codes and files still work."
    }
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        // The relay runs either way; without the permission its notification just isn't shown.
        container.settings.edit { s -> s.copy(foregroundRelay = true) }
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri: Uri? ->
        if (uri != null) {
            scope.launch {
                status = try {
                    val records = container.store.allRecords()
                    container.sharing.writeBundle(uri, records)
                    "Saved ${records.size} records."
                } catch (e: Exception) {
                    "Couldn't save: ${e.message}"
                }
            }
        }
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) container.sharing.importUri(uri, "the file")
    }

    fun enableSharing() {
        container.settings.edit { it.copy(sharingEnabled = true, sharingConsent = true) }
        if (Build.VERSION.SDK_INT >= 37 && !container.mesh.hasLocalNetworkPermission()) {
            localNetwork.launch(MeshController.LOCAL_NETWORK_PERMISSION)
        }
    }

    MeshContent(
        settings = settings,
        mesh = mesh,
        counts = counts,
        status = status,
        onSharing = { on ->
            when {
                !on -> container.settings.edit { it.copy(sharingEnabled = false) }
                !settings.sharingConsent -> askConsent = true
                else -> enableSharing()
            }
        },
        onRelay = { on ->
            if (on && Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                container.settings.edit { it.copy(foregroundRelay = on) }
            }
        },
        onAllowLocalNetwork = { localNetwork.launch(MeshController.LOCAL_NETWORK_PERMISSION) },
        onSyncNow = container.mesh::syncNow,
        onShareAll = {
            scope.launch {
                try {
                    context.startActivity(container.sharing.shareIntent(container.store.allRecords(), "Mesh Notes bundle"))
                } catch (e: ActivityNotFoundException) {
                    status = "No app can receive the file."
                }
            }
        },
        onSaveAll = { save.launch(container.sharing.fileName()) },
        onOpenFile = { open.launch(arrayOf("*/*")) },
        onPaste = {
            val text = container.sharing.clipboardText()
            when {
                text.isNullOrBlank() -> status = "The clipboard is empty."
                !RecordBundle.looksLikeText(text) -> status = "The clipboard doesn't hold a Mesh Notes bundle (it starts with \"${RecordBundle.TEXT_PREFIX}\")."
                else -> container.sharing.importText(text, "the clipboard")
            }
        },
        bridge = { BridgeRoute(settings, container.bridge, bridge) { change -> container.settings.edit(change) } },
    )
    if (askConsent) {
        ConsentDialog(
            onAccept = {
                askConsent = false
                enableSharing()
            },
            onDecline = { askConsent = false },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MeshContent(
    settings: Settings,
    mesh: MeshState,
    counts: StoreCounts?,
    status: String?,
    onSharing: (Boolean) -> Unit,
    onRelay: (Boolean) -> Unit,
    onAllowLocalNetwork: () -> Unit,
    onSyncNow: () -> Unit,
    onShareAll: () -> Unit,
    onSaveAll: () -> Unit,
    onOpenFile: () -> Unit,
    onPaste: () -> Unit,
    bridge: @Composable () -> Unit = {},
) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        ScreenTitle("Mesh", "Swap notes nearby, and over the internet if you want")
        Column(Modifier.widthIn(max = 760.dp).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SectionCard(title = "Sharing") {
                SwitchRow(
                    "Share nearby",
                    if (settings.sharingConsent) "Relay notes with every phone nearby running Mesh Notes." else "You'll see what sharing means before it starts.",
                    settings.sharingEnabled && settings.sharingConsent,
                    onSharing,
                )
                SwitchRow(
                    "Foreground relay",
                    "Keep sharing while the app is in the background, with a notification you can stop it from.",
                    settings.foregroundRelay,
                    onRelay,
                    enabled = settings.sharingEnabled && settings.sharingConsent,
                )
                val state = when {
                    mesh.running -> "On as ${mesh.nodeName}, port ${mesh.port}"
                    mesh.blockedReason != null -> mesh.blockedReason ?: ""
                    settings.sharingEnabled && settings.sharingConsent -> "Paused while the app is in the background"
                    else -> "Off"
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Pill(if (mesh.running) "Running" else "Stopped", if (mesh.running) Palette.teal else Palette.status(CaptureStatus.NOT_ASKED))
                    Text(state, style = MaterialTheme.typography.bodySmall, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                }
                if (mesh.blockedReason != null) TextButton(onClick = onAllowLocalNetwork) { Text("Allow local network access") }
                mesh.lastError?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            }

            bridge()

            SectionCard(title = "Counters") {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Counter("Notes here", counts?.notes)
                    Counter("Weather annotations", counts?.annotations)
                    Counter("Received nearby", mesh.received.toLong())
                    Counter("Sent nearby", mesh.sent.toLong())
                    Counter("Rejected", mesh.rejected.toLong())
                    Counter("Syncs", mesh.syncs.toLong())
                }
                if ((counts?.pendingWeather ?: 0) > 0) {
                    Text("${counts?.pendingWeather} notes are waiting for late weather.", style = MaterialTheme.typography.bodySmall)
                }
            }

            SectionCard(title = "Nearby") {
                if (!mesh.running) {
                    Text("Turn on sharing to look for phones nearby.", style = MaterialTheme.typography.bodyMedium)
                } else if (mesh.peers.isEmpty()) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        CircularProgressIndicator(Modifier.padding(2.dp).size(18.dp), strokeWidth = 2.dp)
                        Text("Looking for phones on this network…", style = MaterialTheme.typography.bodyMedium)
                    }
                } else {
                    for (peer in mesh.peers) PeerRow(peer)
                    TextButton(onClick = onSyncNow) { Text("Sync now") }
                }
            }

            SectionCard(title = "Without a network") {
                Text(
                    "Pass notes on as a .meshnotes file through any app, or show one note as a QR code from its detail screen.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    IconTextButton(R.drawable.ic_share, "Share all", onShareAll)
                    IconTextButton(R.drawable.ic_save, "Save all to file", onSaveAll)
                    IconTextButton(R.drawable.ic_folder_open, "Import file", onOpenFile)
                    IconTextButton(R.drawable.ic_content_paste, "Paste QR text", onPaste)
                }
                status?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                }
            }
        }
    }
}

@Composable
private fun Counter(label: String, value: Long?) {
    Column {
        Text(label.uppercase(), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value?.toString() ?: "–", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.primary)
    }
}

@Composable
private fun PeerRow(peer: PeerState) {
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(peer.name, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            when {
                peer.syncing -> Pill("Syncing", Palette.sky)
                peer.lastError != null -> Pill("Unreachable", Palette.rose)
                peer.lastSyncMs != null -> Pill("Synced", Palette.teal)
            }
        }
        Text(
            "${peer.address}:${peer.port} · ${peer.received} received · ${peer.sent} sent" +
                (peer.lastSyncMs?.let { " · ${Format.ago(it)}" } ?: ""),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        peer.lastError?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error) }
        HorizontalDivider(Modifier.padding(top = 4.dp))
    }
}

@Composable
fun ConsentDialog(onAccept: () -> Unit, onDecline: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDecline,
        title = { Text("Share openly with strangers?") },
        text = { Text(SHARING_WARNING) },
        confirmButton = { Button(onClick = onAccept) { Text("I understand, share") } },
        dismissButton = { TextButton(onClick = onDecline) { Text("Not now") } },
    )
}

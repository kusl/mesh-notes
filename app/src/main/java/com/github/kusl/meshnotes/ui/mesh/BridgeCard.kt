package com.github.kusl.meshnotes.ui.mesh

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.github.kusl.meshnotes.bridge.BridgeController
import com.github.kusl.meshnotes.bridge.BridgeSource
import com.github.kusl.meshnotes.bridge.BridgeState
import com.github.kusl.meshnotes.core.BridgeAddress
import com.github.kusl.meshnotes.core.CaptureStatus
import com.github.kusl.meshnotes.data.Settings
import com.github.kusl.meshnotes.ui.Format
import com.github.kusl.meshnotes.ui.components.Pill
import com.github.kusl.meshnotes.ui.components.SectionCard
import com.github.kusl.meshnotes.ui.components.SwitchRow
import com.github.kusl.meshnotes.ui.theme.Palette
import kotlinx.coroutines.delay

const val BRIDGE_WARNING =
    "Every note carries its author's GPS location, the exact time, readings from the phone's sensors, battery and network, and the author's public key. " +
        "With the bridge on, your notes and the notes you received from others are sent to a server on the internet, where anyone can read them. " +
        "Phones running Mesh Notes anywhere pick them up from there. What has been sent can't be taken back. " +
        "It uses any connection, mobile data included, and may finish sending while the app is closed. You can turn it off at any time."

enum class BridgePhase(val label: String, val color: Color) {
    OFF("Off", Palette.status(CaptureStatus.NOT_ASKED)),
    OFFLINE("Offline", Palette.status(CaptureStatus.NOT_ASKED)),
    SYNCING("Syncing", Palette.sky),
    WAITING("Waiting", Palette.sun),
    CURRENT("Synced", Palette.teal),
    STARTING("Starting", Palette.sky),
}

fun bridgePhase(settings: Settings, bridge: BridgeState): BridgePhase = when {
    !settings.bridgeOn -> BridgePhase.OFF
    bridge.syncing -> BridgePhase.SYNCING
    !bridge.online -> BridgePhase.OFFLINE
    bridge.problem != null -> BridgePhase.WAITING
    bridge.lastSyncMs != null -> BridgePhase.CURRENT
    else -> BridgePhase.STARTING
}

fun bridgeLine(settings: Settings, bridge: BridgeState, now: Long): String {
    val last = bridge.lastSyncMs?.let { "last synced ${Format.ago(it, now)}" }
    return when (bridgePhase(settings, bridge)) {
        BridgePhase.OFF -> if (settings.bridgeConsent) "Nothing is sent or fetched" else "You'll see what this means before anything is sent"
        BridgePhase.OFFLINE -> listOfNotNull("It continues when there is a network", last).joinToString("; ")
        BridgePhase.SYNCING -> "Swapping notes with the server"
        BridgePhase.WAITING -> bridge.problem?.calm.orEmpty() + bridge.retryAtMs?.let { " Next try ${Format.until(it, now)}" }.orEmpty() + last?.let { "; $it" }.orEmpty()
        BridgePhase.CURRENT -> last.orEmpty().replaceFirstChar { it.uppercase() }
        BridgePhase.STARTING -> "Looking for the server"
    }
}

@Composable
fun BridgeRoute(settings: Settings, controller: BridgeController, bridge: BridgeState, edit: ((Settings) -> Settings) -> Unit) {
    var askConsent by rememberSaveable { mutableStateOf(false) }
    var editAddress by rememberSaveable { mutableStateOf(false) }
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(bridge) {
        while (true) {
            now = System.currentTimeMillis()
            delay(30_000)
        }
    }
    BridgeCard(
        settings = settings,
        bridge = bridge,
        now = now,
        onBridge = { on ->
            when {
                !on -> edit { it.copy(bridgeEnabled = false) }
                !settings.bridgeConsent -> askConsent = true
                else -> edit { it.copy(bridgeEnabled = true) }
            }
        },
        onSyncNow = controller::syncNow,
        onFindServer = controller::findServer,
        onChooseServer = { editAddress = true },
    )
    if (askConsent) {
        BridgeConsentDialog(
            onAccept = {
                askConsent = false
                edit { it.copy(bridgeEnabled = true, bridgeConsent = true) }
            },
            onDecline = { askConsent = false },
        )
    }
    if (editAddress) {
        BridgeAddressDialog(
            current = settings.bridgeCustomUrl,
            onSave = { address ->
                editAddress = false
                edit { it.copy(bridgeCustomUrl = address) }
            },
            onDismiss = { editAddress = false },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BridgeCard(
    settings: Settings,
    bridge: BridgeState,
    now: Long,
    onBridge: (Boolean) -> Unit,
    onSyncNow: () -> Unit,
    onFindServer: () -> Unit,
    onChooseServer: () -> Unit,
) {
    SectionCard(title = "Internet bridge") {
        SwitchRow(
            "Sync over the internet",
            "Swap notes with phones that are never nearby, through a public server. Works with or without sharing nearby.",
            settings.bridgeOn,
            onBridge,
        )
        val phase = bridgePhase(settings, bridge)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Pill(phase.label, phase.color)
            Text(bridgeLine(settings, bridge, now), style = MaterialTheme.typography.bodySmall, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
        if (settings.bridgeOn) {
            val waiting = if (bridge.waiting > 0) " · ${bridge.waiting} waiting" else ""
            Text("${bridge.received} received · ${bridge.sent} sent$waiting", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        val custom = settings.bridgeCustomUrl.isNotBlank()
        val address = if (custom) settings.bridgeCustomUrl else bridge.address?.takeIf { bridge.source == BridgeSource.DISCOVERED }
        Text(
            when {
                custom -> "Your server: $address"
                address != null -> "Default server: $address"
                else -> "Default server, found through github.com/kusl/myblazorplayground"
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if (settings.bridgeOn) {
                TextButton(onClick = onSyncNow, enabled = !bridge.syncing) { Text("Sync now") }
                if (!custom) TextButton(onClick = onFindServer, enabled = !bridge.syncing) { Text("Find the server again") }
            }
            TextButton(onClick = onChooseServer) { Text("Choose a server") }
        }
    }
}

@Composable
fun BridgeConsentDialog(onAccept: () -> Unit, onDecline: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDecline,
        title = { Text("Publish notes on the internet?") },
        text = { Text(BRIDGE_WARNING, modifier = Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = { Button(onClick = onAccept) { Text("I understand, turn on") } },
        dismissButton = { TextButton(onClick = onDecline) { Text("Not now") } },
    )
}

@Composable
fun BridgeAddressDialog(current: String, onSave: (String) -> Unit, onDismiss: () -> Unit) {
    var address by rememberSaveable { mutableStateOf(current) }
    var error by rememberSaveable { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Choose a server") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Any server that runs the same bridge works. Notes go there instead of to the default server.", style = MaterialTheme.typography.bodyMedium)
                OutlinedTextField(
                    value = address,
                    onValueChange = {
                        address = it.take(200)
                        error = null
                    },
                    label = { Text("Address (https://…)") },
                    singleLine = true,
                    isError = error != null,
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                )
                error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    try {
                        onSave(BridgeAddress.custom(address).toString())
                    } catch (e: IllegalArgumentException) {
                        error = e.message
                    }
                },
            ) { Text("Use this server") }
        },
        dismissButton = {
            Row {
                if (current.isNotBlank()) TextButton(onClick = { onSave("") }) { Text("Use the default") }
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        },
    )
}

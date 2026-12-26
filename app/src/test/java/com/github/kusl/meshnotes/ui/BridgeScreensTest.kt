package com.github.kusl.meshnotes.ui

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import com.github.kusl.meshnotes.bridge.BridgeSource
import com.github.kusl.meshnotes.bridge.BridgeState
import com.github.kusl.meshnotes.core.BridgeProblem
import com.github.kusl.meshnotes.data.Settings
import com.github.kusl.meshnotes.ui.mesh.BRIDGE_WARNING
import com.github.kusl.meshnotes.ui.mesh.BridgeAddressDialog
import com.github.kusl.meshnotes.ui.mesh.BridgeCard
import com.github.kusl.meshnotes.ui.mesh.BridgeConsentDialog
import com.github.kusl.meshnotes.ui.mesh.BridgePhase
import com.github.kusl.meshnotes.ui.mesh.bridgeLine
import com.github.kusl.meshnotes.ui.mesh.bridgePhase
import com.github.kusl.meshnotes.ui.theme.MeshNotesTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class BridgeScreensTest {

    @get:Rule
    val compose = createComposeRule()

    private val now = 1_800_000_000_000L
    private val on = Settings(bridgeEnabled = true, bridgeConsent = true)

    @Composable
    private fun Scrolling(content: @Composable () -> Unit) {
        MeshNotesTheme { Column(Modifier.verticalScroll(rememberScrollState())) { content() } }
    }

    @Test
    fun `the status line is calm and says what happens next`() {
        val synced = BridgeState(lastSyncMs = now - 3 * 60_000)
        assertEquals("You'll see what this means before anything is sent", bridgeLine(Settings(), synced, now))
        assertEquals("Nothing is sent or fetched", bridgeLine(on.copy(bridgeEnabled = false), synced, now))
        assertEquals("Last synced 3 min ago", bridgeLine(on, synced, now))
        assertEquals("Looking for the server", bridgeLine(on, BridgeState(), now))
        assertEquals("It continues when there is a network; last synced 3 min ago", bridgeLine(on, synced.copy(online = false), now))
        assertEquals(
            "The server can't be reached right now. Next try in 5 min; last synced 3 min ago",
            bridgeLine(on, synced.copy(problem = BridgeProblem.AWAY, retryAtMs = now + 5 * 60_000), now),
        )
        assertEquals(BridgePhase.SYNCING, bridgePhase(on, synced.copy(syncing = true, problem = BridgeProblem.AWAY)))
        assertEquals(BridgePhase.OFF, bridgePhase(Settings(bridgeEnabled = true), synced))
    }

    @Test
    fun `the card shows the server, the counts and its actions`() {
        val calls = ArrayList<String>()
        val state = BridgeState(address = "https://a-b.trycloudflare.com", source = BridgeSource.DISCOVERED, lastSyncMs = now, received = 4, sent = 2, waiting = 1)
        compose.setContent {
            Scrolling { BridgeCard(on, state, now, { calls += "switch $it" }, { calls += "sync" }, { calls += "find" }, { calls += "choose" }) }
        }
        compose.onNodeWithText("Default server: https://a-b.trycloudflare.com").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("4 received · 2 sent · 1 waiting").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Sync now").performScrollTo().performClick()
        compose.onNodeWithText("Find the server again").performScrollTo().performClick()
        compose.onNodeWithText("Choose a server").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Sync over the internet").performScrollTo().performClick()
        assertEquals(listOf("sync", "find", "choose", "switch false"), calls)
    }

    @Test
    fun `while off or with a chosen server, only what makes sense is offered`() {
        val settings = mutableStateOf(Settings())
        val state = mutableStateOf(BridgeState())
        compose.setContent { Scrolling { BridgeCard(settings.value, state.value, now, {}, {}, {}, {}) } }
        compose.onNodeWithText("Default server, found through github.com/kusl/myblazorplayground").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Sync now").assertDoesNotExist()
        settings.value = on.copy(bridgeCustomUrl = "https://mine.example")
        state.value = BridgeState(syncing = true)
        compose.onNodeWithText("Your server: https://mine.example").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Find the server again").assertDoesNotExist()
        compose.onNodeWithText("Sync now").assertIsNotEnabled()
    }

    @Test
    fun `the notice names what is published and that it can't be undone`() {
        var accepted = false
        compose.setContent { MeshNotesTheme { BridgeConsentDialog(onAccept = { accepted = true }, onDecline = {}) } }
        compose.onNodeWithText(BRIDGE_WARNING).assertExists()
        for (part in listOf("GPS location", "exact time", "public key", "received from others", "anyone can read", "can't be taken back", "mobile data", "while the app is closed")) {
            assertTrue(part, part in BRIDGE_WARNING)
        }
        compose.onNodeWithText("I understand, turn on").performClick()
        assertTrue(accepted)
    }

    @Test
    fun `a chosen address is checked before it is used`() {
        var saved: String? = null
        compose.setContent { MeshNotesTheme { BridgeAddressDialog(current = "https://old.example", onSave = { saved = it }, onDismiss = {}) } }
        compose.onNode(hasSetTextAction()).performTextReplacement("http://notes.example.org")
        compose.onNodeWithText("Use this server").performClick()
        compose.onNodeWithText("The address must start with https://.").assertExists()
        assertNull(saved)
        compose.onNode(hasSetTextAction()).performTextReplacement("Notes.example.org/bridge/v1")
        compose.onNodeWithText("Use this server").performClick()
        assertEquals("https://notes.example.org", saved)
        compose.onNodeWithText("Use the default").performClick()
        assertEquals("", saved)
    }
}

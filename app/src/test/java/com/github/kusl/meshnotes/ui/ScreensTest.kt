package com.github.kusl.meshnotes.ui

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import com.github.kusl.meshnotes.core.CaptureStatus
import com.github.kusl.meshnotes.core.Fixtures
import com.github.kusl.meshnotes.core.LocationReading
import com.github.kusl.meshnotes.core.Records
import com.github.kusl.meshnotes.core.SensorKind
import com.github.kusl.meshnotes.data.FeedItem
import com.github.kusl.meshnotes.data.Origin
import com.github.kusl.meshnotes.data.Settings
import com.github.kusl.meshnotes.data.StoredNote
import com.github.kusl.meshnotes.mesh.MeshState
import com.github.kusl.meshnotes.mesh.PeerState
import com.github.kusl.meshnotes.ui.compose.ComposeState
import com.github.kusl.meshnotes.ui.compose.NewNoteContent
import com.github.kusl.meshnotes.ui.compose.Readiness
import com.github.kusl.meshnotes.ui.detail.NoteDetail
import com.github.kusl.meshnotes.ui.detail.NoteDetailContent
import com.github.kusl.meshnotes.ui.feed.AuthorFilter
import com.github.kusl.meshnotes.ui.feed.FeedContent
import com.github.kusl.meshnotes.ui.feed.FeedState
import com.github.kusl.meshnotes.ui.mesh.ConsentDialog
import com.github.kusl.meshnotes.ui.mesh.MeshContent
import com.github.kusl.meshnotes.ui.mesh.SHARING_WARNING
import com.github.kusl.meshnotes.ui.settings.SettingsCards
import com.github.kusl.meshnotes.ui.theme.MeshNotesTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// A plain Application keeps MeshNotesApp (database, Keystore, mesh, sounds) out of these screen tests.
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class ScreensTest {

    @get:Rule
    val compose = createComposeRule()

    private val mine = Fixtures.note(second = 2, body = Fixtures.fullBody("Sunrise over the harbour"))
    private val theirs = Fixtures.note(author = Fixtures.bob, second = 1, body = Fixtures.bareBody("Rain at the station"))

    private fun feed(vararg items: FeedItem, filter: AuthorFilter = AuthorFilter.All) =
        FeedState(items = items.toList(), loading = false, end = true, filter = filter)

    @Test
    fun `the feed shows notes with their badges and opens them`() {
        var opened: Any? = null
        var filter: AuthorFilter? = null
        compose.setContent {
            MeshNotesTheme {
                FeedContent(
                    state = feed(FeedItem(mine.note, 0, Origin.WRITTEN_HERE, null), FeedItem(theirs.note, 0, Origin.MESH, null)),
                    me = Fixtures.alice.publicKey,
                    aliases = mapOf(Fixtures.bob.publicKey to "Bob"),
                    authors = emptyList(),
                    showBackupReminder = false,
                    onSearch = {},
                    onFilter = { filter = it },
                    onLoadMore = {},
                    onOpen = { opened = it },
                    onCompose = {},
                    onBackup = {},
                )
            }
        }
        compose.onNodeWithText("Sunrise over the harbour").assertIsDisplayed()
        compose.onNodeWithText("Bob").assertIsDisplayed()
        compose.onNodeWithText("You").assertIsDisplayed()
        compose.onAllNodesWithContentDescription("Signature verified").onFirst().assertIsDisplayed()
        compose.onNodeWithText("6 captured").assertIsDisplayed()
        compose.onNodeWithText("Via mesh").assertIsDisplayed()
        compose.onNodeWithText("Mine").performClick()
        assertEquals(AuthorFilter.Mine, filter)
        compose.onNodeWithText("Rain at the station").performClick()
        assertEquals(theirs.key, opened)
    }

    @Test
    fun `an empty feed invites a first note and reminds about the key backup`() {
        var backup = 0
        compose.setContent {
            MeshNotesTheme {
                FeedContent(feed(), null, emptyMap(), emptyList(), true, {}, {}, {}, {}, {}, { backup++ })
            }
        }
        compose.onNodeWithText("Back up your identity key").assertIsDisplayed()
        compose.onNodeWithText("Back up now").performClick()
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)).performScrollToNode(hasText("Write a note"))
        assertEquals(1, backup)
        compose.onNodeWithText("Write a note").assertIsDisplayed()
    }

    @Test
    fun `the composer shows readiness and posts only with text`() {
        var posts = 0
        val readiness = Readiness(
            location = LocationReading.missing(CaptureStatus.SERVICES_DISABLED),
            sensorsAvailable = 4,
            batteryPercent = 50,
        )
        val state = androidx.compose.runtime.mutableStateOf(ComposeState(readiness = readiness))
        compose.setContent {
            MeshNotesTheme { NewNoteContent(state.value, false, {}, { posts++ }, {}, {}, {}) }
        }
        compose.onNodeWithContentDescription("Location: Turned off on the device").assertExists()
        compose.onNodeWithContentDescription("Weather: Needs location").assertExists()
        compose.onNodeWithContentDescription("Sensors: 4 of ${SensorKind.entries.size} on this phone").assertExists()
        compose.onNodeWithText("Sign and post").assertIsNotEnabled()
        state.value = state.value.copy(text = "Hello mesh")
        compose.onNodeWithText("Sign and post").performScrollTo().assertIsEnabled().performClick()
        assertEquals(1, posts)
    }

    @Test
    fun `sign and post sits above the readings so previews cannot push it off screen`() {
        compose.setContent {
            MeshNotesTheme { NewNoteContent(ComposeState(text = "https://www.google.com"), false, {}, {}, {}, {}, {}) }
        }
        val button = compose.onNodeWithText("Sign and post").fetchSemanticsNode().boundsInRoot
        val carry = compose.onNodeWithText("THIS NOTE WILL CARRY").fetchSemanticsNode().boundsInRoot
        assertTrue(button.bottom <= carry.top)
    }

    @Test
    fun `a failed post says why`() {
        compose.setContent {
            MeshNotesTheme {
                NewNoteContent(ComposeState(error = "Your identity key isn't available, so the note can't be signed and wasn't saved."), false, {}, {}, {}, {}, {})
            }
        }
        compose.onNodeWithText("Not posted").assertIsDisplayed()
        compose.onNodeWithText("Your identity key isn't available, so the note can't be signed and wasn't saved.").assertIsDisplayed()
    }

    @Test
    fun `the detail screen proves the signature and explains every reading`() {
        val detail = NoteDetail.of(StoredNote(theirs.note, theirs.record, 0, Origin.MESH, emptyList()))
        assertTrue(detail.signatureValid)
        compose.setContent {
            MeshNotesTheme { NoteDetailContent(detail, Fixtures.alice.publicKey, emptyMap(), null, {}, {}, {}, {}, { _, _ -> }) }
        }
        compose.onNodeWithText("Valid for this author's key").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("${detail.payloadBytes} bytes, schema 1").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Permission denied").performScrollTo().assertIsDisplayed() // location
        compose.onNodeWithText("Not on this device").performScrollTo().assertIsDisplayed() // battery
        compose.onNodeWithText("Offline").performScrollTo().assertIsDisplayed() // network
        compose.onNodeWithText("QR code").performScrollTo().performClick()
        compose.onNodeWithText("Scan to receive this note").assertIsDisplayed()
        compose.onNodeWithContentDescription("QR code").assertExists()
    }

    @Test
    fun `a note too long for a QR code says so`() {
        val long = Records.signNote(Fixtures.alice, Fixtures.id(9), Fixtures.bareBody("x".repeat(4_000)))
        val detail = NoteDetail.of(StoredNote(long.note, long.record, 0, Origin.WRITTEN_HERE, emptyList()))
        compose.setContent {
            MeshNotesTheme { NoteDetailContent(detail, Fixtures.alice.publicKey, emptyMap(), null, {}, {}, {}, {}, { _, _ -> }) }
        }
        compose.onNodeWithText("QR code").performScrollTo().performClick()
        compose.onNodeWithText("Too long for a QR code").assertIsDisplayed()
    }

    @Test
    fun `sharing asks first, then lists peers and counters`() {
        var sharing: Boolean? = null
        compose.setContent {
            MeshNotesTheme {
                MeshContent(
                    settings = Settings(sharingEnabled = true, sharingConsent = true),
                    mesh = MeshState(
                        running = true,
                        port = 41234,
                        nodeName = "MeshNotes-ABCD1234-0001",
                        peers = listOf(PeerState("MeshNotes-FEED0000-1111", "192.168.1.7", 40000, 0, lastSyncMs = 0, received = 3, sent = 2)),
                        received = 3,
                        sent = 2,
                    ),
                    counts = null,
                    status = null,
                    onSharing = { sharing = it },
                    onRelay = {},
                    onAllowLocalNetwork = {},
                    onSyncNow = {},
                    onShareAll = {},
                    onSaveAll = {},
                    onOpenFile = {},
                    onPaste = {},
                )
            }
        }
        compose.onNodeWithText("On as MeshNotes-ABCD1234-0001, port 41234").assertIsDisplayed()
        compose.onNodeWithText("MeshNotes-FEED0000-1111").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("192.168.1.7:40000 · 3 received · 2 sent", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription("Share nearby").performScrollTo().performClick()
        assertEquals(false, sharing)
    }

    @Test
    fun `the consent warning names what is shared`() {
        var accepted = false
        compose.setContent { MeshNotesTheme { ConsentDialog(onAccept = { accepted = true }, onDecline = {}) } }
        compose.onNodeWithText(SHARING_WARNING).assert(hasText("GPS location", substring = true))
        compose.onNodeWithText("I understand, share").performClick()
        assertTrue(accepted)
    }

    @Test
    fun `settings switches edit the settings`() {
        var settings = Settings()
        compose.setContent {
            MeshNotesTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { SettingsCards(settings) { settings = it(settings) } }
            }
        }
        compose.onNodeWithContentDescription("Reduce motion").performScrollTo().performClick()
        assertTrue(settings.reduceMotion)
        compose.onNodeWithContentDescription("Open-Meteo weather").performScrollTo().performClick()
        assertEquals(false, settings.weatherLookup)
        assertTrue(settings.linkPreviews && settings.syncPreviewImages)
        compose.onNodeWithContentDescription("Link previews").performScrollTo().performClick()
        assertEquals(false, settings.linkPreviews)
        compose.onNodeWithContentDescription("Sync preview images").performScrollTo().performClick()
        assertEquals(false, settings.syncPreviewImages)
    }
}

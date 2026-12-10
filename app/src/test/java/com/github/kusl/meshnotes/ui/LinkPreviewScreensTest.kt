package com.github.kusl.meshnotes.ui

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.LinkAnnotation
import com.github.kusl.meshnotes.core.FakeDns
import com.github.kusl.meshnotes.core.FakeTranscoder
import com.github.kusl.meshnotes.core.Fixtures
import com.github.kusl.meshnotes.core.Fixtures.alice
import com.github.kusl.meshnotes.core.Fixtures.bob
import com.github.kusl.meshnotes.core.HtmlFixtures
import com.github.kusl.meshnotes.core.LinkPreviewFetcher
import com.github.kusl.meshnotes.core.PublicAddressPolicy
import com.github.kusl.meshnotes.core.Records
import com.github.kusl.meshnotes.core.TestHttpTransport
import com.github.kusl.meshnotes.data.FeedItem
import com.github.kusl.meshnotes.data.Origin
import com.github.kusl.meshnotes.data.StoredNote
import com.github.kusl.meshnotes.preview.DraftPreview
import com.github.kusl.meshnotes.preview.DraftsState
import com.github.kusl.meshnotes.ui.components.linkify
import com.github.kusl.meshnotes.ui.compose.ComposeState
import com.github.kusl.meshnotes.ui.compose.NewNoteContent
import com.github.kusl.meshnotes.ui.detail.NoteDetail
import com.github.kusl.meshnotes.ui.detail.NoteDetailContent
import com.github.kusl.meshnotes.ui.feed.FeedContent
import com.github.kusl.meshnotes.ui.feed.FeedState
import com.github.kusl.meshnotes.ui.theme.MeshNotesTheme
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class LinkPreviewScreensTest {

    @get:Rule
    val compose = createComposeRule()

    private val gh = "https://github.com/kusl/mesh-notes"
    private val yt = "https://www.youtube.com/watch?v=IKiKCSvWaEw"
    private val shortYt = "https://youtu.be/IKiKCSvWaEw"
    private val ytTitle = "Mesh networking explained: notes that travel phone to phone"
    private val ghTitle = "GitHub - kusl/mesh-notes: Offline-first Android notes with signed, mesh-relayed records"

    private val transport = TestHttpTransport().apply {
        // The short link redirects, and the page claims a different og:url: the card must say youtube.com.
        val lying = HtmlFixtures.youtube.decodeToString()
            .replace("content=\"https://www.youtube.com/watch?v=IKiKCSvWaEw\">", "content=\"https://bank.example.com/login\">")
            .encodeToByteArray()
        redirect(shortYt, yt)
        page(yt, lying)
        page(gh, HtmlFixtures.github)
    }
    private val fetcher = LinkPreviewFetcher(FakeDns.PUBLIC, PublicAddressPolicy, transport, FakeTranscoder())

    private val text = "Both of these: $gh and $shortYt."
    private val note = Records.signNote(alice, Fixtures.id(1), Fixtures.bareBody(text))
    private val ghPreview = Records.signLinkPreview(alice, Fixtures.id(2), note.key, fetcher.fetch(gh).content)
    private val ytPreview = Records.signLinkPreview(alice, Fixtures.id(3), note.key, fetcher.fetch(shortYt).content)

    private class FakeUris : UriHandler {
        val opened = ArrayList<String>()
        override fun openUri(uri: String) {
            opened += uri
        }
    }

    @Test
    fun `links in note text become clickable without changing the text`() {
        val payload = note.record.payload.copyOf()
        val annotated = linkify(text)
        assertEquals(text, annotated.text)
        assertEquals(listOf(gh, shortYt), annotated.getLinkAnnotations(0, annotated.length).map { (it.item as LinkAnnotation.Url).url })
        val plain = linkify("old note: see http://example.org/a, (https://en.wikipedia.org/wiki/Mesh_(networking)) and HTTPS://Example.org/X!")
        assertEquals(
            listOf("http://example.org/a", "https://en.wikipedia.org/wiki/Mesh_(networking)", "https://Example.org/X"),
            plain.getLinkAnnotations(0, plain.length).map { (it.item as LinkAnnotation.Url).url },
        )
        assertArrayEquals(payload, note.record.payload)
        assertEquals(text, note.note.body.text)
    }

    @Test
    fun `the feed shows a card per link with the real domain, cards open links and the rest opens the note`() {
        val uris = FakeUris()
        var opened: Any? = null
        val item = FeedItem(note.note, 0, Origin.MESH, null, previews = listOf(ghPreview.preview, ytPreview.preview))
        compose.setContent {
            CompositionLocalProvider(LocalUriHandler provides uris) {
                MeshNotesTheme {
                    FeedContent(
                        state = FeedState(items = listOf(item), loading = false, end = true),
                        me = bob.publicKey, aliases = emptyMap(), authors = emptyList(), showBackupReminder = false,
                        onSearch = {}, onFilter = {}, onLoadMore = {}, onOpen = { opened = it }, onCompose = {}, onBackup = {},
                    )
                }
            }
        }
        // The second card can sit below the fold of Robolectric's small default screen.
        compose.onNodeWithText(ghTitle).assertExists()
        compose.onNodeWithText(ytTitle).assertExists()
        compose.onNodeWithText("github.com").assertExists()
        compose.onNodeWithText("youtube.com").assertExists()
        compose.onAllNodesWithText("bank.example.com", substring = true).assertCountEquals(0)
        // The note's own text carries the link annotations.
        val shown = compose.onNodeWithText(text).fetchSemanticsNode().config[SemanticsProperties.Text].first()
        assertEquals(2, shown.getLinkAnnotations(0, shown.length).size)

        // Fire each click action directly rather than tapping coordinates inside nested clickables.
        compose.onNode(hasContentDescription("Link preview: github.com") and hasClickAction(), useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(listOf(gh), uris.opened)
        assertNull(opened)
        // The feed card itself: the clickable that holds the note's header, not a preview card.
        compose.onNode(hasClickAction() and hasAnyDescendant(hasText("Via mesh")) and !hasContentDescription("Link preview", substring = true), useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(note.key, opened)
        assertEquals(listOf(gh), uris.opened)
    }

    @Test
    fun `the author can remove a card and fetch missing previews`() {
        val stored = StoredNote(note.note, note.record, 0, Origin.WRITTEN_HERE, emptyList(), previewRecords = listOf(ghPreview))
        val detail = NoteDetail.of(stored)
        val removed = ArrayList<String>()
        var fetched = 0
        compose.setContent {
            MeshNotesTheme {
                NoteDetailContent(
                    detail, alice.publicKey, emptyMap(), null, {}, {}, {}, {}, { _, _ -> },
                    linkPreviewsEnabled = true,
                    onFetchPreviews = { fetched++ },
                    onRemovePreview = { removed += it },
                )
            }
        }
        compose.onNodeWithText(ghTitle).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Fetch link previews").performScrollTo().performClick()
        assertEquals(1, fetched)
        compose.onNodeWithContentDescription("Remove preview for github.com").performScrollTo().performClick()
        compose.onNodeWithText("Remove").performClick()
        assertEquals(listOf(gh), removed)
        // The bundle and QR code carry the preview record too.
        assertEquals(listOf(note.record, ghPreview.record), detail.records)
    }

    @Test
    fun `someone else's note shows cards without remove or fetch`() {
        val stored = StoredNote(note.note, note.record, 0, Origin.MESH, emptyList(), previewRecords = listOf(ghPreview))
        compose.setContent {
            MeshNotesTheme { NoteDetailContent(NoteDetail.of(stored), bob.publicKey, emptyMap(), null, {}, {}, {}, {}, { _, _ -> }, linkPreviewsEnabled = true) }
        }
        compose.onNodeWithText(ghTitle).performScrollTo().assertIsDisplayed()
        compose.onAllNodesWithContentDescription("Remove preview for github.com").assertCountEquals(0)
        compose.onAllNodesWithText("Fetch link previews").assertCountEquals(0)
    }

    @Test
    fun `the composer shows draft previews that can be dismissed before posting`() {
        val dismissed = ArrayList<String>()
        val previews = DraftsState(urls = listOf(gh, yt), drafts = mapOf(gh to DraftPreview.Ready(fetcher.fetch(gh)), yt to DraftPreview.Loading))
        compose.setContent {
            MeshNotesTheme {
                NewNoteContent(ComposeState(text = "$gh $yt", previews = previews), false, {}, {}, {}, {}, {}, onDismissPreview = { dismissed += it })
            }
        }
        compose.onNodeWithText(ghTitle).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Fetching a preview…").performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription("Remove preview for youtube.com").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Remove preview for github.com").performScrollTo().performClick()
        assertEquals(listOf(yt, gh), dismissed)
    }
}

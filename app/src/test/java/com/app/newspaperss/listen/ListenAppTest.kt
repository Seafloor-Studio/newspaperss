package com.app.newspaperss.listen

import android.app.Application
import android.content.Context
import android.content.Intent
import android.speech.tts.TextToSpeech
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.media3.common.Player
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.app.newspaperss.core.epub.EditionArticle
import com.app.newspaperss.core.epub.EditionDoc
import com.app.newspaperss.core.epub.EpubImage
import com.app.newspaperss.core.epub.EpubWriter
import com.app.newspaperss.data.AppDatabase
import com.app.newspaperss.data.EditionArticleEntity
import com.app.newspaperss.core.episodes.EpisodeKind
import com.app.newspaperss.core.listen.ListenTime
import com.app.newspaperss.data.ArticleEntity
import com.app.newspaperss.data.SourceEntity
import kotlinx.coroutines.launch
import com.app.newspaperss.data.EditionEntity
import com.app.newspaperss.data.EditionRepository
import com.app.newspaperss.data.EditionStatus
import com.app.newspaperss.edition.EditionBuilder
import com.app.newspaperss.data.SourceRepository
import com.app.newspaperss.data.insertNew
import com.app.newspaperss.edition.ArticleContent
import com.app.newspaperss.edition.ArticleContentProvider
import com.app.newspaperss.edition.BuildResult
import com.app.newspaperss.edition.EditionSettings
import androidx.compose.ui.test.assertIsEnabled
import com.app.newspaperss.settings.Recordings
import com.app.newspaperss.testutil.FakeSpeaker
import com.app.newspaperss.testutil.TestApp
import com.app.newspaperss.testutil.ViewModels
import com.app.newspaperss.testutil.closeAfter
import com.app.newspaperss.testutil.idleUntil
import com.app.newspaperss.testutil.transparentPng
import com.app.newspaperss.ui.edition.EditionDetailScreen
import com.app.newspaperss.ui.edition.EditionDetailViewModel
import com.app.newspaperss.ui.edition.ArticlePreviewScreen
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.semantics.getOrNull
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import androidx.compose.ui.test.junit4.StateRestorationTester
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream
import java.time.LocalDate

/** Listening to a real edition's book: the player, the edition page's button, the article view and the media controls. */
@RunWith(AndroidJUnit4::class)
@Config(application = TestApp::class, qualifiers = "w411dp-h891dp")
class ListenAppTest {
    @get:Rule(order = 0) val closeDb = closeAfter { db.close() }
    @get:Rule(order = 1) val compose = createComposeRule()
    @get:Rule(order = 2) val viewModels = ViewModels()

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
    private val editionsDir = File(app.filesDir, "editions").apply { mkdirs() }
    private val repo = EditionRepository(db, editionsDir)
    private val speaker = FakeSpeaker()
    private val progress = StoredListenProgress(app)
    private val player = ListenPlayer(speaker, progress, open = { ListenBook.open(repo, it) }, CoroutineScope(SupervisorJob() + Dispatchers.Main))
    private var connected = 0
    private val listening = Listening(player, progress, repo) { connected++ }

    private val knots = EditionArticle(
        title = "The Mathematician Who Counted Knots", sourceTitle = "Quanta Magazine", url = "https://example.com/knots",
        bodyHtml = "<p>Nobody could say how many knots there are. Then a teacher wrote a program.</p>" +
            "<figure><img src=\"images/table.png\"/><figcaption>Tait's table of knots</figcaption></figure>" +
            "<p>The count took a week.</p>",
        minutes = 4.0, author = "Erica Klarreich", images = listOf(EpubImage("images/table.png", "image/png", transparentPng(40, 30))),
    )
    private val lagos = EditionArticle(
        title = "Lagos Drivers Built Their Own App", sourceTitle = "Rest of World", url = "https://example.com/lagos",
        bodyHtml = "<p>The drivers met in a car park.</p>", minutes = 2.0,
    )

    /** An edition with its book written; returns its id. */
    private fun edition(title: String = "Thursday Morning Edition", vararg articles: EditionArticle = arrayOf(knots, lagos)): Long = runBlocking {
        val file = "${title.hashCode()}.epub"
        FileOutputStream(File(editionsDir, file)).use {
            EpubWriter.write(EditionDoc(title, LocalDate.of(2026, 10, 1), "urn:uuid:5b1f3c8e-0000-4000-8000-00000000000${articles.size}", articles.toList()), it)
        }
        val id = db.editions().insert(EditionEntity(title = title, status = EditionStatus.DELIVERED, fileName = file, articleCount = articles.size, minutes = articles.sumOf { it.minutes }))
        db.editions().insertArticles(articles.mapIndexed { i, a -> EditionArticleEntity(editionId = id, articleId = null, position = i, title = a.title, sourceTitle = a.sourceTitle, minutes = a.minutes) })
        id
    }

    /** An article heard to its end is said to be; not one skipped with ⏭, nor one the voice couldn't say all of. */
    @Test
    fun anArticleHeardToItsEndIsSaidToBeNotOneSkipped() {
        val id = edition()
        val heard = mutableListOf<Pair<Long, Int>>()
        val player = ListenPlayer(speaker, progress, open = { ListenBook.open(repo, it) }, CoroutineScope(SupervisorJob() + Dispatchers.Main), onHeard = { e, page -> heard += e to page })
        player.start(id)
        compose.idleUntil { player.state.value.script != null && speaker.queue.isNotEmpty() }
        while (player.state.value.at.page == 0) {
            speaker.sayNext()
            compose.idleUntil { speaker.queue.isNotEmpty() || player.state.value.at.page != 0 }
        }
        compose.idleUntil { player.state.value.at.page == 1 && speaker.queue.isNotEmpty() }
        assertEquals(listOf(id to 0), heard)

        speaker.fail()
        while (player.state.value.at.page == 1) {
            compose.idleUntil { speaker.queue.isNotEmpty() || player.state.value.at.page != 1 }
            if (player.state.value.at.page == 1) speaker.sayNext()
        }
        assertEquals("a line unsaid, not heard", listOf(id to 0), heard)

        player.seek(ListenPosition(1, 0))
        compose.idleUntil { player.state.value.at.page == 1 && player.state.value.script != null }
        player.next()
        compose.idleUntil { player.state.value.at.page == 2 }
        assertEquals("skipped, not heard", listOf(id to 0), heard)
        player.stop()
    }

    /** Listen around [player], with what the article view says about the voice playing. */
    private fun listenOf(
        player: ListenPlayer,
        reading: kotlinx.coroutines.flow.StateFlow<ReadingSpeaker.Now?> = kotlinx.coroutines.flow.MutableStateFlow(null),
        instead: kotlinx.coroutines.flow.StateFlow<PodcastSpeaker.Instead?> = kotlinx.coroutines.flow.MutableStateFlow(null),
        podcastVoice: kotlinx.coroutines.flow.StateFlow<com.app.newspaperss.settings.PodcastVoice?> = kotlinx.coroutines.flow.MutableStateFlow(null),
        voiceInstead: (Boolean) -> Unit = {},
    ) = Listening(player, progress, repo, podcastVoice = podcastVoice, instead = instead, reading = reading, voiceInstead = voiceInstead) {}

    private fun startAndWait(id: Long) {
        listening.start(id)
        compose.idleUntil { player.state.value.script != null }
    }

    @Test
    fun aPageThatPlaysItsEpisodeTakesTheEpisodesTimeNotItsText() = runBlocking {
        // 1,600 words, ten minutes read aloud, against a 15-minute episode.
        val transcript = EditionArticle(
            title = "Transcript: the ferry planner", sourceTitle = "The Example Show", url = "https://example.com/t",
            bodyHtml = "<p>" + List(160) { (1..10).joinToString(" ") { "word" } + "." }.joinToString(" ") + "</p>", minutes = 8.0,
        )
        FileOutputStream(File(editionsDir, "f.epub")).use {
            EpubWriter.write(EditionDoc("Friday Morning Edition", LocalDate.of(2026, 10, 2), "urn:uuid:5b1f3c8e-0000-4000-8000-000000000020", listOf(transcript, lagos)), it)
        }
        val source = db.sources().insert(SourceEntity(url = "https://example.com/feed", title = "The Example Show"))
        val article = db.articles().insertIgnoring(
            ArticleEntity(sourceId = source, guid = "t", url = transcript.url, title = transcript.title, episodeKind = EpisodeKind.TRANSCRIPT, audioUrl = "https://cdn.example/t.mp3", audioSeconds = 900),
        )
        val id = db.editions().insert(EditionEntity(title = "Friday Morning Edition", status = EditionStatus.DELIVERED, fileName = "f.epub", articleCount = 2, minutes = 10.0))
        db.editions().insertArticles(
            listOf(
                EditionArticleEntity(editionId = id, articleId = article, position = 0, title = transcript.title, sourceTitle = transcript.sourceTitle, minutes = transcript.minutes),
                EditionArticleEntity(editionId = id, articleId = null, position = 1, title = lagos.title, sourceTitle = lagos.sourceTitle, minutes = lagos.minutes),
            ),
        )

        val book = ListenBook.open(repo, id, Readings(db, { Recordings() }))!!

        assertEquals(15.0, book.pages[0].minutes, 0.001)
        assertEquals(ListenTime.fromReading(2.0), book.pages[1].minutes, 0.001)
    }

    /** An audio version whose post plays it is passed over: nothing to say, and no time of its own. */
    @Test
    fun anAudioVersionWhosePostPlaysItIsPassedOver() = runBlocking {
        val version = EditionArticle(title = "Audio version of October 15", sourceTitle = "The Example Letter", url = "https://example.com/v", bodyHtml = "<p>Listen to this post.</p>", minutes = 1.0)
        val essay = EditionArticle(
            title = "October 15", sourceTitle = "The Example Letter", url = "https://example.com/e",
            bodyHtml = "<p>" + List(160) { (1..10).joinToString(" ") { "word" } + "." }.joinToString(" ") + "</p>", minutes = 8.0,
        )
        FileOutputStream(File(editionsDir, "v.epub")).use {
            EpubWriter.write(EditionDoc("Friday Morning Edition", LocalDate.of(2026, 10, 2), "urn:uuid:5b1f3c8e-0000-4000-8000-000000000021", listOf(version, essay)), it)
        }
        val source = db.sources().insert(SourceEntity(url = "https://example.com/feed", title = "The Example Letter"))
        val versionId = db.articles().insertIgnoring(
            ArticleEntity(sourceId = source, guid = "v", url = version.url, title = version.title, episodeKind = EpisodeKind.AUDIO_VERSION, audioUrl = "https://cdn.example/v.mp3", audioSeconds = 600, episodePair = "e"),
        )
        val essayId = db.articles().insertIgnoring(ArticleEntity(sourceId = source, guid = "e", url = essay.url, title = essay.title, episodeKind = EpisodeKind.ARTICLE, episodePair = "v"))
        val id = db.editions().insert(EditionEntity(title = "Friday Morning Edition", status = EditionStatus.DELIVERED, fileName = "v.epub", articleCount = 2, minutes = 9.0))
        db.editions().insertArticles(
            listOf(
                EditionArticleEntity(editionId = id, articleId = versionId, position = 0, title = version.title, sourceTitle = version.sourceTitle, minutes = version.minutes),
                EditionArticleEntity(editionId = id, articleId = essayId, position = 1, title = essay.title, sourceTitle = essay.sourceTitle, minutes = essay.minutes),
            ),
        )

        val readings = Readings(db, { Recordings() })
        val book = ListenBook.open(repo, id, readings)!!

        assertTrue(book.script(0)!!.lines.isEmpty())
        assertEquals(0.0, book.pages[0].minutes, 0.001)
        assertEquals("its recording counted on its post's page", 10.0, book.pages[1].minutes, 0.001)

        // Opened again once its post no longer plays it (its label corrected): found as it is now, not as last time.
        db.articles().setEpisodeKind(source, "e", EpisodeKind.TRANSCRIPT)
        val again = ListenBook.open(repo, id, readings)!!
        assertEquals("https://cdn.example/v.mp3", readings.at(id, 0)?.url)
        assertTrue(again.script(0)!!.lines.isNotEmpty())
    }

    /**
     * A notes post's episode plays once the edition is over, after "That's all for today", on a
     * page of its own; the notes are read in their place.
     */
    @Test
    fun aNotesPostsEpisodePlaysAfterTheClosingPage() {
        val notes = EditionArticle(
            title = "Episode 12: The ferry planner", sourceTitle = "The Example Show", url = "https://example.com/12",
            bodyHtml = "<p>This week we talk to a ferry planner.</p>", minutes = 1.0,
        )
        FileOutputStream(File(editionsDir, "n.epub")).use {
            EpubWriter.write(EditionDoc("Saturday Morning Edition", LocalDate.of(2026, 10, 3), "urn:uuid:5b1f3c8e-0000-4000-8000-000000000030", listOf(notes, lagos)), it)
        }
        val id = runBlocking {
            val source = db.sources().insert(SourceEntity(url = "https://example.com/feed", title = "The Example Show"))
            val article = db.articles().insertIgnoring(
                ArticleEntity(sourceId = source, guid = "12", url = notes.url, title = notes.title, episodeKind = EpisodeKind.NOTES, audioUrl = "https://cdn.example/12.mp3", audioSeconds = 2_280),
            )
            db.editions().insert(EditionEntity(title = "Saturday Morning Edition", status = EditionStatus.DELIVERED, fileName = "n.epub", articleCount = 2, minutes = 3.0)).also { id ->
                db.editions().insertArticles(
                    listOf(
                        EditionArticleEntity(editionId = id, articleId = article, position = 0, title = notes.title, sourceTitle = notes.sourceTitle, minutes = notes.minutes),
                        EditionArticleEntity(editionId = id, articleId = null, position = 1, title = lagos.title, sourceTitle = lagos.sourceTitle, minutes = lagos.minutes),
                    ),
                )
            }
        }
        val readings = Readings(db, { Recordings() })
        val player = ListenPlayer(speaker, progress, open = { ListenBook.open(repo, it, readings) }, CoroutineScope(SupervisorJob() + Dispatchers.Main))

        player.start(id)
        compose.idleUntil { player.state.value.script != null }
        val pages = player.state.value.pages
        assertEquals(listOf(false, false, true, false), pages.map { it.end })
        assertEquals(listOf(false, false, false, true), pages.map { it.episode })
        assertEquals(38.0, pages[3].minutes, 0.001)
        assertEquals("https://cdn.example/12.mp3", readings.at(id, 3)?.url)
        assertNull("the notes are read in their place", readings.at(id, 0))

        // Without the recording's speaker, the voice says the episode page's lines: its heading and marks.
        val heard = mutableListOf<String>()
        while (speaker.queue.isNotEmpty() && player.state.value.at.page < 3) {
            heard += speaker.sayNext()
            compose.idleUntil { speaker.queue.isNotEmpty() || player.state.value.finished }
        }
        val end = heard.indexOf("That's all for today.")
        assertTrue(heard.toString(), heard.indexOf("This week we talk to a ferry planner.") in 0 until end)
        compose.idleUntil { player.state.value.at.page == 3 && speaker.queue.isNotEmpty() }
        assertEquals("The Example Show", speaker.sayNext())
        // Into the episodes, the edition is heard: Resume and "Finish it first?" are about the paper.
        assertTrue(progress.finished(id))
        assertNull("where it is in an episode isn't kept", listening.saved(id))
        assertEquals("the edition's own length, not the episode's", player.state.value.secondsTotal, player.state.value.secondsIn, 0.001)
        // The episode's time is its marks', not its heading's: at "19:00", 19 minutes in.
        player.seek(ListenPosition(3, 2 + 38))
        compose.idleUntil { player.state.value.at == ListenPosition(3, 40) }
        assertEquals(19 * 60.0, player.state.value.secondsInPage, 1.0)
        // ⏮ from its start lands on the closing page, which doesn't make the edition unfinished again.
        player.seek(ListenPosition(3, 0))
        compose.idleUntil { player.state.value.at == ListenPosition(3, 0) }
        player.pause()
        player.previous()
        compose.idleUntil { player.state.value.at.page == 2 }
        assertTrue(progress.finished(id))

        compose.setContent(playing(id, player))
        player.seek(ListenPosition(3, 0))
        compose.idleUntil { player.state.value.at.page == 3 && compose.onAllNodesWithText("0:30", substring = true).fetchSemanticsNodes().isNotEmpty() }
        player.pause()
        compose.idleUntil { !player.state.value.playing }
        compose.waitForIdle()
        compose.onAllNodesWithText("Tap a time to play from there.").fetchSemanticsNodes().let { assertEquals("paused, a tap doesn't play", 0, it.size) }
        player.play()
        compose.idleUntil { compose.onAllNodesWithText("Tap a time to play from there.").fetchSemanticsNodes().isNotEmpty() }
        player.seek(ListenPosition(1, 0))
        compose.idleUntil { player.state.value.at.page == 1 && compose.onAllNodesWithText("The drivers met in a car park.").fetchSemanticsNodes().isNotEmpty() }
        // From the edition, one tap to the episodes after it; on one, its own times and how to move in it.
        compose.onNodeWithText("Then 1 episode ›").performClick()
        compose.idleUntil { player.state.value.at.page == 3 }
        compose.onNodeWithText("Episode 1 of 1 · 0 min in · 38 min left").assertIsDisplayed()
        compose.onNodeWithText("Tap a time to play from there.").assertExists()
        compose.onAllNodesWithText("Then 1 episode ›").fetchSemanticsNodes().let { assertEquals("not on the episode itself", 0, it.size) }
        player.seek(ListenPosition(3, 2 + 38))
        compose.idleUntil { player.state.value.at == ListenPosition(3, 40) }
        compose.onNodeWithText("Episode 1 of 1 · 19 min in · 19 min left").assertIsDisplayed()
        // Back in the edition, the episode picked again carries on from where it got.
        player.seek(ListenPosition(1, 0))
        compose.idleUntil { player.state.value.at.page == 1 && compose.onAllNodesWithText("Then 1 episode ›").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Then 1 episode ›").performClick()
        compose.idleUntil { player.state.value.at.page == 3 }
        assertEquals(ListenPosition(3, 40), player.state.value.at)
        // So does Listen started at it from a closed player, as the article view's Listen does.
        player.stop()
        player.start(id, ListenPosition(3, 0))
        compose.idleUntil { player.state.value.script != null }
        assertEquals(ListenPosition(3, 40), player.state.value.at)
        player.stop()
    }

    @Test
    fun theBookIsReadArticleByArticleWithItsPicturesThenItsClosingPage() {
        val id = edition()
        startAndWait(id)
        val heard = mutableListOf<String>()
        while (speaker.queue.isNotEmpty()) {
            heard += speaker.sayNext()
            compose.idleUntil { speaker.queue.isNotEmpty() || player.state.value.finished }
        }
        assertEquals(
            listOf(
                "Quanta Magazine", "The Mathematician Who Counted Knots", "By Erica Klarreich",
                "Nobody could say how many knots there are.", "Then a teacher wrote a program.", "Image: Tait's table of knots", "The count took a week.",
                "Rest of World", "Lagos Drivers Built Their Own App", "The drivers met in a car park.",
            ),
            heard.take(10),
        )
        assertEquals("That's all for today.", heard[10])
        assertTrue(progress.finished(id))
        assertEquals(1, connected)
    }

    @Test
    fun whereItWasLeftIsKeptForTheMostRecentEditions() {
        val stored = StoredListenProgress(app, now = { System.nanoTime() })
        for (id in 1L..12L) stored.set(id, ListenPosition(1, 2))
        assertNull(stored.get(1))
        assertEquals(ListenPosition(1, 2), stored.get(12))
        assertEquals(12L, stored.unfinished().first())
        stored.finish(12)
        assertTrue(stored.finished(12))
        assertFalse(12L in stored.unfinished())
        assertEquals(10, stored.unfinished().size + 1)
    }

    @Test
    fun theEditionPageOffersListenThenResumeAndYesterdaysPaperFirst() {
        val yesterday = edition("Wednesday Morning Edition", lagos)
        val today = edition()
        progress.set(yesterday, ListenPosition(0, 1))
        val vm = viewModels.add(EditionDetailViewModel(repo, today) {})
        var openedPlayer = 0
        compose.setContent { EditionDetailScreen(vm, onBack = {}, listening = listening, onOpenPlayer = { openedPlayer++ }) }
        // 6 minutes to read is 9 to hear.
        compose.idleUntil { compose.onAllNodesWithText("Listen · about 9 min").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Listen · about 9 min").performClick()
        compose.idleUntil { compose.onAllNodesWithText("Finish Wednesday Morning Edition first?").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Finish Wednesday Morning Edition first?").assertIsDisplayed()
        compose.onNodeWithText("Finish it").performClick()
        compose.idleUntil { player.state.value.script != null }
        assertEquals(yesterday, player.state.value.editionId)
        // Where it was left: its second line.
        assertEquals("Lagos Drivers Built Their Own App", speaker.queue.first().text)
        assertEquals(1, openedPlayer)

        // Playing yesterday's; today's still says Listen, and starting it now is the choice made.
        compose.onNodeWithText("Listen · about 9 min").performClick()
        compose.idleUntil { compose.onAllNodesWithText("Start this one").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Start this one").performClick()
        compose.idleUntil { player.state.value.editionId == today && player.state.value.script != null }
        compose.onNodeWithText("Listening · Open player").performClick()
        assertEquals(3, openedPlayer)

        player.next()
        player.pause()
        compose.idleUntil { compose.onAllNodesWithText("Resume · 3 min left").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Resume · 3 min left").assertIsDisplayed()
    }

    /**
     * Listen is on every edition whose book is still here, whatever it says about sending: ready,
     * sent, or released as not sent when a newer one was made, which may have been heard part way.
     * Not on one being made, one that couldn't be made, or one whose book is gone.
     */
    @Test
    fun everyEditionWithItsBookOffersListenAndWhereItWasLeft() {
        val cases = listOf(
            Triple(EditionStatus.READY, null, true),
            Triple(EditionStatus.DELIVERED, null, true),
            Triple(EditionStatus.FAILED, EditionBuilder.NOT_SENT, true),
            Triple(EditionStatus.FAILED, "Couldn't reach any of your sources.", false),
            Triple(EditionStatus.BUILDING, null, false),
        )
        var showing by mutableStateOf<EditionDetailViewModel?>(null)
        compose.setContent { showing?.let { vm -> key(vm) { EditionDetailScreen(vm, onBack = {}, listening = listening, onOpenPlayer = {}) } } }
        fun show(id: Long) {
            showing = viewModels.add(EditionDetailViewModel(repo, id) {})
            compose.idleUntil { compose.onAllNodesWithText("Contents").fetchSemanticsNodes().isNotEmpty() }
        }
        for ((status, error, offered) in cases) {
            val id = edition("$status $error")
            runBlocking { db.editions().update(db.editions().byId(id)!!.copy(status = status, error = error, released = com.app.newspaperss.data.releasedBy(error))) }
            progress.set(id, ListenPosition(1, 0))
            show(id)
            assertEquals("$status $error", offered, compose.onAllNodesWithText("Resume · 3 min left").fetchSemanticsNodes().isNotEmpty())
            if (offered) {
                compose.onNodeWithText("Resume · 3 min left").performClick()
                compose.idleUntil { player.state.value.editionId == id && player.state.value.at.page == 1 }
                player.stop()
            }
        }
        // Its book gone, a sent one has nothing to read aloud.
        val gone = edition("Gone")
        runBlocking { File(editionsDir, db.editions().byId(gone)!!.fileName!!).delete() }
        show(gone)
        compose.onNodeWithText("This edition's file has been deleted, so it can't be sent or opened.").assertExists()
        assertEquals(0, compose.onAllNodesWithText("Listen", substring = true).fetchSemanticsNodes().size)
    }

    /**
     * An edition released by a real second build, not one given "not sent" by hand: its page
     * still offers Listen where it was left, Mark as sent, Save a copy, and its articles to read.
     */
    @Test
    fun anEditionReleasedByTheNextBuildStillOffersItsBook() {
        val sources = SourceRepository(db)
        val content = ArticleContentProvider { a, _, _, _ -> ArticleContent(a.title, null, "<p>${a.title} first. ${a.title} second.</p>", wordCount = 600) }
        val builder = EditionBuilder(db, content, editionsDir)
        suspend fun article(feed: String, guid: String) {
            val source = sources.addFeed("https://$feed.example/feed", feed)
            db.articles().insertNew(listOf(ArticleEntity(sourceId = source, guid = guid, url = "https://$feed.example/$guid", title = "$feed $guid")))
        }
        val first = runBlocking {
            article("a", "a1")
            article("b", "b1")
            builder.build(EditionSettings()) as BuildResult.Built
        }.editionId
        progress.set(first, ListenPosition(1, 0))
        runBlocking {
            article("c", "c1")
            builder.build(EditionSettings()) as BuildResult.Built
        }
        assertEquals(EditionStatus.FAILED, runBlocking { db.editions().byId(first) }!!.status)

        var read: Int? = null
        val vm = viewModels.add(EditionDetailViewModel(repo, first) {})
        compose.setContent { EditionDetailScreen(vm, onBack = {}, onReadArticle = { read = it }, listening = listening, onOpenPlayer = {}) }
        compose.idleUntil { compose.onAllNodesWithText("Contents").fetchSemanticsNodes().isNotEmpty() }

        compose.onNodeWithText("Mark as sent").assertIsEnabled()
        compose.onNodeWithText("b b1").performClick()
        assertEquals(1, read)
        compose.onNodeWithText("Resume", substring = true).performClick()
        compose.idleUntil { player.state.value.editionId == first && player.state.value.at.page == 1 }
        player.stop()
        compose.onNodeWithContentDescription("More options").performClick()
        compose.onNodeWithText("Save a copy…").assertExists()
    }

    /**
     * The morning's build releases the ready edition whose page is open and which is being
     * listened to: the page keeps Listen (and with it the audio line, which shows on the same
     * condition), gains Mark as sent, and the player carries on.
     */
    @Test
    fun anEditionReleasedWhileItsPageIsOpenKeepsListenAndPlaysOn() {
        val id = edition("Thursday Morning Edition")
        runBlocking { db.editions().update(db.editions().byId(id)!!.copy(status = EditionStatus.READY)) }
        val vm = viewModels.add(EditionDetailViewModel(repo, id) {})
        compose.setContent { EditionDetailScreen(vm, onBack = {}, listening = listening, onOpenPlayer = {}) }
        compose.idleUntil { compose.onAllNodesWithText("Listen", substring = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Listen", substring = true).performClick()
        compose.idleUntil { player.state.value.editionId == id && player.state.value.playing }

        // As EditionBuilder.releaseUndelivered does when the next edition is planned.
        runBlocking { db.editions().update(db.editions().byId(id)!!.copy(status = EditionStatus.FAILED, error = EditionBuilder.NOT_SENT, released = com.app.newspaperss.data.releasedBy(EditionBuilder.NOT_SENT))) }
        compose.idleUntil { compose.onAllNodesWithText(EditionBuilder.NOT_SENT).fetchSemanticsNodes().isNotEmpty() }

        assertTrue("Listen stays", compose.onAllNodesWithText("Listen", substring = true).fetchSemanticsNodes().isNotEmpty())
        compose.onNodeWithText("Mark as sent").assertIsEnabled()
        assertEquals(id, player.state.value.editionId)
        assertTrue(player.state.value.playing)
        player.stop()
    }

    @Test
    fun yesterdaysPaperQuestionSurvivesTheScreenBeingRecreated() {
        val yesterday = edition("Wednesday Morning Edition", lagos)
        val today = edition()
        progress.set(yesterday, ListenPosition(0, 1))
        val vm = viewModels.add(EditionDetailViewModel(repo, today) {})
        val restoration = StateRestorationTester(compose)
        restoration.setContent { EditionDetailScreen(vm, onBack = {}, listening = listening, onOpenPlayer = {}) }
        compose.idleUntil { compose.onAllNodesWithText("Listen · about 9 min").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Listen · about 9 min").performClick()
        compose.idleUntil { compose.onAllNodesWithText("Finish Wednesday Morning Edition first?").fetchSemanticsNodes().isNotEmpty() }

        restoration.emulateSavedInstanceStateRestore()

        compose.idleUntil { compose.onAllNodesWithText("Finish Wednesday Morning Edition first?").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Finish it").performClick()
        compose.idleUntil { player.state.value.script != null }
        assertEquals(yesterday, player.state.value.editionId)
    }

    @Test
    fun yesterdaysPaperFinishedMeanwhileIsNotAskedAboutAgainOnRestore() {
        val yesterday = edition("Wednesday Morning Edition", lagos)
        val today = edition()
        progress.set(yesterday, ListenPosition(0, 1))
        val vm = viewModels.add(EditionDetailViewModel(repo, today) {})
        val restoration = StateRestorationTester(compose)
        restoration.setContent { EditionDetailScreen(vm, onBack = {}, listening = listening, onOpenPlayer = {}) }
        compose.idleUntil { compose.onAllNodesWithText("Listen · about 9 min").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Listen · about 9 min").performClick()
        compose.idleUntil { compose.onAllNodesWithText("Finish Wednesday Morning Edition first?").fetchSemanticsNodes().isNotEmpty() }

        // Finished on another screen, or its file pruned, while the app was away.
        progress.finish(yesterday)
        restoration.emulateSavedInstanceStateRestore()

        compose.idleUntil { compose.onAllNodesWithText("Finish Wednesday Morning Edition first?").fetchSemanticsNodes().isEmpty() }
    }

    @Test
    fun theContentsDontComeBackOverAPlayerWithNothingInIt() {
        val id = edition()
        startAndWait(id)
        val restoration = StateRestorationTester(compose)
        restoration.setContent(playing(id))
        compose.idleUntil { compose.onAllNodes(hasContentDescription("Contents")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Contents").performClick()
        compose.onNodeWithText("Thursday Morning Edition").assertIsDisplayed()

        // As after Android ended the app: the screen comes back, the player starts empty.
        player.stop()
        compose.idleUntil { player.state.value.pages.isEmpty() }
        restoration.emulateSavedInstanceStateRestore()

        compose.waitForIdle()
        compose.onNodeWithText("Close").assertDoesNotExist()
    }

    @Test
    fun theOpenContentsSurviveTheScreenBeingRecreated() {
        val id = edition()
        startAndWait(id)
        val restoration = StateRestorationTester(compose)
        restoration.setContent(playing(id))
        compose.idleUntil { compose.onAllNodes(hasContentDescription("Contents")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Contents").performClick()
        compose.onNodeWithText("Thursday Morning Edition").assertIsDisplayed()

        restoration.emulateSavedInstanceStateRestore()

        compose.onNodeWithText("Thursday Morning Edition").assertIsDisplayed()
        compose.onNodeWithText("Close").performClick()
        compose.onNodeWithText("Thursday Morning Edition").assertDoesNotExist()
    }

    /** A transcript's episode reaches its lines only by a guess, so the page doesn't mark one. */
    @Test
    fun aTranscriptsEpisodeDoesntMarkALineItCanOnlyGuess() {
        val id = edition()
        startAndWait(id)
        val now = kotlinx.coroutines.flow.MutableStateFlow<ReadingSpeaker.Now?>(
            ReadingSpeaker.Now(id, 0, Reading("https://cdn.example/e.mp3", 900, own = true, bodyLine = 3, starts = listOf(0.0), episode = true), voiceInstead = false),
        )
        compose.setContent(playing(id, reading = now))
        compose.idleUntil { compose.onAllNodesWithText("Nobody could say", substring = true).fetchSemanticsNodes().isNotEmpty() }
        while (speaker.queue.firstOrNull()?.text != "Nobody could say how many knots there are.") speaker.sayNext()
        speaker.startNext()
        compose.idleUntil { player.state.value.script?.lines?.getOrNull(player.state.value.at.line)?.spoken == "Nobody could say how many knots there are." }
        compose.onNodeWithText("The transcript has no timings, so the page doesn't follow the episode.").assertExists()
        assertEquals(emptyList<String>(), underlined("Nobody could say"))
        // Nothing followed, so nothing to come back to.
        compose.onNodeWithText("The count took a week.").performTouchInput { swipeDown() }
        compose.onNodeWithText("Back to where it's reading").assertDoesNotExist()
        // Paused, the page still says why it marks nothing.
        compose.onNodeWithContentDescription("Pause").performClick()
        compose.onNodeWithText("no timings", substring = true).assertExists()
        compose.onNodeWithContentDescription("Play").performClick()

        // The voice reading it instead says each line, so it marks them.
        now.value = now.value!!.copy(voiceInstead = true)
        compose.idleUntil { underlined("Nobody could say") == listOf("Nobody could say how many knots there are.") }
        compose.onNodeWithText("no timings", substring = true).assertDoesNotExist()
    }

    /** The notes over a page are its first row, so they leave the screen to the article once it's scrolled. */
    @Test
    fun thePagesNotesScrollAwayWithIt() {
        val id = edition()
        startAndWait(id)
        val now = kotlinx.coroutines.flow.MutableStateFlow<ReadingSpeaker.Now?>(
            ReadingSpeaker.Now(id, 0, Reading("https://cdn.example/e.mp3", 900, own = true, bodyLine = 3, starts = listOf(0.0), episode = true), voiceInstead = false),
        )
        compose.setContent(playing(id, reading = now))
        compose.idleUntil { compose.onAllNodesWithText("Have the voice read it instead").fetchSemanticsNodes().isNotEmpty() }
        // In the page's own list, where a page that fills the screen scrolls them off it.
        val inThePage = hasAnyAncestor(hasScrollToIndexAction())
        compose.onNode(hasText("Have the voice read it instead") and inThePage).assertIsDisplayed()
        compose.onNode(hasText("no timings", substring = true) and inThePage).assertIsDisplayed()
    }

    /** The page turns to the paragraph the voice is in, not the one before it, however tall that is. */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE) // Text that wraps, so a paragraph can be taller than the screen.
    fun thePageFollowsTheVoiceToItsOwnParagraph() {
        val tall = (1..300).joinToString(" ") { "Sentence $it takes room on the page." }
        val id = edition("Friday Morning Edition", EditionArticle(title = "A long one", sourceTitle = "S", url = "https://example.com/long", bodyHtml = "<p>It starts.</p><p>$tall</p><p>The line after it.</p>", minutes = 9.0))
        startAndWait(id)
        compose.setContent(playing(id))
        compose.idleUntil { compose.onAllNodesWithText("It starts.").fetchSemanticsNodes().isNotEmpty() }

        assertFalse(compose.onNode(hasText("The line after it.")).isDisplayed())
        val line = player.state.value.script!!.lines.indexOfFirst { it.spoken == "The line after it." }
        player.seek(ListenPosition(0, line))

        compose.idleUntil { compose.onAllNodesWithText("The line after it.").fetchSemanticsNodes().isNotEmpty() && compose.onNode(hasText("The line after it.")).isDisplayed() }
    }

    /** A tap reads from a sentence of the article; the notes over it aren't the article. */
    @Test
    fun aTapOnTheNotesOverThePageDoesntMoveTheVoice() {
        val id = edition()
        startAndWait(id)
        val now = kotlinx.coroutines.flow.MutableStateFlow<ReadingSpeaker.Now?>(
            ReadingSpeaker.Now(id, 0, Reading("https://cdn.example/e.mp3", 900, own = true, bodyLine = 3, starts = listOf(0.0), episode = true), voiceInstead = false),
        )
        compose.setContent(playing(id, reading = now, banner = com.app.newspaperss.ui.components.Banner("Transcript of an episode. Listen plays the episode in its place.")))
        compose.idleUntil { compose.onAllNodesWithText("Transcript of an episode.", substring = true).fetchSemanticsNodes().isNotEmpty() }
        val at = player.state.value.at

        for (note in listOf("Transcript of an episode.", "Playing its episode", "no timings")) {
            compose.onNodeWithText(note, substring = true).performTouchInput { click() }
            compose.waitForIdle()
            assertEquals(note, at, player.state.value.at)
        }
    }

    /** Heard to the end, the player rests on the last page, not playing: nothing there is "paused". */
    @Test
    fun anEditionHeardToTheEndDoesntCallItsLastRecordingPaused() {
        val id = edition("Short", knots.copy(bodyHtml = "<p>One line.</p>", images = emptyList()))
        startAndWait(id)
        val now = kotlinx.coroutines.flow.MutableStateFlow<ReadingSpeaker.Now?>(null)
        compose.setContent(playing(id, reading = now))
        while (!player.state.value.finished) {
            compose.idleUntil { speaker.queue.isNotEmpty() || player.state.value.finished }
            if (speaker.queue.isNotEmpty()) speaker.sayNext()
        }
        compose.idleUntil { compose.onAllNodesWithText("You've heard the whole edition.").fetchSemanticsNodes().isNotEmpty() }
        now.value = ReadingSpeaker.Now(id, player.state.value.at.page, Reading("https://cdn.example/r.mp3", 130, own = false, bodyLine = 3, starts = listOf(0.0)), voiceInstead = false)
        compose.waitForIdle()
        assertEquals(0, shown("recorded reading", substring = true))
    }

    /** Paused, the recording's note and its switch stay: the choice is as much use before Play is pressed again. */
    @Test
    fun pausedARecordingsNoteAndItsSwitchStay() {
        val id = edition()
        startAndWait(id)
        val now = kotlinx.coroutines.flow.MutableStateFlow<ReadingSpeaker.Now?>(
            ReadingSpeaker.Now(id, 0, Reading("https://cdn.example/r.mp3", 130, own = false, bodyLine = 3, starts = listOf(0.0)), voiceInstead = false),
        )
        val asked = mutableListOf<Boolean>()
        compose.setContent(playing(id, reading = now, onVoiceInstead = { asked += it }))
        compose.idleUntil { compose.onAllNodesWithText("Playing its recorded reading · 2 min.").fetchSemanticsNodes().isNotEmpty() }

        player.pause()
        compose.idleUntil { compose.onAllNodesWithText("Paused in its recorded reading · 2 min.").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Have the voice read it instead").performClick()
        assertEquals(listOf(true), asked)
    }

    @Test
    fun anArticlePlayingItsRecordingSaysSoAndOffersTheVoiceInstead() {
        val id = edition()
        startAndWait(id)
        val now = kotlinx.coroutines.flow.MutableStateFlow<ReadingSpeaker.Now?>(
            ReadingSpeaker.Now(id, 0, Reading("https://cdn.example/r.mp3", 130, own = false, bodyLine = 3, starts = listOf(0.0)), voiceInstead = false),
        )
        val asked = mutableListOf<Boolean>()
        compose.setContent(playing(id, reading = now, onVoiceInstead = { asked += it }))

        compose.idleUntil { compose.onAllNodesWithText("Playing its recorded reading · 2 min.").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Have the voice read it instead").performClick()
        assertEquals(listOf(true), asked)

        now.value = now.value!!.copy(voiceInstead = true)
        compose.onNodeWithText("Play its recorded reading").performClick()
        assertEquals(listOf(true, false), asked)

        // Only on its own article.
        compose.onNodeWithContentDescription("Next article").performClick()
        compose.idleUntil { player.state.value.at.page == 1 }
        compose.onNodeWithText("recorded reading", substring = true).assertDoesNotExist()
    }

    @Test
    fun thePlayingViewFollowsTheVoiceAndATappedSentenceIsReadFromThere() {
        val id = edition()
        startAndWait(id)
        compose.setContent(playing(id))
        compose.idleUntil { compose.onAllNodesWithText("Tait's table of knots").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Tait's table of knots").assertIsDisplayed()
        compose.onNodeWithContentDescription("Pause").performClick()
        assertFalse(player.state.value.playing)
        compose.onNodeWithContentDescription("Play").performClick()
        assertTrue(player.state.value.playing)

        // The paragraph's second sentence: near the end of its text.
        compose.onNodeWithText("Nobody could say", substring = true).performTouchInput { click(centerRight.copy(x = right - 4f)) }
        compose.idleUntil { speaker.queue.firstOrNull()?.text == "Then a teacher wrote a program." }
        compose.onNodeWithContentDescription("Next sentence").performClick()
        assertEquals("Image: Tait's table of knots", speaker.queue.first().text)
        compose.onNodeWithContentDescription("Back a sentence").performClick()
        compose.onNodeWithContentDescription("Next article").performClick()
        compose.idleUntil { player.state.value.at.page == 1 && compose.onAllNodesWithText("The drivers met in a car park.").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Previous article").performClick()
        compose.idleUntil { player.state.value.at.page == 0 }

        compose.onNodeWithContentDescription("Speed 1×. Change speed").performClick()
        assertEquals(1.2f, player.state.value.speed)

        compose.onNodeWithContentDescription("Contents").performClick()
        compose.onNode(hasText("Lagos Drivers Built Their Own App") and hasAnyAncestor(isDialog())).performClick()
        compose.idleUntil { player.state.value.at.page == 1 }
    }

    /**
     * One view for reading and listening: Listen from the article preview plays in place, the
     * player under the page, the sentence being read marked, a tapped sentence read from while it
     * plays (not while paused), and the page turning with the voice and the voice with the page.
     */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun thePreviewListensInPlaceAndTurnsWithTheVoice() {
        val id = edition()
        compose.setContent {
            ArticlePreviewScreen(
                loadFile = { repo.byId(id)?.let(repo::fileOf) }, position = 0, title = "Thursday Morning Edition", onBack = {},
                onListen = { listening.start(id, ListenPosition(it, 0)) }, listen = listenOf(player), editionId = id,
            )
        }
        compose.idleUntil { compose.onAllNodesWithText("Nobody could say", substring = true).fetchSemanticsNodes().isNotEmpty() }
        assertTrue("no player before Listen", compose.onAllNodes(hasContentDescription("Pause")).fetchSemanticsNodes().isEmpty())

        compose.onNodeWithContentDescription("Listen from here").performClick()
        compose.idleUntil { player.state.value.editionId == id && player.state.value.playing && player.state.value.script != null }
        compose.onNodeWithContentDescription("Pause").assertExists()
        compose.onNodeWithContentDescription("Listen from here").assertDoesNotExist()
        // The sentence being read is underlined in the page, once the voice reaches it past the heading.
        while (speaker.queue.firstOrNull()?.text != "Nobody could say how many knots there are.") speaker.sayNext()
        speaker.startNext()
        compose.idleUntil { underlined("Nobody could say") == listOf("Nobody could say how many knots there are.") }

        // Playing, a tapped sentence is read from.
        tapWord(hasText("Nobody could say", substring = true), "program")
        compose.idleUntil { speaker.queue.firstOrNull()?.text == "Then a teacher wrote a program." }

        // The voice going on to the next article turns the page.
        compose.onNodeWithContentDescription("Next article").performClick()
        compose.idleUntil { compose.onAllNodesWithText("The drivers met in a car park.").fetchSemanticsNodes().isNotEmpty() }
        // Back a page, by the voice, and the page follows it there too.
        compose.onNodeWithContentDescription("Previous article").performClick()
        compose.idleUntil { compose.onAllNodesWithText("Nobody could say", substring = true).fetchSemanticsNodes().isNotEmpty() && player.state.value.at.page == 0 }

        // Paused, a tap on a sentence doesn't move the voice.
        compose.onNodeWithContentDescription("Pause").performClick()
        val at = player.state.value.at
        tapWord(hasText("Nobody could say", substring = true), "program")
        compose.waitForIdle()
        assertEquals(at, player.state.value.at)
        assertFalse(player.state.value.playing)

        // Paused, the page's "Next" line turns only the page: the voice stays where it was, quiet.
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Next:", substring = true))
        tapWord(hasText("Next:", substring = true), "Lagos")
        compose.idleUntil { compose.onAllNodesWithText("The drivers met in a car park.").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(at, player.state.value.at)
        assertFalse(player.state.value.playing)
        // On another article than the voice's, Listen from here is offered again.
        compose.onNodeWithContentDescription("Listen from here").assertExists()
        player.stop()
    }

    /**
     * The one view, open at the page [player] is on, as the bar and the notification open it.
     * Its top bar has the article's title; "Thursday Morning Edition" is the edition's, in Contents.
     */
    private fun playing(
        id: Long,
        player: ListenPlayer = this.player,
        textSize: com.app.newspaperss.settings.PreviewTextSize? = com.app.newspaperss.settings.PreviewTextSize.DEFAULT,
        reading: kotlinx.coroutines.flow.StateFlow<ReadingSpeaker.Now?> = kotlinx.coroutines.flow.MutableStateFlow(null),
        onVoiceInstead: (Boolean) -> Unit = {},
        instead: kotlinx.coroutines.flow.StateFlow<PodcastSpeaker.Instead?> = kotlinx.coroutines.flow.MutableStateFlow(null),
        podcastVoice: kotlinx.coroutines.flow.StateFlow<com.app.newspaperss.settings.PodcastVoice?> = kotlinx.coroutines.flow.MutableStateFlow(null),
        banner: com.app.newspaperss.ui.components.Banner? = null,
    ): @androidx.compose.runtime.Composable () -> Unit {
        val at = player.state.value.at.page
        return {
            ArticlePreviewScreen(
                loadFile = { repo.byId(id)?.let(repo::fileOf) }, position = at, title = "An article", onBack = {}, textSize = textSize,
                onListen = { listening.start(id, ListenPosition(it, 0)) }, editionId = id,
                listen = listenOf(player, reading = reading, instead = instead, podcastVoice = podcastVoice, voiceInstead = onVoiceInstead),
                bannerFor = { banner },
            )
        }
    }

    /** The preview of one article, with Listen's player, as the app shows it. */
    private fun preview(id: Long, position: Int, player: ListenPlayer = this.player, onListen: (Int) -> Unit = { listening.start(id, ListenPosition(it, 0)) }) = @androidx.compose.runtime.Composable {
        ArticlePreviewScreen(
            loadFile = { repo.byId(id)?.let(repo::fileOf) }, position = position, title = "Thursday Morning Edition", onBack = {},
            onListen = onListen, listen = listenOf(player), editionId = id,
        )
    }

    /**
     * Listen paused on one article, another opened: the page is the one opened, not the voice's,
     * and stays so when the screen is recreated; playing on from there turns it with the voice.
     */
    @Test
    fun anArticleOpenedWhileListenIsPausedElsewhereStaysOnScreen() {
        val trains = EditionArticle(title = "Night Trains Return", sourceTitle = "The Example Review", url = "https://example.com/trains", bodyHtml = "<p>Sleepers are back.</p>", minutes = 2.0)
        val id = edition("Three", knots, lagos, trains)
        startAndWait(id)
        player.pause()
        val restoration = StateRestorationTester(compose)
        restoration.setContent { preview(id, position = 2)() }
        compose.idleUntil { compose.onAllNodesWithText("Sleepers are back.").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Listen from here").assertExists()
        restoration.emulateSavedInstanceStateRestore()
        compose.idleUntil { compose.onAllNodesWithText("Sleepers are back.").fetchSemanticsNodes().isNotEmpty() }
        assertTrue("still not the voice's article", compose.onAllNodesWithText("Nobody could say", substring = true).fetchSemanticsNodes().isEmpty())
        assertEquals(0, player.state.value.at.page)

        // The voice moving on now turns the page to where it went.
        compose.onNodeWithContentDescription("Play").performClick()
        compose.onNodeWithContentDescription("Next article").performClick()
        compose.idleUntil { player.state.value.at.page == 1 && compose.onAllNodesWithText("The drivers met in a car park.").fetchSemanticsNodes().isNotEmpty() }
        player.stop()
    }

    /**
     * In the one view, the voice going past the last article draws the closing page there, from
     * Listen's own script, and Listen's contents move the page and the voice together.
     */
    @Test
    fun theClosingPageAndTheContentsAreInTheArticleView() {
        val id = edition()
        compose.setContent { preview(id, position = 1)() }
        compose.idleUntil { compose.onAllNodes(hasContentDescription("Listen from here")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Listen from here").performClick()
        compose.idleUntil { player.state.value.at.page == 1 && player.state.value.script != null }

        // Not the last article's own "Next" line, which says the same: its text is gone.
        compose.onNodeWithContentDescription("Next article").performClick()
        compose.idleUntil {
            player.state.value.at.page == 2 && compose.onAllNodesWithText("The drivers met in a car park.").fetchSemanticsNodes().isEmpty() &&
                compose.onAllNodesWithText(EpubWriter.END_TITLE, substring = true).fetchSemanticsNodes().isNotEmpty()
        }

        compose.onNodeWithContentDescription("Contents").performClick()
        compose.onNode(hasText("The Mathematician Who Counted Knots") and hasAnyAncestor(isDialog())).performClick()
        compose.idleUntil { player.state.value.at.page == 0 && compose.onAllNodesWithText("Nobody could say", substring = true).fetchSemanticsNodes().isNotEmpty() }
        player.stop()
    }

    /** An edition whose notes post's episode plays after its closing page: page 2 the closing page, page 3 the episode. */
    private fun editionWithAnEpisodeAfterIt(seconds: Int? = 2_280): Long = runBlocking {
        val notes = EditionArticle(
            title = "Episode 12: The ferry planner", sourceTitle = "The Example Show", url = "https://example.com/12",
            bodyHtml = "<p>This week we talk to a ferry planner.</p>", minutes = 1.0,
        )
        FileOutputStream(File(editionsDir, "n.epub")).use {
            EpubWriter.write(EditionDoc("Saturday Morning Edition", LocalDate.of(2026, 10, 3), "urn:uuid:5b1f3c8e-0000-4000-8000-000000000030", listOf(notes, lagos)), it)
        }
        val source = db.sources().insert(SourceEntity(url = "https://example.com/feed", title = "The Example Show"))
        val article = db.articles().insertIgnoring(
            ArticleEntity(sourceId = source, guid = "12", url = notes.url, title = notes.title, episodeKind = EpisodeKind.NOTES, audioUrl = "https://cdn.example/12.mp3", audioSeconds = seconds),
        )
        db.editions().insert(EditionEntity(title = "Saturday Morning Edition", status = EditionStatus.DELIVERED, fileName = "n.epub", articleCount = 2, minutes = 3.0)).also { id ->
            db.editions().insertArticles(
                listOf(
                    EditionArticleEntity(editionId = id, articleId = article, position = 0, title = notes.title, sourceTitle = notes.sourceTitle, minutes = notes.minutes),
                    EditionArticleEntity(editionId = id, articleId = null, position = 1, title = lagos.title, sourceTitle = lagos.sourceTitle, minutes = lagos.minutes),
                ),
            )
        }
    }

    /** An episode with no known length has no times to tap, so no hint to tap one. */
    @Test
    fun anEpisodeWithoutALengthDoesntOfferItsTimes() {
        val id = editionWithAnEpisodeAfterIt(seconds = null)
        val player = ListenPlayer(speaker, progress, open = { ListenBook.open(repo, it, Readings(db, { Recordings() })) }, CoroutineScope(SupervisorJob() + Dispatchers.Main))
        player.start(id, ListenPosition(3, 0))
        compose.idleUntil { player.state.value.script != null && player.state.value.at.page == 3 && player.state.value.playing }
        compose.setContent {
            ArticlePreviewScreen(loadFile = { repo.byId(id)?.let(repo::fileOf) }, position = 3, title = "Saturday Morning Edition", onBack = {}, onListen = {}, listen = listenOf(player), editionId = id)
        }
        compose.idleUntil { compose.onAllNodesWithText("The episode.").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithText("Tap a time to play from there.").fetchSemanticsNodes().let { assertEquals(0, it.size) }
    }

    /** From the closing page to the episode after it and back, the view goes with the voice, never back to the last article. */
    @Test
    fun theClosingPageAndTheEpisodeAfterItFollowTheVoiceBetweenThem() {
        val id = editionWithAnEpisodeAfterIt()
        val player = ListenPlayer(speaker, progress, open = { ListenBook.open(repo, it, Readings(db, { Recordings() })) }, CoroutineScope(SupervisorJob() + Dispatchers.Main))
        player.start(id, ListenPosition(2, 0))
        compose.idleUntil { player.state.value.script != null && player.state.value.at.page == 2 }
        compose.setContent {
            ArticlePreviewScreen(loadFile = { repo.byId(id)?.let(repo::fileOf) }, position = 2, title = "Saturday Morning Edition", onBack = {}, onListen = {}, listen = listenOf(player), editionId = id)
        }
        compose.idleUntil { compose.onAllNodesWithText(EpubWriter.END_TITLE, substring = true).fetchSemanticsNodes().isNotEmpty() }
        val lagosShown = { compose.onAllNodesWithText("The drivers met in a car park.").fetchSemanticsNodes().isNotEmpty() }

        player.seek(ListenPosition(3, 0))
        compose.idleUntil { player.state.value.at.page == 3 && compose.onAllNodesWithText("0:30", substring = true).fetchSemanticsNodes().isNotEmpty() }
        assertFalse(lagosShown())
        player.seek(ListenPosition(2, 0))
        compose.idleUntil { player.state.value.at.page == 2 && compose.onAllNodesWithText("0:30", substring = true).fetchSemanticsNodes().isEmpty() }
        assertFalse(lagosShown())
        assertTrue(compose.onAllNodesWithText(EpubWriter.END_TITLE, substring = true).fetchSemanticsNodes().isNotEmpty())
        player.stop()
    }

    /** Picked from the contents while another article's on screen, the voice's own article comes to the page too. */
    @Test
    fun pickingTheVoicesOwnArticleFromTheContentsTurnsThePage() {
        val id = edition()
        startAndWait(id)
        player.pause()
        compose.setContent { preview(id, position = 1)() }
        compose.idleUntil { compose.onAllNodesWithText("The drivers met in a car park.").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Contents").performClick()
        compose.onNode(hasText("The Mathematician Who Counted Knots", substring = true) and hasAnyAncestor(isDialog())).performClick()
        compose.idleUntil { player.state.value.at.page == 0 && compose.onAllNodesWithText("Nobody could say", substring = true).fetchSemanticsNodes().isNotEmpty() }
        player.stop()
    }

    /** Contents left open when Listen stops don't open by themselves when Listen starts again. */
    @Test
    fun contentsLeftOpenWhenListenStopsDontComeBackByThemselves() {
        val id = edition()
        compose.setContent { preview(id, position = 0)() }
        compose.idleUntil { compose.onAllNodes(hasContentDescription("Listen from here")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Listen from here").performClick()
        compose.idleUntil { player.state.value.script != null }
        compose.onNodeWithContentDescription("Contents").performClick()
        compose.onNode(isDialog()).assertExists()
        player.stop()
        compose.idleUntil { compose.onAllNodes(hasContentDescription("Listen from here")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Listen from here").performClick()
        compose.idleUntil { player.state.value.script != null }
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodes(isDialog()).fetchSemanticsNodes().size)
        player.stop()
    }

    /** What Listen says about the page it's reading shows above the article in the preview too. */
    @Test
    fun theNoteForAMissingVoiceShowsInThePreview() {
        speaker.installed = setOf("en")
        val id = edition("Édition", knots.copy(language = "fr"))
        compose.setContent { preview(id, position = 0)() }
        compose.idleUntil { compose.onAllNodes(hasContentDescription("Listen from here")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Listen from here").performClick()
        compose.idleUntil { compose.onAllNodesWithText("Get a French voice").fetchSemanticsNodes().isNotEmpty() }
        player.stop()
    }

    /** The spans of the paragraph starting [start] drawn underlined: the sentence the voice is on. */
    private fun underlined(start: String): List<String> {
        val nodes = compose.onAllNodes(hasText(start, substring = true), useUnmergedTree = true).fetchSemanticsNodes()
        val text = nodes.firstOrNull()?.config?.getOrNull(SemanticsProperties.Text)?.firstOrNull() ?: return emptyList()
        return text.spanStyles.filter { it.item.textDecoration == androidx.compose.ui.text.style.TextDecoration.Underline }.map { text.text.substring(it.start, it.end) }
    }

    /** Taps [word] where it's drawn in the text of the node [matcher] finds. */
    private fun tapWord(matcher: SemanticsMatcher, word: String) {
        val node = compose.onNode(matcher, useUnmergedTree = true)
        val text = node.fetchSemanticsNode().config[SemanticsProperties.Text].joinToString("") { it.text }
        val layouts = mutableListOf<TextLayoutResult>()
        node.fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
        // A point the text's own layout puts inside the word, rather than its glyph box: what a tap is measured by.
        val layout = layouts.single()
        val inside = text.indexOf(word).let { it until it + word.length }
        val point = (0 until layout.lineCount).asSequence().flatMap { l ->
            val y = (layout.getLineTop(l) + layout.getLineBottom(l)) / 2
            (0..layout.size.width step 2).asSequence().map { x -> Offset(x.toFloat(), y) }
        }.firstOrNull { layout.getOffsetForPosition(it) in inside && layout.getOffsetForPosition(it) > inside.first }
            ?: error("\"$word\" isn't where a tap can reach it in \"$text\"")
        node.performTouchInput { click(point) }
    }

    // Real text layout: without it every letter is drawn at no width, and a tap can't land on a word.
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun theArticleIsDrawnWithItsFormattingAndItsLinksGoWhereTheySay() {
        val formatted = knots.copy(
            bodyHtml = "<p>Plain <b>bold</b> and <a href=\"https://example.com/paper\">the paper</a>.</p><ol start=\"3\"><li>Three</li></ol>" +
                "<table><tr><th>Crossings</th><th>Knots</th></tr><tr><td>3</td><td>1</td></tr></table><pre>x = 1\n  y = 2</pre>",
            // Long enough for the book to end it with a "Next" line.
            images = emptyList(), minutes = 9.0,
        )
        val id = edition("Formatted", formatted, lagos)
        startAndWait(id)
        player.pause()
        val opened = mutableListOf<String>()
        val uris = object : UriHandler {
            override fun openUri(uri: String) {
                opened += uri
            }
        }
        val view = playing(id)
        compose.setContent { CompositionLocalProvider(LocalUriHandler provides uris) { view() } }
        compose.idleUntil { compose.onAllNodesWithText("Plain bold and the paper.").fetchSemanticsNodes().isNotEmpty() }
        // The byline whole, not only the author the voice reads; bold where it was bold; a list's own numbers; a code block's spacing.
        compose.onNodeWithText("By Erica Klarreich · 9 min read").assertIsDisplayed()
        val plain = compose.onNodeWithText("Plain bold and the paper.", useUnmergedTree = true).fetchSemanticsNode().config[SemanticsProperties.Text].single()
        assertEquals(listOf("bold"), plain.spanStyles.filter { it.item.fontWeight == FontWeight.Bold }.map { plain.text.substring(it.start, it.end) })
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Three"))
        compose.onNodeWithContentDescription("3.", useUnmergedTree = true).assertIsDisplayed()
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("x = 1\n  y = 2"))

        // Paused, a table row is no button, for TalkBack either; playing, one tapped is read from, a row at a time.
        assertFalse(player.state.value.playing)
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Crossings"))
        compose.onAllNodes(hasText("3") and hasClickAction()).fetchSemanticsNodes().let { assertEquals(0, it.size) }
        player.play()
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Crossings"))
        compose.onNode(hasText("3") and hasClickAction()).performClick()
        compose.idleUntil { speaker.queue.firstOrNull()?.text == "3, 1" }
        player.pause()

        // A web link opens; the "Next" line moves the voice to the next article.
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Plain bold", substring = true))
        tapWord(hasText("Plain bold and the paper."), "the paper")
        assertEquals(listOf("https://example.com/paper"), opened)
        // TalkBack has each link as an action of its paragraph.
        val actions = compose.onNodeWithText("Plain bold and the paper.").fetchSemanticsNode().config[SemanticsActions.CustomActions]
        assertEquals(listOf("Open the paper"), actions.map { it.label })
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Next:", substring = true))
        val next = compose.onNodeWithText("Next:", substring = true).fetchSemanticsNode().config[SemanticsActions.CustomActions].single()
        assertTrue(next.label, next.label.startsWith("Go to Next: Lagos Drivers Built Their Own App"))
        // Paused, it turns the page and leaves the voice; playing, it moves the voice there too.
        tapWord(hasText("Next:", substring = true), "Lagos")
        compose.idleUntil { compose.onAllNodesWithText("The drivers met in a car park.").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(0, player.state.value.at.page)
        // The voice moved there and back brings the page back with it.
        player.seek(ListenPosition(1, 0))
        compose.idleUntil { player.state.value.at.page == 1 }
        compose.waitForIdle()
        player.seek(ListenPosition(0, 0))
        player.play()
        compose.idleUntil { compose.onAllNodesWithText("Plain bold and the paper.").fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Next:", substring = true))
        val playingNext = compose.onNodeWithText("Next:", substring = true).fetchSemanticsNode().config[SemanticsActions.CustomActions].single()
        compose.runOnIdle { playingNext.action() }
        compose.idleUntil { player.state.value.at.page == 1 }
    }

    /** Heard to the end, the page the voice stopped on says so: there is no "Next" left to follow. */
    @Test
    fun theEditionHeardToTheEndSaysSo() {
        val id = edition("Short", knots.copy(bodyHtml = "<p>One line.</p>", images = emptyList()))
        startAndWait(id)
        compose.setContent(playing(id))
        while (!player.state.value.finished) {
            compose.idleUntil { speaker.queue.isNotEmpty() || player.state.value.finished }
            if (speaker.queue.isNotEmpty()) speaker.sayNext()
        }
        compose.idleUntil { compose.onAllNodesWithText("You've heard the whole edition.").fetchSemanticsNodes().isNotEmpty() }
        // TalkBack says it as it appears.
        assertTrue(androidx.compose.ui.semantics.SemanticsProperties.LiveRegion in compose.onNodeWithText("You've heard the whole edition.").fetchSemanticsNode().config)
    }

    @Test
    fun aLongTableIsFollowedDownToTheRowBeingRead() {
        val rows = (1..80).joinToString("") { "<tr><td>Row $it</td><td>${it * 2}</td></tr>" }
        val id = edition("Long table", knots.copy(bodyHtml = "<p>The counts.</p><table><tr><th>Row</th><th>Twice</th></tr>$rows</table>", images = emptyList()), lagos)
        startAndWait(id)
        player.pause()
        compose.setContent(playing(id))
        compose.idleUntil { compose.onAllNodesWithText("The counts.").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Row 70").assertIsNotDisplayed()
        // Source, title, byline, the paragraph, the header row, then rows 1 to 70.
        player.seek(ListenPosition(0, 4 + 70))
        compose.idleUntil { player.state.value.at.line == 74 }
        compose.waitUntil(5_000) { runCatching { compose.onNodeWithText("Row 70").assertIsDisplayed() }.isSuccess }
    }

    /** The page moves a screen at a time: each move redraws an e-ink screen, so not at every sentence. */
    @Test
    fun aLineAlreadyOnScreenLeavesThePageWhereItIs() {
        val paras = (1..40).joinToString("") { "<p>Paragraph $it.</p>" }
        val id = edition("Many paragraphs", knots.copy(bodyHtml = paras, images = emptyList()), lagos)
        startAndWait(id)
        player.pause()
        compose.setContent(playing(id))
        compose.idleUntil { compose.onAllNodesWithText("Paragraph 1.").fetchSemanticsNodes().isNotEmpty() }
        fun displayed(text: String) = runCatching { compose.onNodeWithText(text, substring = true).assertIsDisplayed() }.isSuccess
        // Source, title and byline, then a line a paragraph.
        player.seek(ListenPosition(0, 3 + 1))
        compose.idleUntil { player.state.value.at.line == 4 }
        compose.waitForIdle()
        assertTrue("the byline stays while the voice is on the screen below it", displayed("By Erica Klarreich"))
        // Off the screen, a screen turns: the line comes into view near the top.
        player.seek(ListenPosition(0, 3 + 29))
        compose.idleUntil { player.state.value.at.line == 32 && displayed("Paragraph 30.") }
        player.seek(ListenPosition(0, 3 + 30))
        compose.idleUntil { player.state.value.at.line == 33 }
        compose.waitForIdle()
        assertTrue("the line before stays: the page didn't move for the next", displayed("Paragraph 30."))
    }

    @Test
    fun theArticleIsReadAtTheArticleTextSize() {
        val id = edition()
        startAndWait(id)
        var size by androidx.compose.runtime.mutableStateOf(com.app.newspaperss.settings.PreviewTextSize.DEFAULT)
        compose.setContent { playing(id, textSize = size)() }
        compose.idleUntil { compose.onAllNodesWithText("The count took a week.").fetchSemanticsNodes().isNotEmpty() }
        fun laidOut(): androidx.compose.ui.text.TextLayoutResult {
            val results = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            compose.onNodeWithText("The count took a week.").fetchSemanticsNode()
                .config[androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult].action!!.invoke(results)
            return results.single()
        }
        val usual = laidOut().layoutInput.style.fontSize.value
        size = com.app.newspaperss.settings.PreviewTextSize.LARGEST
        compose.waitForIdle()
        // Largest is 175%, as in the preview.
        assertEquals(usual * 1.75f, laidOut().layoutInput.style.fontSize.value, 0.01f)
    }

    @Test
    fun listeningFromAnArticleStartsAtItsBeginningEvenPartWayThroughAnother() {
        val id = edition()
        progress.set(id, ListenPosition(0, 2))
        listening.start(id, ListenPosition(1, 0))
        compose.idleUntil { player.state.value.script != null }
        assertEquals(ListenPosition(1, 0), player.state.value.at)
        assertEquals("Rest of World", speaker.queue.first().text)
        assertEquals(1, connected)
    }

    @Test
    fun scrollingAwayStopsFollowingUntilAsked() {
        val id = edition()
        startAndWait(id)
        compose.setContent(playing(id))
        compose.idleUntil { compose.onAllNodesWithText("The count took a week.").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("The count took a week.").performTouchInput { swipeDown() }
        compose.onNodeWithText("Back to where it's reading").performClick()
        assertEquals(0, compose.onAllNodesWithText("Back to where it's reading").fetchSemanticsNodes().size)
    }

    @Test
    fun anArticleWithNoVoiceForItsLanguageOffersToGetOne() {
        speaker.installed = setOf("en")
        val id = edition("Édition", knots.copy(language = "fr"))
        startAndWait(id)
        compose.setContent(playing(id))
        compose.idleUntil { compose.onAllNodesWithText("Get a French voice").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Get a French voice").performClick()
        val started = shadowOf(app).nextStartedActivity
        assertEquals(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA, started.action)
    }

    @Test
    fun theMediaNotificationsBackAndForwardMoveBySentenceAndItsSecondPairByArticle() {
        val id = edition()
        startAndWait(id)
        val session = SessionPlayer(player)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(3, session.mediaItemCount)
        assertEquals("The Mathematician Who Counted Knots", session.mediaMetadata.title)
        assertEquals("Quanta Magazine", session.mediaMetadata.artist)
        assertTrue(session.playWhenReady)
        // Its own back and forward, as the notification, headphones and a car send them: a sentence.
        session.seekToNext()
        assertEquals(1, player.state.value.at.line)
        assertEquals(0, player.state.value.at.page)
        // Just started, so back goes to the sentence before.
        speaker.startNext()
        session.seekToPrevious()
        assertEquals(0, player.state.value.at.line)
        session.seekForward()
        assertEquals(1, player.state.value.at.line)
        speaker.startNext()
        session.seekBack()
        assertEquals(0, player.state.value.at.line)
        // The second pair: an article.
        session.seekToNextMediaItem()
        compose.idleUntil { player.state.value.at.page == 1 }
        session.seekToPreviousMediaItem()
        compose.idleUntil { player.state.value.at.page == 0 }
        session.seekToDefaultPosition(1)
        compose.idleUntil { player.state.value.at.page == 1 }
        session.setPlaybackSpeed(1.5f)
        assertEquals(1.5f, player.state.value.speed)
        session.pause()
        assertFalse(player.state.value.playing)
        session.play()
        assertTrue(player.state.value.playing)
        session.stop()
        assertFalse(player.state.value.playing)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(Player.STATE_READY, session.playbackState)
        session.release()
    }

    private fun shown(text: String, substring: Boolean = false) = compose.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().size

    /** An edition whose book is gone says so once, above the page, and offers Listen again. */
    @Test
    fun anEditionWhoseBookIsGoneSaysSoAboveThePageOnce() {
        val id = edition()
        val gone = ListenPlayer(FakeSpeaker(), progress, open = { null }, CoroutineScope(SupervisorJob() + Dispatchers.Main))
        gone.start(id)
        compose.idleUntil { gone.state.value.error != null }
        compose.setContent(preview(id, 0, gone))
        compose.idleUntil { shown("This edition's file is gone, so it can't be read aloud.") > 0 }
        compose.waitForIdle()
        assertEquals(1, shown("This edition's file is gone, so it can't be read aloud."))
        compose.onNodeWithContentDescription("Listen from here").assertExists()
        compose.onAllNodesWithContentDescription("Pause").fetchSemanticsNodes().let { assertEquals("no player for a book that isn't there", 0, it.size) }
    }

    /** A voice that stops working says so once, in the article view, with the player still under the page. */
    @Test
    fun aVoiceThatStopsWorkingSaysSoOnceWithThePlayerStillThere() {
        val id = edition()
        startAndWait(id)
        compose.setContent(playing(id))
        compose.idleUntil { shown("Nobody could say", substring = true) > 0 }
        while (player.state.value.error == null) {
            compose.idleUntil { speaker.queue.isNotEmpty() || player.state.value.error != null }
            if (speaker.queue.isNotEmpty()) speaker.fail()
        }
        val error = "The phone's voice isn't working. Check it in Settings › Listening, then try again."
        compose.idleUntil { shown(error) > 0 }
        compose.waitForIdle()
        assertEquals(1, shown(error))
        compose.onNodeWithContentDescription("Play").assertExists()
        compose.onNodeWithContentDescription("Contents").assertExists()
    }

    /** Listen on another edition leaves this one's article alone: no player, no Contents, and not its error. */
    @Test
    fun listenOnAnotherEditionLeavesThisArticleAlone() {
        val other = edition("Other")
        val id = edition()
        startAndWait(other)
        compose.setContent(preview(id, 0))
        compose.idleUntil { shown("Nobody could say", substring = true) > 0 }
        compose.onNodeWithContentDescription("Listen from here").assertExists()
        assertEquals(0, compose.onAllNodesWithContentDescription("Pause").fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodesWithContentDescription("Contents").fetchSemanticsNodes().size)
    }

    /** Another edition's Listen error isn't shown over this one's article. */
    @Test
    fun anotherEditionsListenErrorIsntShownHere() {
        val other = edition("Other")
        val id = edition()
        val gone = ListenPlayer(FakeSpeaker(), progress, open = { null }, CoroutineScope(SupervisorJob() + Dispatchers.Main))
        gone.start(other)
        compose.idleUntil { gone.state.value.error != null }
        compose.setContent(preview(id, 0, gone))
        compose.idleUntil { shown("Nobody could say", substring = true) > 0 }
        compose.waitForIdle()
        assertEquals("another edition's error isn't this one's", 0, shown("This edition's file is gone", substring = true))
    }

    /** While this edition opens in Listen, Listen from here goes and nothing else shows; once open, the player does. */
    @Test
    fun whileTheEditionOpensThereIsNoListenButtonAndNoPlayerYet() {
        val id = edition()
        val opened = kotlinx.coroutines.CompletableDeferred<Unit>()
        val slow = ListenPlayer(speaker, progress, open = { opened.await(); ListenBook.open(repo, it) }, CoroutineScope(SupervisorJob() + Dispatchers.Main))
        compose.setContent(preview(id, 0, slow) { slow.start(id, ListenPosition(it, 0)) })
        compose.idleUntil { shown("Nobody could say", substring = true) > 0 }
        compose.onNodeWithContentDescription("Listen from here").performClick()
        compose.idleUntil { slow.state.value.loading }
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodesWithContentDescription("Listen from here").fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodesWithContentDescription("Pause").fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodesWithContentDescription("Contents").fetchSemanticsNodes().size)
        opened.complete(Unit)
        compose.idleUntil { compose.onAllNodesWithContentDescription("Pause").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Contents").assertExists()
    }

    /** The phone's-voice note shows on the voice's article while it plays, in its own words for each reason. */
    @Test
    fun thePhonesVoiceNoteShowsWhilePlayingOnTheVoicesArticle() {
        val id = edition()
        startAndWait(id)
        val why = kotlinx.coroutines.flow.MutableStateFlow<PodcastSpeaker.Instead?>(PodcastSpeaker.Instead.NOT_MADE_YET)
        compose.setContent(playing(id, instead = why))
        val notYet = "From here, your phone's voice: the audio hasn't reached this article yet."
        compose.idleUntil { shown(notYet) > 0 }
        why.value = PodcastSpeaker.Instead.LEFT_OUT
        compose.idleUntil { shown("This article plays in your phone's voice", substring = true) > 0 }
        player.pause()
        compose.idleUntil { !player.state.value.playing }
        compose.waitForIdle()
        assertEquals("paused, nothing is playing in any voice", 0, shown("phone's voice", substring = true))
    }

    /** The natural voice's name shows while it plays, and not paused. */
    @Test
    fun theNaturalVoicesNameShowsOnlyWhilePlaying() {
        val id = edition()
        startAndWait(id)
        compose.setContent(playing(id, podcastVoice = kotlinx.coroutines.flow.MutableStateFlow(com.app.newspaperss.settings.PodcastVoice.HEART)))
        val name = "Audio, in ${com.app.newspaperss.settings.PodcastVoice.HEART.label}'s voice"
        compose.idleUntil { compose.onAllNodesWithContentDescription(name).fetchSemanticsNodes().isNotEmpty() }
        player.pause()
        compose.idleUntil { !player.state.value.playing }
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodesWithContentDescription(name).fetchSemanticsNodes().size)
    }

    /**
     * Each episode after the edition keeps its own place, apart from the edition's: run on into
     * from the one before, it carries on from there; heard to its end it's marked so, but not
     * skipped past; and the edition's page lists them with how far each got.
     */
    @Test
    fun eachEpisodeAfterTheEditionKeepsItsOwnPlace() {
        val show = EditionArticle(title = "Episode 12: The ferry planner", sourceTitle = "The Example Show", url = "https://example.com/12", bodyHtml = "<p>A ferry planner.</p>", minutes = 1.0)
        val rail = EditionArticle(title = "Episode 48: Night trains", sourceTitle = "Rail Talk", url = "https://example.com/48", bodyHtml = "<p>Night trains.</p>", minutes = 1.0)
        FileOutputStream(File(editionsDir, "two.epub")).use {
            EpubWriter.write(EditionDoc("Sunday Morning Edition", LocalDate.of(2026, 10, 4), "urn:uuid:5b1f3c8e-0000-4000-8000-000000000040", listOf(show, rail, lagos)), it)
        }
        val id = runBlocking {
            val source = db.sources().insert(SourceEntity(url = "https://example.com/feed", title = "Shows"))
            fun notes(a: EditionArticle, guid: String, seconds: Int) = ArticleEntity(sourceId = source, guid = guid, url = a.url, title = a.title, episodeKind = EpisodeKind.NOTES, audioUrl = "https://cdn.example/$guid.mp3", audioSeconds = seconds)
            val ids = listOf(db.articles().insertIgnoring(notes(show, "12", 120)), db.articles().insertIgnoring(notes(rail, "48", 1_800)), null)
            db.editions().insert(EditionEntity(title = "Sunday Morning Edition", status = EditionStatus.DELIVERED, fileName = "two.epub", articleCount = 3, minutes = 4.0)).also { id ->
                db.editions().insertArticles(listOf(show, rail, lagos).mapIndexed { i, a -> EditionArticleEntity(editionId = id, articleId = ids[i], position = i, title = a.title, sourceTitle = a.sourceTitle, minutes = a.minutes) })
            }
        }
        val readings = Readings(db, { Recordings() })
        val player = ListenPlayer(speaker, progress, open = { ListenBook.open(repo, it, readings) }, CoroutineScope(SupervisorJob() + Dispatchers.Main))
        val listed = EpisodesAfter(repo, db, progress, { Recordings() }, player.state.map { it.at })
        // Pages: the three articles, the closing page (3), then the two episodes (4 and 5).
        player.start(id, ListenPosition(1, 0))
        compose.idleUntil { player.state.value.script != null && player.state.value.pages.size == 6 }
        progress.setEpisode(id, "https://cdn.example/48.mp3", EpisodePlace(12))

        // Into the first episode at its last mark (2:00 in a two-minute episode has marks to 1:30), and heard to its end.
        val lastMark = 2 + 3
        player.seek(ListenPosition(4, lastMark))
        compose.idleUntil { player.state.value.at == ListenPosition(4, lastMark) && speaker.queue.isNotEmpty() }
        assertEquals("where it is in it is its own", EpisodePlace(lastMark), progress.episode(id, "https://cdn.example/12.mp3"))
        while (player.state.value.at.page == 4) {
            speaker.sayNext()
            compose.idleUntil { speaker.queue.isNotEmpty() || player.state.value.at.page != 4 }
        }
        compose.idleUntil { player.state.value.at.page == 5 }
        assertEquals("carries on from its own place", ListenPosition(5, 12), player.state.value.at)
        assertEquals(EpisodePlace(0, finished = true), progress.episode(id, "https://cdn.example/12.mp3"))
        assertEquals("the edition's place stays where it was", ListenPosition(1, 0), listening.saved(id))

        // ⏭ past the second isn't hearing it, and the end of the last episode isn't the edition's.
        player.next()
        compose.idleUntil { player.state.value.finished }
        assertEquals(EpisodePlace(12), progress.episode(id, "https://cdn.example/48.mp3"))
        assertFalse(progress.finished(id))
        assertEquals(ListenPosition(1, 0), listening.saved(id))
        // So Resume, its button says, is the edition's place, not the start.
        player.start(id)
        compose.idleUntil { player.state.value.at == ListenPosition(1, 0) && player.state.value.script != null }

        val episodes = runBlocking { listed.of(id).first() }
        assertEquals(listOf(4, 5), episodes.map { it.page })
        assertEquals(listOf("https://cdn.example/12.mp3", "https://cdn.example/48.mp3"), episodes.map { it.audio })
        assertEquals(listOf(true, false), episodes.map { it.finished })
        assertEquals("ten marks in, five minutes", listOf(null, 300), episodes.map { it.heardSeconds })

        // Picked from the list, an episode is found by its audio and plays from its own place.
        player.start(id, episode = "https://cdn.example/48.mp3")
        compose.idleUntil { player.state.value.at == ListenPosition(5, 12) && player.state.value.script != null }

        // ⏮ from an episode back to the closing page, and on: the edition still wasn't heard.
        player.seek(ListenPosition(4, 0))
        compose.idleUntil { player.state.value.at == ListenPosition(4, 0) && player.state.value.script != null }
        player.previous()
        compose.idleUntil { player.state.value.at.page == 3 && player.state.value.script != null }
        player.next()
        compose.idleUntil { player.state.value.at.page == 4 && player.state.value.script != null }
        assertFalse(progress.finished(id))
        assertEquals(ListenPosition(1, 0), listening.saved(id))
        assertEquals("a visit to its heading isn't a start", null, runBlocking { listed.of(id).first() }[0].heardSeconds)
        player.stop()
    }

    /** A ready edition of [knots] and [lagos] with articles of its own, and a player that marks what it hears as the app's does. */
    private fun readyEditionAndItsPlayer(): Triple<Long, List<Long>, ListenPlayer> {
        val id = edition()
        val articles = runBlocking {
            val source = db.sources().insert(SourceEntity(url = "https://example.com/feed", title = "Example News"))
            val ids = listOf(knots, lagos).map {
                db.articles().insertIgnoring(ArticleEntity(sourceId = source, guid = it.url, url = it.url, title = it.title, state = com.app.newspaperss.data.ArticleState.IN_EDITION))
            }
            db.editions().deleteArticles(id)
            db.editions().insertArticles(listOf(knots, lagos).mapIndexed { i, a -> EditionArticleEntity(editionId = id, articleId = ids[i], position = i, title = a.title, sourceTitle = a.sourceTitle, minutes = a.minutes) })
            db.editions().update(db.editions().byId(id)!!.copy(status = EditionStatus.READY))
            ids
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val player = ListenPlayer(speaker, progress, open = { ListenBook.open(repo, it) }, scope, onHeard = { e, page -> scope.launch { repo.markFinished(e, page, heard = true) } })
        return Triple(id, articles, player)
    }

    /** Says the page the voice is on to its end. */
    private fun hear(player: ListenPlayer, page: Int) {
        compose.idleUntil { player.state.value.at.page == page && player.state.value.script != null && speaker.queue.isNotEmpty() }
        while (player.state.value.at.page == page) {
            speaker.sayNext()
            compose.idleUntil { speaker.queue.isNotEmpty() || player.state.value.at.page != page }
        }
    }

    private fun editionPageSays(id: Long, status: String) {
        val vm = viewModels.add(EditionDetailViewModel(repo, id) {})
        compose.setContent { EditionDetailScreen(vm, onBack = {}) }
        compose.idleUntil {
            compose.onAllNodes(androidx.compose.ui.test.hasTestTag(com.app.newspaperss.ui.edition.EDITION_STATUS) and androidx.compose.ui.test.hasText(status)).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun endingOf(articleId: Long) = runBlocking { db.articles().byId(articleId)!!.let { it.state to it.ending } }

    /** Every article heard to its end, the edition has finished by itself: "Read", still unsent, and nothing in it marked sent. */
    @Test
    fun anEditionHeardToItsEndFinishesWithoutBeingSent() {
        val (id, articles, player) = readyEditionAndItsPlayer()
        player.start(id)
        hear(player, 0)
        hear(player, 1)
        val heard = com.app.newspaperss.data.ArticleState.DELIVERED to com.app.newspaperss.data.ArticleEnd.HEARD_HERE
        compose.idleUntil { articles.all { endingOf(it) == heard } }
        player.stop()

        editionPageSays(id, "Read")
        assertEquals(EditionStatus.READY, runBlocking { db.editions().byId(id)!!.status })
        assertEquals(0, compose.onAllNodes(androidx.compose.ui.test.hasText("Send") and androidx.compose.ui.test.hasClickAction()).fetchSemanticsNodes().size)
    }

    /** One article passed with ⏭ wasn't heard: it's still waiting, so the edition is still ready to send. */
    @Test
    fun anEditionWithAnArticleSkippedPastInListenStaysReadyToSend() {
        val (id, articles, player) = readyEditionAndItsPlayer()
        player.start(id)
        hear(player, 0)
        compose.idleUntil { player.state.value.at.page == 1 && player.state.value.script != null }
        player.next()
        compose.idleUntil { player.state.value.at.page == 2 }
        compose.idleUntil { endingOf(articles[0]).second == com.app.newspaperss.data.ArticleEnd.HEARD_HERE }
        player.stop()

        editionPageSays(id, "Ready to send")
        assertEquals(com.app.newspaperss.data.ArticleState.IN_EDITION to null, endingOf(articles[1]))
        compose.onNode(androidx.compose.ui.test.hasText("Send") and androidx.compose.ui.test.hasClickAction()).assertExists()
    }

    /** Listen stopped on the closing page, the view goes back to the last article. */
    @Test
    fun listenStoppedOnTheClosingPageGoesBackToTheLastArticle() {
        val id = edition()
        startAndWait(id)
        player.seek(ListenPosition(2, 0))
        compose.idleUntil { player.state.value.at.page == 2 && player.state.value.script != null }
        compose.setContent(playing(id))
        compose.idleUntil { shown(EpubWriter.END_TITLE, substring = true) > 0 }
        player.stop()
        compose.idleUntil { shown("The drivers met in a car park.") > 0 }
    }

    /**
     * The article view has the player in the listening bar's place, so its ✕ with it: stopped, the
     * page stays to be read, Listen is offered again, and where it was left is kept.
     */
    @Test
    fun listenStopsFromTheArticleViewAndThePageStays() {
        val id = edition()
        startAndWait(id)
        player.seek(ListenPosition(1, 0))
        compose.idleUntil { player.state.value.at.page == 1 && player.state.value.script != null }
        compose.setContent(playing(id))
        compose.idleUntil { shown("The drivers met in a car park.") > 0 }

        compose.onNodeWithContentDescription("Stop listening").performClick()

        compose.idleUntil { player.state.value.editionId == null && compose.onAllNodesWithContentDescription("Listen from here").fetchSemanticsNodes().isNotEmpty() }
        assertEquals("the player goes with it", 0, compose.onAllNodesWithContentDescription("Next article").fetchSemanticsNodes().size)
        assertTrue(shown("The drivers met in a car park.") > 0)
        assertEquals(1, listening.saved(id)?.page)
    }

    /** Heard to the end, Play starts it again from the start, and says so. */
    @Test
    fun heardToTheEndPlaySaysItStartsFromTheStart() {
        val id = edition("Short", knots.copy(bodyHtml = "<p>One line.</p>", images = emptyList()))
        startAndWait(id)
        compose.setContent(playing(id))
        while (!player.state.value.finished) {
            compose.idleUntil { speaker.queue.isNotEmpty() || player.state.value.finished }
            if (speaker.queue.isNotEmpty()) speaker.sayNext()
        }
        compose.idleUntil { compose.onAllNodesWithContentDescription("Play from the start").fetchSemanticsNodes().isNotEmpty() }
    }

    /** The missing-voice note stays over the edition's other articles while the voice is on that one. */
    @Test
    fun theMissingVoiceNoteStaysWhileTheReaderTurnsToAnotherArticle() {
        speaker.installed = setOf("en")
        val id = edition("Édition", knots.copy(language = "fr"), lagos)
        startAndWait(id)
        player.pause()
        compose.setContent(playing(id))
        compose.idleUntil { shown("Get a French voice") > 0 }
        // Paused, the Next line turns only the page.
        compose.onNode(androidx.compose.ui.test.hasScrollToIndexAction()).performScrollToNode(androidx.compose.ui.test.hasText("Next:", substring = true))
        compose.onNodeWithText("Next:", substring = true).fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsActions.CustomActions]
            .single { it.label.startsWith("Go to Next") }.let { next -> compose.runOnIdle { next.action() } }
        compose.idleUntil { shown("The drivers met in a car park.") > 0 }
        assertEquals(0, player.state.value.at.page)
        assertEquals(1, shown("Get a French voice"))
    }
}

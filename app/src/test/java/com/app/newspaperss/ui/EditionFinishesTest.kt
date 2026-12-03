package com.app.newspaperss.ui

import android.app.Application
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.app.newspaperss.data.AppDatabase
import com.app.newspaperss.data.ArticleEnd
import com.app.newspaperss.data.ArticleEntity
import com.app.newspaperss.data.ArticleState
import com.app.newspaperss.data.EditionArticleEntity
import com.app.newspaperss.data.EditionEntity
import com.app.newspaperss.data.EditionRepository
import com.app.newspaperss.data.EditionStatus
import com.app.newspaperss.data.SourceEntity
import com.app.newspaperss.edition.EditionBuilder
import com.app.newspaperss.settings.Device
import com.app.newspaperss.settings.Settings
import com.app.newspaperss.testutil.TestApp
import com.app.newspaperss.testutil.ViewModels
import com.app.newspaperss.testutil.clearFileProviderCache
import com.app.newspaperss.testutil.closeAfter
import com.app.newspaperss.testutil.idleUntil
import com.app.newspaperss.ui.edition.EDITION_STATUS
import com.app.newspaperss.ui.edition.EditionDetailScreen
import com.app.newspaperss.ui.edition.EditionDetailViewModel
import com.app.newspaperss.ui.today.TodayScreen
import com.app.newspaperss.ui.today.TodayViewModel
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/**
 * An unsent edition finishes by itself once none of its articles is still waiting: it says "Read"
 * or "Skipped" where it said "Ready to send", Today stops leading with Send, and nothing is
 * marked sent. On its own page and on Today's card.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = TestApp::class, qualifiers = "w411dp-h891dp")
class EditionFinishesTest {
    @get:Rule(order = 0) val closeDb = closeAfter { db.close() }
    @get:Rule(order = 1) val compose = createComposeRule()
    @get:Rule(order = 2) val viewModels = ViewModels()

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
    private val editionsDir by lazy { File(app.filesDir, "editions").apply { mkdirs() } }
    private val repo by lazy { EditionRepository(db, editionsDir) }

    @Before @After fun freshFileProvider() = clearFileProviderCache()

    /** A ready edition of [titles], each article in the state and ending given; returns its id and the articles'. */
    private fun edition(
        vararg titles: String,
        status: EditionStatus = EditionStatus.READY,
        error: String? = null,
        ended: (Int) -> Pair<ArticleState, ArticleEnd?> = { ArticleState.IN_EDITION to null },
    ): Pair<Long, List<Long>> = runBlocking {
        val source = db.sources().insert(SourceEntity(url = "https://example.com/feed", title = "Example News"))
        val ids = titles.mapIndexed { i, title ->
            val (state, ending) = ended(i)
            db.articles().insertIgnoring(ArticleEntity(sourceId = source, guid = title, url = "https://example.com/$i", title = title, state = state, ending = ending))
        }
        editionsDir.resolve("e.epub").writeText("epub")
        val id = db.editions().insert(EditionEntity(title = "Tuesday Morning Edition", status = status, fileName = "e.epub", articleCount = titles.size, minutes = 8.0, error = error))
        db.editions().insertArticles(titles.mapIndexed { i, title -> EditionArticleEntity(editionId = id, articleId = ids[i], position = i, title = title, sourceTitle = "Example News", minutes = 4.0) })
        id to ids
    }

    private fun page(id: Long) {
        val vm = viewModels.add(EditionDetailViewModel(repo, id) {})
        compose.setContent { EditionDetailScreen(vm, onBack = {}) }
        compose.idleUntil { vm.detail.value?.contents?.isNotEmpty() == true }
    }

    private fun today(device: Device = Device.KINDLE) {
        val vm = viewModels.add(TodayViewModel(repo, flowOf(null), settings = flowOf(Settings(device = device))) {})
        compose.setContent { TodayScreen(vm) }
        compose.idleUntil { shown("Tuesday Morning Edition") }
    }

    /** Some text on screen is exactly [text]: "read" must not be found in "ready to send". */
    private fun says(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    private fun shown(text: String) = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()

    private fun hasButton(text: String) = compose.onAllNodes(hasText(text) and hasClickAction()).fetchSemanticsNodes().isNotEmpty()

    private fun pageSays(status: String) = compose.idleUntil {
        compose.onAllNodes(androidx.compose.ui.test.hasTestTag(EDITION_STATUS) and hasText(status)).fetchSemanticsNodes().isNotEmpty()
    }

    private fun tap(mark: String) = compose.onNodeWithContentDescription(mark).performClick()

    private fun article(id: Long) = runBlocking { db.articles().byId(id)!! }

    private fun statusOf(id: Long) = runBlocking { db.editions().byId(id)!!.status }

    /**
     * The tap that leaves nothing waiting finishes the edition: "Read", its button gone, and a
     * line saying so. Nothing is marked sent. Skipping what was read makes it "Skipped", and a
     * tap back to waiting makes it ready to send again, button and all.
     */
    @Test
    fun theLastMarkTappedInTheContentsFinishesTheEditionAndATapBackUndoesIt() {
        val (id, articles) = edition("First", "Second")
        page(id)
        pageSays("Ready to send")

        tap("Mark First read")
        compose.idleUntil { article(articles[0]).ending == ArticleEnd.READ_HERE }
        pageSays("Ready to send")
        assertEquals(true, hasButton("Send"))

        tap("Mark Second read")
        pageSays("Read")
        compose.idleUntil { shown("Edition read: nothing left to send") && !hasButton("Send") }
        compose.onNodeWithText("Sent it another way?").assertDoesNotExist()
        assertEquals("finished, not sent", EditionStatus.READY, statusOf(id))
        assertEquals(listOf(ArticleEnd.READ_HERE, ArticleEnd.READ_HERE), articles.map { article(it).ending })

        // One skipped, one still read: it's still "Read", and that tap says nothing new.
        tap("Skip First")
        compose.idleUntil { article(articles[0]).ending == ArticleEnd.SKIPPED }
        pageSays("Read")
        tap("Skip Second")
        pageSays("Skipped")
        compose.idleUntil { shown("Edition skipped: nothing left to send") }
        assertEquals(EditionStatus.READY, statusOf(id))

        tap("Put Second back to waiting")
        pageSays("Ready to send")
        compose.idleUntil { hasButton("Send") && shown("Sent it another way?") }
        assertEquals(ArticleState.IN_EDITION, article(articles[1]).state)
    }

    /** Undo on the line takes back the tap that finished it, whichever tap that was. */
    @Test
    fun undoTakesBackTheTapThatFinishedIt() {
        val (id, articles) = edition("First", "Second", ended = { if (it == 0) ArticleState.DELIVERED to ArticleEnd.HEARD_HERE else ArticleState.IN_EDITION to null })
        page(id)

        tap("Mark Second read")
        compose.idleUntil { shown("Edition read: nothing left to send") }
        compose.onNodeWithText("Undo").performClick()
        compose.idleUntil { article(articles[1]).state == ArticleState.IN_EDITION }
        pageSays("Ready to send")
        assertEquals("the other is as it was", ArticleEnd.HEARD_HERE, article(articles[0]).ending)

        // The tap that turns a read edition into a skipped one: undone, the article is as it had ended.
        tap("Mark Second read")
        pageSays("Read")
        tap("Skip Second")
        compose.idleUntil { article(articles[1]).ending == ArticleEnd.SKIPPED }
        tap("Skip First")
        compose.idleUntil { shown("Edition skipped: nothing left to send") }
        compose.onNodeWithText("Undo").performClick()
        compose.idleUntil { article(articles[0]).let { it.state == ArticleState.DELIVERED && it.ending == ArticleEnd.HEARD_HERE } }
        pageSays("Read")
        assertEquals(ArticleEnd.SKIPPED, article(articles[1]).ending)
    }

    /** The status is one node whose words change, a polite live region: TalkBack says an edition finishing under the reader's finger. */
    @Test
    fun theStatusIsAnnouncedWhenItChanges() {
        val (id, _) = edition("Only")
        page(id)
        val before = compose.onNodeWithTag(EDITION_STATUS).fetchSemanticsNode()
        assertEquals(androidx.compose.ui.semantics.LiveRegionMode.Polite, before.config[androidx.compose.ui.semantics.SemanticsProperties.LiveRegion])

        tap("Mark Only read")
        pageSays("Read")
        assertEquals("the same node", before.id, compose.onNodeWithTag(EDITION_STATUS).fetchSemanticsNode().id)
    }

    /**
     * Finished from somewhere else (the article view's last line, Listen), Today has moved on:
     * the card says "read" and has no button, and making another edition is what's offered.
     * Send is still there, in its menu; marked sent, it is sent like any other.
     */
    @Test
    fun todaysCardStopsLeadingWithSendAndStillSendsFromItsMenu() {
        val (id, articles) = edition("First", "Second")
        today()
        compose.idleUntil { hasButton("Send") && says("2 articles · about 8 min · ready to send") }

        runBlocking {
            repo.markFinished(id, 0)
            repo.markFinished(id, 1, heard = true)
        }
        compose.idleUntil { says("2 articles · about 8 min · read") && !hasButton("Send") }
        compose.onNodeWithText("Sent it another way?").assertDoesNotExist()
        compose.onNodeWithText("Make another edition").assertExists()
        assertEquals(EditionStatus.READY, statusOf(id))

        compose.onNodeWithContentDescription("More options for Tuesday Morning Edition").performClick()
        compose.onNodeWithText("Send").performClick()
        assertNotNull("the share sheet opens", shadowOf(app).nextStartedActivity)

        compose.onNodeWithContentDescription("More options for Tuesday Morning Edition").performClick()
        compose.onNodeWithText("Mark as sent").performClick()
        compose.idleUntil { statusOf(id) == EditionStatus.DELIVERED && says("2 articles · about 8 min · sent") }
        assertEquals(listOf(ArticleEnd.SENT, ArticleEnd.SENT), articles.map { article(it).ending })
    }

    /** One of its articles put back to waiting, on its source's page or anywhere, and Today leads with Send again. */
    @Test
    fun anArticlePutBackToWaitingBringsSendBackToToday() {
        val (id, articles) = edition("First", "Second", ended = { ArticleState.SKIPPED to ArticleEnd.SKIPPED })
        today()
        compose.idleUntil { says("2 articles · about 8 min · skipped") }
        assertEquals(false, hasButton("Send"))

        runBlocking { repo.toggleDone(id, articles[0]) }
        compose.idleUntil { hasButton("Send") && shown("ready to send") && shown("Sent it another way?") }
    }

    /** On a Boox, where reading the book is its delivery, a finished edition keeps Read and Send in its menu. */
    @Test
    fun aBooxReadersFinishedCardKeepsReadInItsMenu() {
        val (id, _) = edition("Only", ended = { ArticleState.DELIVERED to ArticleEnd.READ_HERE })
        today(Device.BOOX)
        compose.idleUntil { says("1 article · about 8 min · read") }
        assertEquals(false, hasButton("Read"))

        compose.onNodeWithContentDescription("More options for Tuesday Morning Edition").performClick()
        compose.onNodeWithText("Send").assertExists()
        compose.onNodeWithText("Read").performClick()
        compose.idleUntil { statusOf(id) == EditionStatus.DELIVERED }
    }

    /**
     * A row whose article is gone (its source was removed) has no mark and was never known to be
     * read: the edition stays ready to send, on its page and on Today, though every other article
     * is done.
     */
    @Test
    fun anEditionWithAnArticleThatIsGoneStaysReadyToSend() {
        val (id, articles) = edition("Kept", "Gone", ended = { ArticleState.DELIVERED to ArticleEnd.READ_HERE })
        runBlocking { db.articles().delete(articles[1]) }
        assertEquals(null, runBlocking { repo.finished(id) })
        page(id)
        pageSays("Ready to send")
        assertEquals(true, hasButton("Send"))
    }

    @Test
    fun todayLeadsWithSendForAnEditionWithAnArticleThatIsGone() {
        val (_, articles) = edition("Kept", "Gone", ended = { ArticleState.DELIVERED to ArticleEnd.READ_HERE })
        runBlocking { db.articles().delete(articles[1]) }
        today()
        compose.idleUntil { hasButton("Send") && shown("ready to send") }
    }

    /** Let go when a newer edition was made, a finished one still says how it finished, not "Not sent". */
    @Test
    fun aFinishedEditionLetGoForANewerOneStillSaysHowItFinished() {
        val (id, _) = edition("Only", status = EditionStatus.FAILED, error = EditionBuilder.READ_NOTE, ended = { ArticleState.DELIVERED to ArticleEnd.READ_HERE })
        page(id)
        pageSays("Read")
        compose.onNodeWithText(EditionBuilder.READ_NOTE).assertExists()
        compose.onNodeWithText("Not sent").assertDoesNotExist()
        // Its book is still here, so it can still have gone out another way.
        compose.onNodeWithText("Mark as sent").assertExists()
    }
}

package com.app.newspaperss.ui

import com.app.newspaperss.ui.today.SAVE_TO_FOLDER_AGAIN
import com.app.newspaperss.settings.DeliveryMethod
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
import androidx.lifecycle.viewModelScope
import com.app.newspaperss.ui.today.TodayScreen
import com.app.newspaperss.ui.today.TodayState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import com.app.newspaperss.ui.today.TodayViewModel
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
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
        paidSkipped: Boolean = false,
        ended: (Int) -> Pair<ArticleState, ArticleEnd?> = { ArticleState.IN_EDITION to null },
    ): Pair<Long, List<Long>> = runBlocking {
        val source = db.sources().insert(SourceEntity(url = "https://example.com/feed", title = "Example News"))
        val ids = titles.mapIndexed { i, title ->
            val (state, ending) = ended(i)
            db.articles().insertIgnoring(ArticleEntity(sourceId = source, guid = title, url = "https://example.com/$i", title = title, state = state, ending = ending, paidOnly = paidSkipped, paidSkipped = paidSkipped))
        }
        editionsDir.resolve("e.epub").writeText("epub")
        val id = db.editions().insert(EditionEntity(title = "Tuesday Morning Edition", status = status, fileName = "e.epub", articleCount = titles.size, minutes = 8.0, error = error, released = com.app.newspaperss.data.releasedBy(error)))
        db.editions().insertArticles(titles.mapIndexed { i, title -> EditionArticleEntity(editionId = id, articleId = ids[i], position = i, title = title, sourceTitle = "Example News", minutes = 4.0) })
        id to ids
    }

    private fun page(id: Long): EditionDetailViewModel {
        val vm = viewModels.add(EditionDetailViewModel(repo, id) {})
        compose.setContent { EditionDetailScreen(vm, onBack = {}) }
        compose.idleUntil { vm.detail.value?.contents?.isNotEmpty() == true }
        return vm
    }

    private val folder = Settings(delivery = DeliveryMethod.FOLDER, folderUri = "content://tree", folderName = "Books")
    private val noAccess = "NewspapeRSS no longer has access to that folder. Pick it again in Settings."

    /** What [com.app.newspaperss.edition.EditionRun.saveToFolder] does when the copy works. */
    private val saves: suspend (Long) -> String? = { repo.markDelivered(it); null }

    /**
     * The copy to the folder failed and its notification is gone: the card still says why, in
     * place of nothing, and saving again from it sends the edition.
     */
    @Test
    fun todaysCardSaysWhyTheFolderSaveFailedAndSavesAgain() {
        val (id, _) = edition("Only")
        runBlocking { repo.folderSaveFailed(id, noAccess) }
        val vm = viewModels.add(TodayViewModel(repo, flowOf(null), settings = flowOf(folder), saveToFolder = saves) {})
        compose.setContent { TodayScreen(vm) }
        compose.idleUntil { shown(noAccess) }
        assertEquals("sending it by hand is still offered", true, hasButton("Send"))

        compose.onNodeWithText(SAVE_TO_FOLDER_AGAIN).performClick()

        compose.idleUntil { statusOf(id) == EditionStatus.DELIVERED && !shown(noAccess) }
        assertEquals(false, hasButton(SAVE_TO_FOLDER_AGAIN))
    }

    @Test
    fun theEditionsPageSaysWhyTheFolderSaveFailedAndSavesAgain() {
        val (id, _) = edition("Only")
        runBlocking { repo.folderSaveFailed(id, noAccess) }
        val vm = viewModels.add(EditionDetailViewModel(repo, id, savesToFolder = flowOf(true), saveToFolder = saves) {})
        compose.setContent { EditionDetailScreen(vm, onBack = {}) }
        compose.idleUntil { shown(noAccess) }

        compose.onNodeWithText(SAVE_TO_FOLDER_AGAIN).performClick()

        compose.idleUntil { statusOf(id) == EditionStatus.DELIVERED && !shown(noAccess) }
    }

    /** Sending by hand now: an old failure to save to a folder is no longer what stands between the edition and the e-reader. */
    @Test
    fun aFolderFailureIsntShownOnceEditionsAreSentByHand() {
        val (id, _) = edition("Only")
        runBlocking { repo.folderSaveFailed(id, noAccess) }
        today()
        compose.idleUntil { hasButton("Send") }
        assertEquals(false, shown(noAccess))
        assertEquals(false, hasButton(SAVE_TO_FOLDER_AGAIN))
    }

    private fun statusIsLive() =
        compose.onNodeWithTag(EDITION_STATUS).fetchSemanticsNode().config.getOrNull(SemanticsProperties.LiveRegion) == LiveRegionMode.Polite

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

    /**
     * The status is one node whose words change, a polite live region, so TalkBack says a change
     * made from anywhere while the page is up. The tap here that finishes the edition is said by
     * its snackbar, with the Undo: the status leaves those words to it, or they'd be heard twice.
     */
    @Test
    fun aFinishIsSpokenOnceByTheSnackbarForATapHereAndByTheStatusOtherwise() {
        val (id, articles) = edition("Only")
        page(id)
        val before = compose.onNodeWithTag(EDITION_STATUS).fetchSemanticsNode()
        assertEquals(true, statusIsLive())

        tap("Mark Only read")
        pageSays("Read")
        compose.idleUntil { shown("Edition read: nothing left to send") }
        assertEquals("the same node", before.id, compose.onNodeWithTag(EDITION_STATUS).fetchSemanticsNode().id)
        assertEquals("the snackbar says it", false, statusIsLive())

        tap("Skip Only")
        pageSays("Skipped")
        compose.idleUntil { shown("Edition skipped: nothing left to send") }
        assertEquals(false, statusIsLive())

        // No snackbar for going back to ready to send, nor for a finish made anywhere but here.
        tap("Put Only back to waiting")
        pageSays("Ready to send")
        assertEquals(true, statusIsLive())
        runBlocking { repo.markFinished(id, 0) }
        compose.idleUntil { article(articles[0]).ending == ArticleEnd.READ_HERE }
        pageSays("Read")
        assertEquals("nothing else says it", true, statusIsLive())
    }

    /**
     * The Undo goes as soon as the tap can't be taken back: here the edition is marked sent while
     * it shows. Undone then, the article would leave an edition that went, and go out again.
     */
    @Test
    fun theUndoGoesOnceTheEditionIsSent() {
        val (id, articles) = edition("First", "Second", ended = { if (it == 0) ArticleState.DELIVERED to ArticleEnd.HEARD_HERE else ArticleState.IN_EDITION to null })
        val vm = page(id)

        tap("Mark Second read")
        compose.idleUntil { vm.finishedNotice.value != null && shown("Undo") }
        compose.onNodeWithContentDescription("More options").performClick()
        compose.onNodeWithText("Mark as sent").performClick()

        compose.idleUntil { statusOf(id) == EditionStatus.DELIVERED && vm.finishedNotice.value == null && !shown("Undo") }
        pageSays("Sent")
        assertEquals("read on the phone before it went, it stays so", ArticleEnd.READ_HERE, article(articles[1]).ending)
    }

    /** Nor does it wait for the page: with a share sheet over it, the Undo is gone before the page is back. */
    @Test
    fun theUndoGoesWithoutThePageInFront() {
        val (id, articles) = edition("Only")
        val vm = viewModels.add(EditionDetailViewModel(repo, id) {})

        vm.toggleDone(articles[0])
        idleUntil { vm.finishedNotice.value != null }
        runBlocking { repo.markSent(id) }

        idleUntil { vm.finishedNotice.value == null }
    }

    /**
     * A paid post left out with nothing free says "Skipped: nothing free" in an edition's contents
     * as on its source's page, and its mark's state is the word that line starts with.
     */
    @Test
    fun aPaidPostLeftOutSaysSkippedInTheContentsAndOnItsMark() {
        val (id, _) = edition("Paid", status = EditionStatus.FAILED, error = EditionBuilder.NOT_SENT, paidSkipped = true, ended = { ArticleState.EXPIRED to ArticleEnd.EXPIRED })
        page(id)

        compose.onNodeWithText("Skipped: nothing free").assertExists()
        val mark = compose.onNodeWithContentDescription("Put Paid back to waiting").fetchSemanticsNode()
        assertEquals("Skipped", mark.config[SemanticsProperties.StateDescription])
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
        assertEquals("read and heard on the phone, they keep that", listOf(ArticleEnd.READ_HERE, ArticleEnd.HEARD_HERE), articles.map { article(it).ending })
    }

    /**
     * As a finished edition is sent, Today goes from "read" to "sent" and never by way of "ready
     * to send", with Send in the lead for a frame: on e-ink that is a refresh of its own. The
     * list and how its editions finished are read together, so no state has one without the other.
     */
    @Test
    fun todayNeverHasAFinishedEditionAsReadyToSendOnItsWayToSent() {
        val (id, _) = edition("Only", ended = { ArticleState.DELIVERED to ArticleEnd.READ_HERE })
        val vm = viewModels.add(TodayViewModel(repo, flowOf(null)) {})
        val seen = mutableListOf<TodayState>()
        val watching = vm.viewModelScope.launch(Dispatchers.Unconfined) { vm.state.collect { seen += it } }
        fun status() = vm.state.value.editions?.firstOrNull()?.status
        idleUntil { status() == EditionStatus.READY }

        // Marked as not sent, it is finished again: there and back, to give a wrong order its chances.
        repeat(25) {
            runBlocking { repo.markSent(id) }
            idleUntil { status() == EditionStatus.DELIVERED }
            runBlocking { repo.markNotSent(id) }
            idleUntil { status() == EditionStatus.READY }
        }
        watching.cancel()

        val readyToSend = seen.filter { state -> state.editions?.any { it.status == EditionStatus.READY && it.id !in state.finished } == true }
        assertEquals("states with the finished edition as ready to send", 0, readyToSend.size)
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

    /**
     * Let go when a newer edition was made, a finished one is still a finished one, not one that
     * wasn't sent: it says how it finished, and Mark as sent waits in its menu, not on a line
     * asking whether it went another way.
     */
    @Test
    fun aFinishedEditionLetGoForANewerOneStillLooksFinished() {
        val (id, _) = edition("Only", status = EditionStatus.FAILED, error = EditionBuilder.READ_NOTE, ended = { ArticleState.DELIVERED to ArticleEnd.READ_HERE })
        page(id)
        pageSays("Read")
        compose.onNodeWithText(EditionBuilder.READ_NOTE).assertExists()
        compose.onNodeWithText("Not sent").assertDoesNotExist()
        compose.onNodeWithText("Sent it another way?").assertDoesNotExist()
        compose.onNodeWithText("Mark as sent").assertDoesNotExist()

        // Its book is still here, so it can still have gone out another way.
        compose.onNodeWithContentDescription("More options").performClick()
        compose.onNodeWithText("Mark as sent").performClick()
        compose.idleUntil { statusOf(id) == EditionStatus.DELIVERED }
    }

    /**
     * Let go as not sent with an article still waiting, which went back: once that one is read
     * too, nothing of the edition's is left to reach the reader, and it says "Read" like one that
     * finished before it was let go. Its note no longer says only that its articles went back.
     */
    @Test
    fun anEditionLetGoAsNotSentSaysReadOnceWhatItGaveBackIsDone() {
        val (id, articles) = edition("Read here", "Went back", status = EditionStatus.FAILED, error = EditionBuilder.NOT_SENT) {
            if (it == 0) ArticleState.DELIVERED to ArticleEnd.READ_HERE else ArticleState.NEW to null
        }
        page(id)
        pageSays("Not sent")
        compose.onNodeWithText(EditionBuilder.NOT_SENT).assertExists()

        runBlocking { db.articles().setDelivered(listOf(articles[1]), ArticleEnd.HEARD_HERE) }

        pageSays("Read")
        compose.onNodeWithText(EditionBuilder.DONE_SINCE_NOTE).assertExists()
        compose.onNodeWithText(EditionBuilder.NOT_SENT).assertDoesNotExist()
        compose.onNodeWithText("Sent it another way?").assertDoesNotExist()
        compose.onNodeWithContentDescription("More options").performClick()
        compose.onNodeWithText("Mark as sent").assertExists()
    }

    /** The same in Today's list of editions. */
    @Test
    fun todayListsAnEditionLetGoAsNotSentAsReadOnceWhatItGaveBackIsDone() {
        val (_, articles) = edition("Read here", "Went back", status = EditionStatus.FAILED, error = EditionBuilder.NOT_SENT) {
            if (it == 0) ArticleState.DELIVERED to ArticleEnd.READ_HERE else ArticleState.NEW to null
        }
        today()
        compose.idleUntil { says("2 articles · about 8 min · not sent") }

        runBlocking { db.articles().setDelivered(listOf(articles[1]), ArticleEnd.HEARD_HERE) }
        compose.idleUntil { says("2 articles · about 8 min · read") }
    }

    /** A build that failed made nothing to send: it isn't called "Not sent", the name of one made and let go unsent. */
    @Test
    fun aBuildThatFailedSaysItCouldNotBeMade() {
        val (id, _) = edition("Never fetched", status = EditionStatus.FAILED, error = EditionBuilder.UNEXPECTED) { ArticleState.NEW to null }
        page(id)
        pageSays("Couldn't be made")
    }

    @Test
    fun todayListsABuildThatFailedAsCouldNotBeMade() {
        edition("Never fetched", status = EditionStatus.FAILED, error = EditionBuilder.UNEXPECTED) { ArticleState.NEW to null }
        today()
        compose.idleUntil { shown("· couldn't be made") }
        org.junit.Assert.assertFalse(shown("not sent"))
    }

    /** A done article starred is on its way back into an edition: the one that gave it back isn't done. */
    @Test
    fun anEditionLetGoAsNotSentStaysNotSentWhileAnArticleOfItsIsStarred() {
        val (id, articles) = edition("Read here", "Skipped, then starred", status = EditionStatus.FAILED, error = EditionBuilder.NOT_SENT) {
            if (it == 0) ArticleState.DELIVERED to ArticleEnd.READ_HERE else ArticleState.SKIPPED to ArticleEnd.SKIPPED
        }
        page(id)
        pageSays("Read")

        runBlocking { db.articles().starAll(listOf(articles[1]), java.time.Instant.parse("2026-10-01T08:00:00Z")) }
        pageSays("Not sent")
    }

    /** One whose article went out in a later edition wasn't read: "not sent" and its note still say where it went. */
    @Test
    fun anEditionLetGoAsNotSentStaysNotSentWhenWhatItGaveBackWasSentLater() {
        val (id, _) = edition("Read here", "Sent later", status = EditionStatus.FAILED, error = EditionBuilder.NOT_SENT) {
            if (it == 0) ArticleState.DELIVERED to ArticleEnd.READ_HERE else ArticleState.DELIVERED to ArticleEnd.SENT
        }
        page(id)
        pageSays("Not sent")
        compose.onNodeWithText(EditionBuilder.NOT_SENT).assertExists()
        compose.onNodeWithText("Sent it another way?").assertExists()
    }

    /**
     * On Today, the newest edition left being one let go finished (the one made after it was
     * deleted): the card of a finished edition, with its headlines, no note and no line; all
     * skipped, it offers what a ready one all skipped does.
     */
    @Test
    fun todaysCardForAFinishedEditionLetGoIsAFinishedCard() {
        val (id, _) = edition("First", "Second", status = EditionStatus.FAILED, error = EditionBuilder.SKIPPED_NOTE, ended = { ArticleState.SKIPPED to ArticleEnd.SKIPPED })
        today()
        compose.idleUntil { says("2 articles · about 8 min · skipped") && shown("First") }
        compose.onNodeWithText(EditionBuilder.SKIPPED_NOTE).assertDoesNotExist()
        compose.onNodeWithText("Sent it another way?").assertDoesNotExist()
        compose.onNodeWithText("Mark as sent").assertDoesNotExist()
        compose.onNodeWithText("Make another edition").assertExists()

        compose.onNodeWithContentDescription("More options for Tuesday Morning Edition").performClick()
        compose.onNodeWithText("Mark as sent").performClick()
        compose.idleUntil { statusOf(id) == EditionStatus.DELIVERED }
    }
}

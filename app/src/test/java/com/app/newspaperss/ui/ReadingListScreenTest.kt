package com.app.newspaperss.ui

import com.app.newspaperss.testutil.idleUntil
import android.content.Intent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasText
import androidx.compose.runtime.CompositionLocalProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.app.newspaperss.testutil.TestApp
import com.app.newspaperss.work.ReadingTimeWorker
import androidx.work.testing.TestListenableWorkerBuilder
import com.app.newspaperss.ui.readinglist.ReadingListScreen
import com.app.newspaperss.ui.readinglist.ReadingListViewModel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(application = TestApp::class)
class ReadingListScreenTest {
    @get:Rule val compose = createComposeRule()
    private val app = ApplicationProvider.getApplicationContext<TestApp>()

    private fun waitFor(text: String) = compose.idleUntil {
        compose.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()
    }

    /** How many saved links go in each edition, set here as on any source's page. */
    @Test
    fun theReadingListSetsHowManySavedLinksGoInEachEdition() {
        val list = app.container.readingList
        val vm = ReadingListViewModel(list, app.container.sources, kotlinx.coroutines.flow.flowOf(1))
        compose.setContent { ReadingListScreen(vm, onBack = {}) }
        waitFor("1 article from your reading list, then more if there's room")
        // Named as the row on Sources that opens it, with the menu every other page has.
        compose.onNodeWithText("Your reading list").assertExists()
        compose.onNodeWithContentDescription("More options").assertExists()

        compose.onNodeWithContentDescription("More articles from your reading list").performClick()
        waitFor("At most 2 articles from your reading list in each edition")
        assertEquals(2, runBlocking { app.container.db.sources().publication(list.sourceId(), com.app.newspaperss.data.PublicationEntity.OWN)?.maxArticles })

        compose.onNodeWithText("Use your edition setting").performClick()
        waitFor("1 article from your reading list, then more if there's room")
    }

    @Test
    fun aSavedLinkShowsItsReadingTimeAndOpensInTheBrowser() {
        val list = app.container.readingList
        runBlocking {
            list.save("https://a.example/2026/09/why-tides-matter/123", null)
            list.save("https://b.example/long-read", "A long read")
            val long = app.container.db.articles().allForSource(list.sourceId()).single { it.url.endsWith("long-read") }
            app.container.db.articles().setPageWords(long.id, 2380)
        }
        val vm = ReadingListViewModel(list)
        compose.setContent { ReadingListScreen(vm, onBack = {}) }

        // Before its title is found, a title made from the address, not the bare domain.
        waitFor("Why tides matter")
        waitFor("b.example · 10 min read")

        compose.onNodeWithText("A long read").performClick()
        val opened = shadowOf(app).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, opened.action)
        assertEquals("https://b.example/long-read", opened.dataString)
    }

    @Test
    fun anImportedLinkGetsItsReadingTimeInTheBackground() {
        val list = app.container.readingList
        val words = "word ".repeat(2380)
        app.http.page("https://b.example/long-read", "<html><head><title>A page</title></head><body><article><p>$words</p></article></body></html>")
        // A Pocket export gives the title, so nothing looks the page up when it arrives.
        runBlocking { list.import("title,url,time_added,tags,status\nA long read,https://b.example/long-read,1712345678,,unread\n") }
        val vm = ReadingListViewModel(list)
        compose.setContent { ReadingListScreen(vm, onBack = {}) }
        waitFor("A long read")
        compose.onNodeWithText("b.example").assertExists()

        runBlocking { TestListenableWorkerBuilder<ReadingTimeWorker>(app).build().doWork() }
        waitFor("b.example · 10 min read")
    }

    @Test
    fun aLinkThatCanNeverBeReadSaysWhyAndCanStillBeOpened() {
        val list = app.container.readingList
        runBlocking {
            list.save("https://b.example/report.pdf", "Annual report")
            val saved = app.container.db.articles().allForSource(list.sourceId()).single()
            app.container.db.articles().setUnreadable(saved.id, "not a web page")
        }
        val vm = ReadingListViewModel(list)
        compose.setContent { ReadingListScreen(vm, onBack = {}) }

        waitFor("Can't go in your paper: it isn't a web page")
        compose.onNodeWithText("Annual report").performClick()
        assertEquals("https://b.example/report.pdf", shadowOf(app).nextStartedActivity.dataString)
        compose.onNodeWithContentDescription("Remove Annual report").assertExists()
    }

    @Test
    fun aRemovedLinkCanBeUndoneAndIsUntouched() {
        val list = app.container.readingList
        runBlocking { list.save("https://b.example/long-read", "A long read") }
        val before = runBlocking { app.container.db.articles().allForSource(list.sourceId()).single() }
        val vm = ReadingListViewModel(list)
        compose.setContent { ReadingListScreen(vm, onBack = {}) }
        waitFor("A long read")

        // Named, so TalkBack doesn't read "Remove" on every row alike.
        compose.onNodeWithContentDescription("Remove A long read").performClick()
        waitFor("Removed “A long read”")
        compose.onNodeWithText("A long read").assertDoesNotExist()
        compose.onNodeWithText("Undo").performClick()

        waitFor("A long read")
        assertEquals(listOf(before), runBlocking { app.container.db.articles().allForSource(list.sourceId()) })
    }

    @Test
    fun leavingTheScreenKeepsAWaitingRemoval() {
        // Another tab keeps this screen's ViewModel alive, so leaving must settle it.
        val list = app.container.readingList
        runBlocking { list.save("https://a.example/one", "One") }
        val vm = ReadingListViewModel(list, outlive = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined))
        var shown by mutableStateOf(true)
        compose.setContent { if (shown) ReadingListScreen(vm, onBack = {}) }
        waitFor("One")
        compose.onNodeWithContentDescription("Remove One").performClick()
        waitFor("Removed “One”")

        shown = false
        compose.waitForIdle()
        assertEquals("settled on the way out", null, vm.removed.value)

        compose.idleUntil { runBlocking { app.container.db.articles().allForSource(list.sourceId()) }.isEmpty() }
    }

    @Test
    fun aRemovalIsKeptOnceUndoIsGoneEvenIfTheScreenIsLeft() {
        val list = app.container.readingList
        runBlocking { list.save("https://a.example/one", "One"); list.save("https://b.example/two", "Two") }
        val vm = ReadingListViewModel(list, outlive = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined))
        compose.setContent { ReadingListScreen(vm, onBack = {}) }
        waitFor("One")

        compose.onNodeWithContentDescription("Remove One").performClick()
        // A second removal settles the first; leaving settles the second.
        compose.onNodeWithContentDescription("Remove Two").performClick()
        compose.idleUntil { runBlocking { app.container.db.articles().allForSource(list.sourceId()) }.map { it.title } == listOf("Two") }
        vm.commitRemove()
        compose.idleUntil { runBlocking { app.container.db.articles().allForSource(list.sourceId()) }.isEmpty() }
    }

    /** Moved by hand: the app going to the background and coming back. */
    private class Owner : LifecycleOwner {
        val registry = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
        override val lifecycle: Lifecycle get() = registry
    }

    @Test
    fun aRemovalWaitingForUndoIsSettledWhenTheAppGoesToTheBackground() {
        val list = app.container.readingList
        runBlocking { list.save("https://b.example/long-read", "A long read") }
        val vm = ReadingListViewModel(list)
        val owner = Owner()
        compose.setContent { CompositionLocalProvider(LocalLifecycleOwner provides owner) { ReadingListScreen(vm, onBack = {}) } }
        waitFor("A long read")
        compose.onNodeWithContentDescription("Remove A long read").performClick()
        waitFor("Removed “A long read”")

        // Not left waiting: an edition made meanwhile would take it, and a killed app would bring it back.
        compose.runOnUiThread { owner.registry.currentState = Lifecycle.State.CREATED }
        compose.idleUntil { runBlocking { app.container.db.articles().allForSource(list.sourceId()) }.isEmpty() }
        assertEquals(null, vm.removed.value)

        compose.runOnUiThread { owner.registry.currentState = Lifecycle.State.RESUMED }
        compose.waitForIdle()
        compose.onNodeWithText("Undo").assertDoesNotExist()
    }
}

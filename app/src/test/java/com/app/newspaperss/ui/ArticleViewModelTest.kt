package com.app.newspaperss.ui

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.app.newspaperss.data.AppDatabase
import com.app.newspaperss.data.ArticleEntity
import com.app.newspaperss.data.ArticleState
import com.app.newspaperss.data.EditionArticleEntity
import com.app.newspaperss.data.EditionEntity
import com.app.newspaperss.data.EditionRepository
import com.app.newspaperss.data.EditionStatus
import com.app.newspaperss.data.FeedMoves
import com.app.newspaperss.data.SourceEntity
import com.app.newspaperss.listen.Outcome
import com.app.newspaperss.settings.Settings
import com.app.newspaperss.testutil.TestApp
import com.app.newspaperss.testutil.ViewModels
import com.app.newspaperss.testutil.closeAfter
import com.app.newspaperss.testutil.idleUntil
import com.app.newspaperss.ui.edition.ArticleViewModel
import java.io.File
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** What the article view is told about its edition, and when the banners are worked out again. */
@RunWith(AndroidJUnit4::class)
@Config(application = TestApp::class)
class ArticleViewModelTest {
    @get:Rule(order = 0) val closeDb = closeAfter { db.close() }
    @get:Rule(order = 1) val viewModels = ViewModels()

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
    private val repo by lazy { EditionRepository(db, File(app.filesDir, "editions").apply { mkdirs() }) }
    private val settings = MutableStateFlow(Settings())
    private val watching = MainScope()
    private var asked = 0
    private var answer: () -> Map<Int, Outcome>? = { mapOf(0 to Outcome.Plays(60)) }

    @After fun stopWatching() = watching.cancel()

    private fun edition(vararg titles: String): Long = runBlocking {
        val source = db.sources().insert(SourceEntity(url = "https://example.com/feed", title = "Example News"))
        val ids = titles.map { db.articles().insertIgnoring(ArticleEntity(sourceId = source, guid = it, url = "https://example.com/$it", title = it, state = ArticleState.IN_EDITION)) }
        val id = db.editions().insert(EditionEntity(title = "Tuesday Morning Edition", status = EditionStatus.READY, fileName = "e.epub", articleCount = titles.size, minutes = 8.0))
        db.editions().insertArticles(titles.mapIndexed { i, title -> EditionArticleEntity(editionId = id, articleId = ids[i], position = i, title = title, sourceTitle = "Example News", minutes = 4.0) })
        id
    }

    private fun open(id: Long): ArticleViewModel =
        viewModels.add(ArticleViewModel(repo, id, settings, flowOf(FeedMoves.State())) { asked++; answer() }).also { vm ->
            listOf(vm.contents, vm.edition, vm.editionTitle, vm.outcomes).forEach { it.launchIn(watching) }
            vm.onShown()
        }

    @Test
    fun theBannersAreWorkedOutOnceForAnEditionAndAgainWhenATickChangesOrTheScreenComesBack() {
        val vm = open(edition("One", "Two"))
        idleUntil { vm.outcomes.value != null }
        assertEquals(mapOf(0 to Outcome.Plays(60)), vm.outcomes.value!!.getOrThrow())
        assertEquals(listOf("One", "Two"), vm.contents.value!!.map { it.entry.title })
        assertEquals(1, asked)

        // A setting that isn't about recordings, and an article read: neither hides the banners.
        settings.value = settings.value.copy(previewTextSize = com.app.newspaperss.settings.PreviewTextSize.entries.last())
        runBlocking { repo.markFinished(vm.editionId, 0) }
        idleUntil { vm.contents.value!![0].state != ArticleState.IN_EDITION }

        settings.value = settings.value.copy(recordings = settings.value.recordings.copy(readings = !settings.value.recordings.readings))
        idleUntil { asked >= 2 && vm.outcomes.value != null }
        assertEquals("once more for the tick, not for the text size or the article read", 2, asked)

        vm.onShown()
        idleUntil { asked >= 3 && vm.outcomes.value != null }
        assertEquals(3, asked)
    }

    @Test
    fun aBookThatWontOpenLeavesTheBannersToTheDetectorAndADeletedEditionKeepsItsTitle() {
        answer = { null }
        val id = edition("One")
        val vm = open(id)
        idleUntil { vm.outcomes.value != null && vm.editionTitle.value != null }
        assertTrue(vm.outcomes.value!!.isFailure)

        runBlocking { db.editions().deleteEmpty(id) }
        idleUntil { vm.contents.value?.isEmpty() == true && vm.edition.value == null }
        assertEquals("Tuesday Morning Edition", vm.editionTitle.value)
        idleUntil { vm.outcomes.value == null }
        assertEquals("nothing to work out for an edition with no articles", 1, asked)
    }
}

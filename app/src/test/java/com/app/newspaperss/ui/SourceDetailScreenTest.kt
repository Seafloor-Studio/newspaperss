package com.app.newspaperss.ui

import org.junit.Assert.assertFalse
import com.app.newspaperss.ui.components.BUILDING_NOTE
import com.app.newspaperss.data.PublicationEntity
import com.app.newspaperss.data.MarkedRead
import com.app.newspaperss.data.EditionArticleEntity
import com.app.newspaperss.data.EditionEntity
import com.app.newspaperss.data.EditionStatus
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import org.robolectric.Shadows.shadowOf
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertTrue
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertHasClickAction
import android.content.Intent
import android.app.Application
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.app.newspaperss.data.AppDatabase
import com.app.newspaperss.core.extract.ContentMode
import com.app.newspaperss.core.extract.FullTextEvidence
import com.app.newspaperss.core.episodes.EpisodeKind
import com.app.newspaperss.data.ArticleEnd
import com.app.newspaperss.data.ArticleEntity
import com.app.newspaperss.data.ArticleState
import com.app.newspaperss.data.SourceRepository
import com.app.newspaperss.data.insertNew
import com.app.newspaperss.testutil.TestApp
import com.app.newspaperss.testutil.ViewModels
import com.app.newspaperss.testutil.closeAfter
import com.app.newspaperss.testutil.idleUntil
import com.app.newspaperss.ui.sources.SourceDetailScreen
import com.app.newspaperss.ui.sources.HELD_NOTICE
import com.app.newspaperss.ui.sources.SourceDetailViewModel
import com.app.newspaperss.ui.sources.failingLine
import com.app.newspaperss.ui.sources.lastCheckedLine
import com.app.newspaperss.ui.sources.looksRead
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.rules.TemporaryFolder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import com.app.newspaperss.ui.components.LocalClock
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.Locale

@RunWith(AndroidJUnit4::class)
@Config(application = TestApp::class)
class SourceDetailScreenTest {
    @get:Rule(order = 0) val closeDb = closeAfter { db.close() }
    @get:Rule(order = 1) val tmp = TemporaryFolder()
    @get:Rule(order = 2) val compose = createComposeRule()
    @get:Rule(order = 3) val viewModels = ViewModels()

    private val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java)
        .allowMainThreadQueries().build()
    // A Tuesday morning: lines like "Failing for 3 days" count days on the screen's clock.
    private val clock = Clock.fixed(Instant.parse("2026-09-29T07:15:00Z"), ZoneOffset.UTC)
    private val repo = SourceRepository(db, clock)

    @Composable
    private fun atClock(content: @Composable () -> Unit) = CompositionLocalProvider(LocalClock provides clock, content = content)

    private fun visible(text: String) = compose.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun showsHowTheSourceIsDoingAndWhatHappenedToItsArticles() {
        val id = runBlocking {
            val id = repo.addFeed("https://example.com/feed", "Example")
            db.articles().insertNew(
                listOf(
                    ArticleEntity(sourceId = id, guid = "1", url = "https://example.com/1", title = "Went out"),
                    ArticleEntity(sourceId = id, guid = "2", url = "https://example.com/2", title = "Still waiting"),
                ),
            )
            db.articles().setState(listOf(db.articles().buildCandidates().first { it.guid == "1" }.id), ArticleState.DELIVERED)
            db.sources().recordFailure(id, clock.instant().minus(Duration.ofDays(3)), "Couldn't reach the site.")
            db.sources().recordFailure(id, clock.instant(), "Couldn't reach the site.")
            id
        }
        var back = false
        val vm = viewModels.add(SourceDetailViewModel(repo, id, flowOf(1)))
        compose.setContent { atClock { SourceDetailScreen(vm, onBack = { back = true }) } }
        compose.idleUntil { visible("Couldn't reach the site.") }

        compose.onNodeWithText("Failing for 3 days", substring = true).assertExists()
        val list = compose.onNode(hasScrollAction())
        list.performScrollToNode(hasText("Went out"))
        compose.onNodeWithText("· Sent", substring = true).assertExists()
        list.performScrollToNode(hasText("· Waiting, ", substring = true))
        list.performScrollToIndex(0)

        compose.onNodeWithContentDescription("More options").performClick()
        compose.onNodeWithText("Remove source").performClick()
        compose.onNodeWithText("Keep").performClick()
        assertEquals(1, runBlocking { db.sources().all().size })

        compose.onNodeWithContentDescription("More options").performClick()
        compose.onNodeWithText("Remove source").performClick()
        compose.onNodeWithText("Remove Example?").assertExists()
        compose.onNode(hasText("Remove source") and hasAnyAncestor(isDialog())).performClick()
        // Compose only recomposes for the removal when its test clock runs.
        compose.idleUntil { back }

        assertEquals(emptyList<Any>(), runBlocking { db.sources().all() })
    }

    /**
     * One row says the rule in force, default or not, then what else differs, in the sheet's
     * order. Left out leads the page instead, with the button that undoes it.
     */
    @Test
    fun theSettingsRowSaysTheRuleAndLeftOutLeadsThePage() {
        val id = runBlocking {
            val id = repo.addFeed("https://example.com/feed", "Example")
            db.sources().recordFailure(id, clock.instant().minus(Duration.ofDays(3)), "Couldn't reach the site.")
            db.sources().recordFailure(id, clock.instant(), "Couldn't reach the site.")
            id
        }
        val vm = viewModels.add(SourceDetailViewModel(repo, id, flowOf(1)))
        compose.setContent { atClock { SourceDetailScreen(vm, onBack = {}) } }
        compose.idleUntil { visible("Failing for 3 days") }

        settingsRow("1 article an edition, more if there's room").assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)).performClick()
        compose.idleUntil { visible("Leave out of my paper") }
        compose.onNodeWithText("Leave out of my paper").performClick()
        compose.idleUntil { visible("its waiting articles go, except ones you starred") }
        compose.onNodeWithText("Leave out").performClick()
        settle { visible("Left out of your paper") && !visible("Failing for") && visible("Bring back") }
        assertFalse("left out, the page offers only Bring back", hasSettingsRow("1 article an edition, more if there's room"))
        assertNull("time spent left out isn't time spent failing", runBlocking { db.sources().byId(id)!!.failingSince })

        compose.onNodeWithText("Bring back").performClick()
        settle { !visible("Left out of your paper") && !visible("Bring back") }
        settingsRow("1 article an edition, more if there's room").performClick()
        compose.idleUntil { visible("Leave out of my paper") }
        compose.onNodeWithContentDescription("More articles from this site").performClick()
        settle { hasSettingsRow("At most 2 articles an edition") }
        compose.onNodeWithText("Article text").performClick()
        compose.onNodeWithText("Always fetch the full page").performClick()
        settle { hasSettingsRow("At most 2 articles an edition. Full page (your choice)") }

        compose.onNodeWithText("Use your edition setting").performClick()
        settle { hasSettingsRow("1 article an edition, more if there's room. Full page (your choice)") }
    }

    /** Only a source that posts recordings has the switch; off, Listen's voice reads its posts instead. */
    @Test
    @Config(qualifiers = "w411dp-h1600dp")
    fun aSourceThatPostsRecordingsCanKeepThemOutOfListen() {
        val (id, _) = sourceWithArticles()
        show(id)
        openSettings()
        assertFalse("not on a source that posts none", visible("Its recordings in Listen"))

        // An episode's notes play nothing in place, so their audio alone doesn't bring the switch.
        runBlocking {
            db.articles().insertNew(listOf(ArticleEntity(sourceId = id, guid = "notes", url = "https://example.com/notes", title = "Article notes", audioUrl = "https://cdn.example/notes.mp3", episodeKind = EpisodeKind.NOTES)))
        }
        settle { visible("Article notes") }
        assertFalse(visible("Its recordings in Listen"))

        runBlocking {
            db.articles().insertNew(listOf(ArticleEntity(sourceId = id, guid = "read", url = "https://example.com/read", title = "Article read aloud", audioUrl = "https://cdn.example/read.mp3", episodeKind = EpisodeKind.ARTICLE)))
        }
        settle { visible("Its recordings in Listen") }
        compose.onNodeWithText("Its recordings in Listen").assertIsOn().performClick()
        settle { runBlocking { db.sources().publication(id, PublicationEntity.OWN)?.recordingsOff } == true && hasSettingsRow("1 article an edition, more if there's room. Recordings off") }
        compose.onNodeWithText("Its recordings in Listen").assertIsOff()

        compose.onNodeWithText("Its recordings in Listen").performClick()
        settle { runBlocking { db.sources().publication(id, PublicationEntity.OWN)?.recordingsOff } == false && hasSettingsRow("1 article an edition, more if there's room") }
    }

    /** Release builds play no recordings, so a source there has no switch for them. */
    @Test
    fun withoutRecordingsInTheBuildThereIsNoSwitch() {
        val id = runBlocking {
            val id = repo.addFeed("https://example.com/feed", "Example")
            db.articles().insertNew(listOf(ArticleEntity(sourceId = id, guid = "read", url = "https://example.com/read", title = "Article read aloud", audioUrl = "https://cdn.example/read.mp3", episodeKind = EpisodeKind.ARTICLE)))
            id
        }
        val vm = viewModels.add(SourceDetailViewModel(repo, id, flowOf(1), recordings = false))
        compose.setContent { atClock { SourceDetailScreen(vm, onBack = {}) } }
        compose.idleUntil { visible("Article read aloud") }
        openSettings()
        assertFalse(visible("Its recordings in Listen"))
    }

    /** An open sheet is open again after a rotation or the app coming back. */
    @Test
    fun theSettingsSheetSurvivesTheScreenBeingRecreated() {
        val (id, _) = sourceWithArticles()
        val vm = viewModels.add(SourceDetailViewModel(repo, id, flowOf(1)))
        val restoration = StateRestorationTester(compose)
        restoration.setContent { atClock { SourceDetailScreen(vm, onBack = {}) } }
        compose.idleUntil { visible("Article waiting") }
        openSettings()

        restoration.emulateSavedInstanceStateRestore()

        settle { visible("Leave out of my paper") }
    }

    @Test
    fun episodePostsSayWhatTheyAreAndHowOftenTheSourcePostsThem() {
        val titles = listOf("October 15", "Corruption as a Driving Force", "Episode 12", "Transcript: Episode 12", "An essay", "Never judged")
        val id = runBlocking {
            val id = repo.addFeed("https://example.com/feed", "Letters")
            db.articles().insertNew(
                titles.mapIndexed { i, title ->
                    ArticleEntity(sourceId = id, guid = title, url = "https://example.com/$i", title = title, discoveredAt = clock.instant().minusSeconds(i * 60L))
                },
            )
            db.articles().pairEpisode(id, "October 15", "Corruption as a Driving Force", EpisodeKind.ARTICLE)
            db.articles().pairEpisode(id, "Corruption as a Driving Force", "October 15", EpisodeKind.AUDIO_VERSION)
            db.articles().setEpisodeKind(id, "Episode 12", EpisodeKind.NOTES)
            db.articles().pairEpisode(id, "Transcript: Episode 12", "Episode 12", EpisodeKind.TRANSCRIPT)
            db.articles().setEpisodeKind(id, "An essay", EpisodeKind.ARTICLE)
            db.sources().recordSuccess(id, clock.instant(), null, null, "")
            id
        }
        val vm = viewModels.add(SourceDetailViewModel(repo, id, flowOf(1)))
        compose.setContent { atClock { SourceDetailScreen(vm, onBack = {}) } }
        compose.idleUntil { visible("Newest articles") }

        val list = compose.onNode(hasScrollAction())
        list.performScrollToNode(hasText("Audio version of “October 15”"))
        list.performScrollToNode(hasText("Has an audio version"))
        list.performScrollToNode(hasText("Transcript of “Episode 12”"))

        // How often is a fact about the source's settings, not its health: in the sheet, under the
        // recordings switch. One episode, its notes and transcript counted once; a reading isn't an
        // episode, and the article never judged doesn't count either way.
        list.performScrollToIndex(0)
        assertFalse("not on the page", visible("Posts episodes"))
        openSettings()
        settle { visible("Its recordings in Listen") }
        compose.onNodeWithText("Posts episodes: 1 of the last 5 posts").assertExists()
    }

    /**
     * A site found to send only summaries says so in its settings row and sheet, not in the header,
     * which keeps to how it's doing; the sheet says when it's because the site blocks fetching.
     */
    @Test
    fun summariesOnlyIsSaidInTheSettingsNotTheHeader() {
        val id = runBlocking {
            val id = repo.addFeed("https://example.com/feed", "Example")
            db.articles().insertNew(listOf(ArticleEntity(sourceId = id, guid = "1", url = "https://example.com/1", title = "A summary", discoveredAt = clock.instant())))
            db.sources().recordSuccess(id, clock.instant(), null, null, "")
            db.sources().savePublication(PublicationEntity(id, PublicationEntity.OWN, ContentMode.FEED, FullTextEvidence.BLOCKED))
            id
        }
        val vm = viewModels.add(SourceDetailViewModel(repo, id, flowOf(1)))
        compose.setContent { atClock { SourceDetailScreen(vm, onBack = {}) } }
        settle { hasSettingsRow("1 article an edition, more if there's room. Summaries only") }

        assertTrue(visible("New articles today"))
        assertFalse("not in the header", visible("Only summaries"))
        assertFalse("not in the header", visible("blocks fetching"))
        openSettings()
        compose.idleUntil {
            compose.onAllNodes(hasText("Article text") and hasText("Automatic · summaries only: the site blocks fetching the full page")).fetchSemanticsNodes().isNotEmpty()
        }
    }

    /** A site's own number stays put when the edition setting changes, until the reader hands it back. */
    @Test
    fun aSiteCanHaveItsOwnNumberOfArticles() {
        val id = runBlocking { repo.addFeed("https://example.com/feed", "Example") }
        val defaultMax = MutableStateFlow(2)
        val vm = viewModels.add(SourceDetailViewModel(repo, id, defaultMax))
        compose.setContent { atClock { SourceDetailScreen(vm, onBack = {}) } }
        openSettings()
        compose.idleUntil { visible("2 articles from this site, then more if there's room") }

        compose.onNodeWithContentDescription("More articles from this site").performClick()
        compose.onNodeWithContentDescription("More articles from this site").performClick()
        compose.idleUntil { visible("At most 4 articles from this site") }
        compose.onNodeWithText("Your edition setting: 2 articles", substring = true).assertExists()

        defaultMax.value = 1
        compose.idleUntil { visible("Your edition setting: 1 article") }
        assertEquals(4, runBlocking { db.sources().publication(id, PublicationEntity.OWN)?.maxArticles })

        compose.onNodeWithText("Use your edition setting").performClick()
        compose.idleUntil { visible("1 article from this site, then more if there's room") }
        assertNull(runBlocking { db.sources().publication(id, PublicationEntity.OWN)?.maxArticles })
    }

    /** The row says what it sets: the reader's choice, or Automatic and what the check has found so far. */
    @Test
    fun theArticleTextRowNamesTheSetting() {
        val id = runBlocking { repo.addFeed("https://example.com/feed", "Example") }
        val vm = viewModels.add(SourceDetailViewModel(repo, id, flowOf(1)))
        compose.setContent { atClock { SourceDetailScreen(vm, onBack = {}) } }
        openSettings()
        compose.idleUntil { compose.onAllNodes(hasText("Article text") and hasText("Automatic · still checking")).fetchSemanticsNodes().isNotEmpty() }

        runBlocking { db.sources().savePublication(PublicationEntity(id, PublicationEntity.OWN, ContentMode.FEED, FullTextEvidence.FEED_SHORT)) }
        compose.idleUntil { compose.onAllNodes(hasText("Article text") and hasText("Automatic · summaries only")).fetchSemanticsNodes().isNotEmpty() }

        runBlocking { repo.chooseContentMode(id, PublicationEntity.OWN, ContentMode.PAGE) }

        compose.idleUntil { compose.onAllNodes(hasText("Article text") and hasText("Full page")).fetchSemanticsNodes().isNotEmpty() }
    }

    /** At the default of 1, the edition's number is soft; a noisy site can still be held to 1 for good. */
    @Test
    fun aSiteCanBeHeldToOneArticleEvenWhenTheEditionAllowsOne() {
        val id = runBlocking { repo.addFeed("https://example.com/feed", "Example") }
        val vm = viewModels.add(SourceDetailViewModel(repo, id, flowOf(1)))
        compose.setContent { atClock { SourceDetailScreen(vm, onBack = {}) } }
        openSettings()
        compose.idleUntil { visible("1 article from this site, then more if there's room") }

        compose.onNodeWithContentDescription("Fewer articles from this site").performClick()

        compose.idleUntil { visible("At most 1 article from this site") }
        assertEquals(1, runBlocking { db.sources().publication(id, PublicationEntity.OWN)?.maxArticles })
    }

    /**
     * Waiting, delivered and in an unsent edition, plus [moreWaiting] more waiting ones ("Article
     * more1"…), newest first. Returns the source and article ids by guid.
     */
    @Test
    @Config(fontScale = 2f)
    fun atLargeTextThePerSiteButtonsGetTheirOwnLine() {
        // Beside the words, they squeezed them to a few words a line.
        val (id, _) = sourceWithArticles()
        val vm = viewModels.add(SourceDetailViewModel(repo, id, flowOf(1)))
        compose.setContent { atClock { SourceDetailScreen(vm, onBack = {}) } }
        openSettings()
        compose.idleUntil { visible("from this site") }
        val words = compose.onNodeWithText("from this site", substring = true).fetchSemanticsNode().boundsInRoot
        val more = compose.onNodeWithContentDescription("More articles from this site").fetchSemanticsNode().boundsInRoot
        assertTrue("below the words", more.top >= words.bottom)
    }

    /** The page lists only a source's newest articles; a count beside the heading would read as an unread count. */
    @Test
    @Config(qualifiers = "w411dp-h1600dp")
    fun theHeadingSaysTheListIsTheNewestWithoutACount() {
        val (busy, _) = sourceWithArticles(moreWaiting = 37)
        show(busy)
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("Newest articles"))
        compose.onNode(hasText("Newest articles") and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)).assertExists()
        assertFalse(visible("· 30"))
    }

    private fun sourceWithArticles(moreWaiting: Int = 0): Pair<Long, Map<String, Long>> = runBlocking {
        val id = repo.addFeed("https://example.com/feed", "Example")
        val guids = listOf("waiting", "delivered", "unsent") + (1..moreWaiting).map { "more$it" }
        db.articles().insertNew(
            guids.mapIndexed { i, guid ->
                ArticleEntity(sourceId = id, guid = guid, url = "https://example.com/$guid", title = "Article $guid", discoveredAt = clock.instant().minus(Duration.ofHours(i + 1L)))
            },
        )
        val ids = db.articles().allForSource(id).associate { it.guid to it.id }
        db.articles().setDelivered(listOf(ids.getValue("delivered")))
        db.articles().setState(listOf(ids.getValue("unsent")), ArticleState.IN_EDITION)
        val edition = db.editions().insert(EditionEntity(title = "Thursday", status = EditionStatus.READY))
        db.editions().insertArticles(listOf(EditionArticleEntity(editionId = edition, articleId = ids.getValue("unsent"), position = 0, title = "Article unsent", sourceTitle = "Example", minutes = 1.0)))
        id to ids
    }

    private fun show(sourceId: Long): SourceDetailViewModel {
        val vm = viewModels.add(SourceDetailViewModel(repo, sourceId, flowOf(1)))
        compose.setContent { atClock { SourceDetailScreen(vm, onBack = {}) } }
        compose.idleUntil { visible("Article waiting") }
        return vm
    }

    private fun star(title: String) = compose.onNodeWithContentDescription("Put $title in your next edition")

    /** The row itself: its title and details, merged, and what a tap on it does. */
    private fun row(title: String) = compose.onNode(hasText(title) and hasClickAction())

    /** The mark, by what its next tap does, which is how TalkBack names it. */
    private fun markDone(title: String) = compose.onNodeWithContentDescription("Mark $title read")

    private fun skip(title: String) = compose.onNodeWithContentDescription("Skip $title")

    private fun markNotDone(title: String) = compose.onNodeWithContentDescription("Put $title back to waiting")

    private fun article(id: Long) = runBlocking { db.articles().byId(id)!! }

    private fun hasMark(label: String) = compose.onAllNodes(hasContentDescription(label)).fetchSemanticsNodes().isNotEmpty()

    private fun state(id: Long) = runBlocking { db.articles().byId(id)!!.state }

    private fun settle(condition: () -> Boolean) = compose.idleUntil { condition() }

    /** The row that opens the site's settings, as TalkBack reads it. */
    private fun settingsRow(summary: String) = compose.onNodeWithContentDescription("This site's settings: $summary")

    private fun hasSettingsRow(summary: String) = compose.onAllNodes(hasContentDescription("This site's settings: $summary")).fetchSemanticsNodes().isNotEmpty()

    private fun openSettings() {
        compose.idleUntil { compose.onAllNodes(hasContentDescription("This site's settings:", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(hasContentDescription("This site's settings:", substring = true)).performClick()
        compose.idleUntil { visible("This site's settings") }
    }

    @Test
    @Config(qualifiers = "w411dp-h1600dp")
    fun eachRowHasTheReadToggleAndTheStarExceptInAnUnsentEdition() {
        val (id, ids) = sourceWithArticles()
        show(id)

        star("Article waiting").assertIsOff()
        star("Article delivered").assertIsOff()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Not starred"))
        star("Article unsent").assertDoesNotExist()
        markDone("Article waiting").assertHasClickAction().assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Waiting"))
        markNotDone("Article delivered").assertHasClickAction().assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Sent"))

        // In an unsent edition, the mark still steps round; brought back, it's in that edition again.
        markDone("Article unsent").performClick()
        settle { state(ids.getValue("unsent")) == ArticleState.DELIVERED && hasMark("Skip Article unsent") }
        skip("Article unsent").performClick()
        settle { state(ids.getValue("unsent")) == ArticleState.SKIPPED && hasMark("Put Article unsent back to waiting") }
        markNotDone("Article unsent").assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Skipped")).performClick()
        settle { state(ids.getValue("unsent")) == ArticleState.IN_EDITION }

        star("Article delivered").performClick()
        settle { visible("In your next edition") }
        star("Article delivered").assertIsOn().assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Starred"))
        val delivered = runBlocking { db.articles().byId(ids.getValue("delivered"))!! }
        assertEquals("a star is a flag, not a state", ArticleState.DELIVERED, delivered.state)
        assertTrue(runBlocking { db.articles().buildCandidates() }.any { it.id == delivered.id })

        star("Article delivered").performClick()
        settle { runBlocking { db.articles().byId(ids.getValue("delivered"))!!.starredAt } == null }
    }

    /** Read rows are dimmed so what's still to come stands out; a star brings one back to full strength. */
    @Test
    fun readDeliveredAndExpiredRowsLookReadUnlessStarred() {
        fun article(state: ArticleState, starred: Boolean = false) =
            ArticleEntity(sourceId = 1, guid = "g", url = "https://example.com", title = "t", state = state, starredAt = if (starred) clock.instant() else null)
        assertEquals(
            listOf(false, false, true, true, true),
            listOf(ArticleState.NEW, ArticleState.IN_EDITION, ArticleState.SKIPPED, ArticleState.DELIVERED, ArticleState.EXPIRED).map { looksRead(article(it)) },
        )
        assertFalse("starred again, it's going out", looksRead(article(ArticleState.DELIVERED, starred = true)))
    }

    @Test
    @Config(qualifiers = "w411dp-h1600dp")
    fun tappingARowOpensTheOriginalAndChangesNothing() {
        val (id, ids) = sourceWithArticles()
        show(id)

        compose.onNodeWithText("Article waiting").performClick()

        val opened = shadowOf(ApplicationProvider.getApplicationContext<Application>()).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, opened.action)
        assertEquals("https://example.com/waiting", opened.dataString)
        assertEquals(ArticleState.NEW, state(ids.getValue("waiting")))
    }

    /** The status mark is a toggle: a second tap undoes the first, and the rows never move, so e-ink doesn't redraw the list. */
    @Test
    @Config(qualifiers = "w411dp-h1600dp")
    fun theReadToggleMarksAWaitingArticleReadAndATapBackBringsItBack() {
        val (id, ids) = sourceWithArticles()
        val waiting = ids.getValue("waiting")
        runBlocking { repo.setStarred(waiting, true) }
        show(id)
        val top = compose.onNodeWithText("Article waiting").fetchSemanticsNode().boundsInRoot.top

        markDone("Article waiting").performClick()

        settle { article(waiting).let { it.state == ArticleState.DELIVERED && it.ending == ArticleEnd.READ_HERE } }
        settle { visible("· Read") && hasMark("Skip Article waiting") }
        assertEquals("the row doesn't move", top, compose.onNodeWithText("Article waiting").fetchSemanticsNode().boundsInRoot.top)
        assertNull("done, it isn't going out again: the star goes", article(waiting).starredAt)
        assertFalse("further taps undo it, so no snackbar", visible("Undo"))

        skip("Article waiting").performClick()

        settle { article(waiting).let { it.state == ArticleState.SKIPPED && it.ending == ArticleEnd.SKIPPED } }
        settle { visible("· Skipped") && hasMark("Put Article waiting back to waiting") }

        markNotDone("Article waiting").performClick()

        settle { article(waiting).let { it.state == ArticleState.NEW && it.ending == null } }
        settle { hasMark("Mark Article waiting read") }
    }

    /**
     * Every skip by tap passes through ✓, so the second tap takes back what the first did: the
     * article, the copy of its link in another source, and what's remembered as sent are as a
     * skip from selection leaves them.
     */
    @Test
    @Config(qualifiers = "w411dp-h1600dp")
    fun skippedByWayOfDoneIsTheSameAsSkippedStraightOff() {
        val (id, ids) = sourceWithArticles(moreWaiting = 1)
        val (tapped, selected) = ids.getValue("waiting") to ids.getValue("more1")
        val copies = runBlocking {
            val other = repo.addFeed("https://other.example/feed", "Other")
            db.articles().insertNew(listOf("waiting", "more1").map { ArticleEntity(sourceId = other, guid = it, url = "https://example.com/$it", title = "Copy of $it", discoveredAt = clock.instant()) })
            db.articles().allForSource(other).associate { it.guid to it.id }
        }
        fun remembered() = runBlocking { db.articles().deliveredAmong(listOf("https://example.com/waiting", "https://example.com/more1")) }
        show(id)

        markDone("Article waiting").performClick()
        settle { state(tapped) == ArticleState.DELIVERED }
        assertEquals("done, its link is used up everywhere", ArticleState.DELIVERED to listOf("https://example.com/waiting"), state(copies.getValue("waiting")) to remembered())
        settle { hasMark("Skip Article waiting") }
        skip("Article waiting").performClick()
        settle { state(tapped) == ArticleState.SKIPPED }
        runBlocking { repo.skip(listOf(selected)) }

        fun comparable(articleId: Long) = article(articleId).copy(id = 0, guid = "", url = "", title = "", discoveredAt = Instant.EPOCH)
        assertEquals(comparable(selected), comparable(tapped))
        assertEquals(comparable(copies.getValue("more1")), comparable(copies.getValue("waiting")))
        assertEquals(ArticleState.NEW, state(copies.getValue("waiting")))
        assertEquals("neither link is remembered as sent", emptyList<String>(), remembered())
    }

    /**
     * What went to the e-reader was never skipped: a sent article's mark only goes between done
     * and not done. Done again it's sent again, with the day it went out, so a mis-tap can't turn
     * it into one that the next tap skips.
     */
    @Test
    @Config(qualifiers = "w411dp-h1600dp")
    fun aSentArticlesMarkOnlyGoesBetweenDoneAndNotDone() {
        val (id, ids) = sourceWithArticles()
        val sent = ids.getValue("delivered")
        runBlocking {
            val wentOut = clock.instant().minus(Duration.ofDays(1))
            val edition = db.editions().insert(EditionEntity(title = "Wednesday", status = EditionStatus.DELIVERED, deliveredAt = wentOut))
            db.editions().insertArticles(listOf(EditionArticleEntity(editionId = edition, articleId = sent, position = 0, title = "Article delivered", sourceTitle = "Example", minutes = 1.0)))
            db.articles().rememberDelivered(listOf(sent), wentOut)
        }
        show(id)
        settle { visible("Sent yesterday") }

        compose.onNodeWithContentDescription("Skip Article delivered").assertDoesNotExist()
        markNotDone("Article delivered").performClick()
        settle { state(sent) == ArticleState.NEW && hasMark("Mark Article delivered read") }

        markDone("Article delivered").performClick()
        settle { article(sent).ending == ArticleEnd.SENT && hasMark("Put Article delivered back to waiting") }
        compose.onNodeWithContentDescription("Skip Article delivered").assertDoesNotExist()
        settle { visible("Sent yesterday") }
    }

    /** The mark is narrow so titles line up, but a tap near it still lands on it rather than opening the article. */
    @Test
    @Config(qualifiers = "w411dp-h1600dp")
    fun aTapJustBesideTheMarkStillTogglesIt() {
        val (id, ids) = sourceWithArticles()
        show(id)
        val mark = markDone("Article waiting").fetchSemanticsNode().boundsInRoot
        val nudge = with(compose.density) { 10.dp.toPx() }

        compose.onRoot().performTouchInput { click(androidx.compose.ui.geometry.Offset(mark.right + nudge, mark.center.y)) }

        settle { state(ids.getValue("waiting")) == ArticleState.DELIVERED }
        assertNull(shadowOf(ApplicationProvider.getApplicationContext<Application>()).nextStartedActivity)
    }

    /** "Unread" on a sent article: back with the waiting ones, not ahead of them like a star. */
    @Test
    @Config(qualifiers = "w411dp-h1600dp")
    fun aSentArticleMarkedNotDoneWaitsAgain() {
        val (id, ids) = sourceWithArticles()
        val delivered = ids.getValue("delivered")
        show(id)

        markNotDone("Article delivered").performClick()

        settle { state(delivered) == ArticleState.NEW }
        assertNull("not starred: it waits its turn", runBlocking { db.articles().byId(delivered)!!.starredAt })
        assertTrue(runBlocking { db.articles().buildCandidates() }.any { it.id == delivered })
        settle { hasMark("Mark Article delivered read") }
    }

    /**
     * The bar counts only what an action would change: an article already delivered can't be
     * marked read. One Undo brings back the whole batch, and the rows
     * never move, so e-ink doesn't redraw the list.
     */
    @Test
    @Config(qualifiers = "w411dp-h1600dp")
    fun holdingARowSelectsItAndMarkingSeveralReadCanBeUndoneTogether() {
        val (id, ids) = sourceWithArticles(moreWaiting = 1)
        show(id)
        val top = compose.onNodeWithText("Article delivered").fetchSemanticsNode().boundsInRoot.top

        row("Article waiting").performTouchInput { longClick() }
        settle { visible("1 selected") }
        compose.onNodeWithText("1 selected").assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        assertEquals("entering selection moves nothing", top, compose.onNodeWithText("Article delivered").fetchSemanticsNode().boundsInRoot.top)
        row("Article waiting").assertIsOn()
        row("Article more1").assertIsOff().performClick()
        row("Article delivered").performClick()
        row("Article unsent").performClick()
        settle { visible("4 selected") }
        assertNull("tapping selects instead of opening", shadowOf(ApplicationProvider.getApplicationContext<Application>()).nextStartedActivity)

        assertEquals(
            "side by side at normal size",
            compose.onNodeWithContentDescription("Put 3 articles in your next edition").fetchSemanticsNode().boundsInRoot.top,
            compose.onNodeWithText("Skip 3").fetchSemanticsNode().boundsInRoot.top,
        )
        compose.onNodeWithText("Skip 3").assertIsEnabled().performClick()

        settle { visible("Skipped 3") }
        assertFalse("done selecting", visible("selected"))
        assertEquals(ArticleState.SKIPPED, state(ids.getValue("waiting")))
        assertEquals(ArticleState.SKIPPED, state(ids.getValue("more1")))
        assertEquals(ArticleState.DELIVERED, state(ids.getValue("delivered")))
        assertEquals(ArticleState.SKIPPED, state(ids.getValue("unsent")))
        assertEquals("rows stay put", top, compose.onNodeWithText("Article delivered").fetchSemanticsNode().boundsInRoot.top)

        compose.onNodeWithText("Undo").performClick()

        settle {
            state(ids.getValue("waiting")) == ArticleState.NEW && state(ids.getValue("more1")) == ArticleState.NEW &&
                state(ids.getValue("unsent")) == ArticleState.IN_EDITION
        }
    }

    @Test
    @Config(qualifiers = "w411dp-h1600dp")
    fun selectStarsSeveralAtOnceAndUndoTakesThemAllOut() {
        val (id, ids) = sourceWithArticles()
        show(id)

        compose.onNodeWithText("Select").performClick()
        settle { visible("0 selected") }
        compose.onNodeWithText("Tap articles to choose them.").assertExists()
        row("Article waiting").performClick()
        row("Article delivered").performClick()
        compose.onNodeWithContentDescription("Put 2 articles in your next edition").performClick()

        settle { visible("2 in your next edition") }
        assertTrue(runBlocking { db.articles().byId(ids.getValue("waiting"))!!.starredAt } != null)
        assertTrue(runBlocking { db.articles().byId(ids.getValue("delivered"))!!.starredAt } != null)

        compose.onNodeWithText("Undo").performClick()

        settle { runBlocking { db.articles().buildCandidates() }.none { it.starredAt != null } }
    }

    @Test
    @Config(qualifiers = "w411dp-h1600dp")
    fun backAndCloseLeaveSelectionWithoutChangingAnything() {
        val (id, ids) = sourceWithArticles()
        val vm = viewModels.add(SourceDetailViewModel(repo, id, flowOf(1)))
        var back: OnBackPressedDispatcher? = null
        var left = false
        compose.setContent {
            back = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
            atClock { SourceDetailScreen(vm, onBack = { left = true }) }
        }
        compose.idleUntil { visible("Article waiting") }

        row("Article waiting").performTouchInput { longClick() }
        settle { visible("1 selected") }
        back!!.onBackPressed()
        settle { !visible("selected") }
        compose.onNodeWithText("Select").performClick()
        row("Article waiting").performClick()
        settle { visible("1 selected") }
        compose.onNodeWithContentDescription("Stop selecting").performClick()
        settle { !visible("selected") }

        assertFalse("back left selection, not the screen", left)
        assertEquals(ArticleState.NEW, state(ids.getValue("waiting")))
        compose.onNodeWithText("Select").performClick()
        settle { visible("0 selected") }
        row("Article waiting").assertIsOff()
    }

    @Test
    @Config(qualifiers = "w411dp-h1600dp")
    fun theSelectionSurvivesTheScreenBeingRecreated() {
        val (id, _) = sourceWithArticles(moreWaiting = 1)
        val vm = viewModels.add(SourceDetailViewModel(repo, id, flowOf(1)))
        val restoration = StateRestorationTester(compose)
        restoration.setContent { atClock { SourceDetailScreen(vm, onBack = {}) } }
        compose.idleUntil { visible("Article waiting") }
        row("Article waiting").performTouchInput { longClick() }
        row("Article more1").performClick()
        settle { visible("2 selected") }

        restoration.emulateSavedInstanceStateRestore()

        settle { visible("2 selected") }
        row("Article waiting").assertIsOn()
        row("Article more1").assertIsOn()
        row("Article delivered").assertIsOff()
        compose.onNodeWithText("Skip 2").assertExists()
    }

    /** The counts follow the articles as they are now, not as they were when selected. */
    @Test
    @Config(qualifiers = "w411dp-h1600dp")
    fun aSelectedArticleThatGoesIntoAnEditionMeanwhileIsStillMarkedRead() {
        val (id, ids) = sourceWithArticles(moreWaiting = 1)
        show(id)
        row("Article waiting").performTouchInput { longClick() }
        row("Article more1").performClick()
        settle { visible("Skip 2") }

        runBlocking { db.articles().setState(listOf(ids.getValue("more1")), ArticleState.IN_EDITION) }

        compose.onNodeWithText("Skip 2").performClick()
        settle { visible("Skipped 2") }
        assertEquals(ArticleState.SKIPPED, state(ids.getValue("more1")))
    }

    @Test
    @Config(qualifiers = "w411dp-h1600dp")
    fun whileAnEditionIsBeingMadeMarkAsReadAndUnstarringWaitAndSaySo() {
        val (id, ids) = sourceWithArticles()
        runBlocking {
            repo.setStarred(ids.getValue("delivered"), true)
            db.editions().insert(EditionEntity(title = "Being made", createdAt = clock.instant()))
        }
        show(id)

        settle { visible(BUILDING_NOTE) }
        markDone("Article waiting").performClick()
        settle { visible(HELD_NOTICE) }
        assertEquals("held, and the tap doesn't open the article instead", ArticleState.NEW, state(ids.getValue("waiting")))
        assertNull(shadowOf(ApplicationProvider.getApplicationContext<Application>()).nextStartedActivity)
        star("Article delivered").assertIsNotEnabled()
        row("Article waiting").performTouchInput { longClick() }
        row("Article delivered").performClick()
        settle { visible("2 selected") }
        compose.onNodeWithText("Skip 1").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Put 1 article in your next edition").assertIsEnabled()
        compose.onNodeWithContentDescription("Stop selecting").performClick()
        star("Article waiting").assertIsEnabled().performClick()
        compose.idleUntil { runBlocking { db.articles().byId(ids.getValue("waiting"))!!.starredAt } != null }
    }

    /** A build that starts between the tap and the write holds the whole batch, and says so. */
    @Test
    @Config(qualifiers = "w411dp-h1600dp")
    fun aBatchCaughtByABuildStartingChangesNothingAndSaysWhy() {
        val (id, ids) = sourceWithArticles()
        val vm = show(id)
        runBlocking { db.editions().insert(EditionEntity(title = "Being made", createdAt = clock.instant())) }

        vm.skip(listOf(ids.getValue("waiting")))

        settle { visible("Your edition is being made, so nothing was changed") }
        assertEquals(ArticleState.NEW, state(ids.getValue("waiting")))
    }

    /**
     * At the end of a scrolled list, neither the bar appearing nor it going away after an action
     * may move the rows: on e-ink that would redraw the whole list.
     */
    @Test
    @Config(qualifiers = "w411dp-h800dp")
    fun atTheEndOfTheListSelectingAndActingMoveNoRows() {
        val (id, ids) = sourceWithArticles(moreWaiting = 8)
        show(id)
        compose.onNode(hasScrollAction()).performScrollToIndex(11)
        compose.waitForIdle()
        fun top() = compose.onNodeWithText("Article more5").fetchSemanticsNode().boundsInRoot.top
        val before = top()

        row("Article more5").performTouchInput { longClick() }
        row("Article more6").performClick()
        settle { visible("Skip 2") }
        assertEquals("the bar lies over the list", before, top())

        compose.onNodeWithText("Skip 2").performClick()
        settle { visible("Skipped 2") && !visible("selected") }
        assertEquals("the bar going doesn't scroll the list", before, top())
        assertEquals(ArticleState.SKIPPED, state(ids.getValue("more5")))
    }

    @Test
    @Config(qualifiers = "w411dp-h1600dp")
    fun takingSeveralOutOfTheNextEditionIsOneUndoAndWaitsForABuild() {
        val (id, ids) = sourceWithArticles()
        val starred = runBlocking {
            repo.setStarred(ids.getValue("waiting"), true)
            repo.setStarred(ids.getValue("delivered"), true)
            db.articles().byIds(ids.values).associate { it.id to it.starredAt }
        }
        show(id)
        compose.onNodeWithText("Select").performClick()
        row("Article waiting").performClick()
        row("Article delivered").performClick()
        val takeOut = compose.onNodeWithContentDescription("Take 2 articles out of your next edition")
        takeOut.assertIsEnabled()

        val build = runBlocking { db.editions().insert(EditionEntity(title = "Being made", createdAt = clock.instant())) }
        settle { visible(BUILDING_NOTE) }
        takeOut.assertIsNotEnabled()
        runBlocking { db.editions().update(db.editions().byId(build)!!.copy(status = EditionStatus.FAILED)) }
        settle { !visible(BUILDING_NOTE) }

        takeOut.assertIsEnabled().performClick()
        settle { visible("2 taken out of your next edition") }
        assertTrue(runBlocking { db.articles().byIds(ids.values) }.all { it.starredAt == null })

        compose.onNodeWithText("Undo").performClick()
        settle { runBlocking { db.articles().byIds(ids.values) }.associate { it.id to it.starredAt } == starred }
    }

    /** An Undo that comes too late, once a build holds the change, says so instead of failing quietly. */
    @Test
    @Config(qualifiers = "w411dp-h1600dp")
    fun anUndoThatABuildHoldsBackSaysSo() {
        val (id, ids) = sourceWithArticles()
        show(id)
        compose.onNodeWithText("Select").performClick()
        row("Article waiting").performClick()
        row("Article delivered").performClick()
        compose.onNodeWithContentDescription("Put 2 articles in your next edition").performClick()
        settle { visible("2 in your next edition") }

        runBlocking { db.editions().insert(EditionEntity(title = "Being made", createdAt = clock.instant())) }
        compose.onNodeWithText("Undo").performClick()

        settle { visible("2 articles couldn't be changed back") }
        assertTrue("still starred, as the build may have them", runBlocking { db.articles().byIds(ids.values) }.count { it.starredAt != null } == 2)
    }

    /** At 200% the two labelled actions stack at full width rather than squeezing their words. */
    @Test
    // Native graphics: the default fake text measurement would make any label fit.
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "w360dp-h1600dp", fontScale = 2f)
    fun atLargeFontSizesTheBarsButtonsStack() {
        val (id, _) = sourceWithArticles()
        show(id)
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("Article waiting") and hasClickAction())
        row("Article waiting").performTouchInput { longClick() }
        row("Article delivered").performClick()
        settle { visible("Skip 1") }

        val star = compose.onNodeWithContentDescription("Put 2 articles in your next edition").fetchSemanticsNode().boundsInRoot
        val mark = compose.onNodeWithText("Skip 1").fetchSemanticsNode().boundsInRoot
        assertTrue("stacked", mark.top >= star.bottom)
        assertEquals("full width", star.width, mark.width, 1f)
    }

    /** Selecting while an Undo is showing mustn't put the bar's buttons under the snackbar. */
    @Test
    @Config(qualifiers = "w411dp-h1600dp")
    fun theSnackbarSitsAboveTheSelectionBar() {
        val (id, ids) = sourceWithArticles(moreWaiting = 1)
        show(id)
        row("Article waiting").performTouchInput { longClick() }
        compose.onNodeWithText("Skip 1").performClick()
        settle { visible("Undo") }

        row("Article more1").performTouchInput { longClick() }
        settle { visible("Skip 1") }

        val undo = compose.onNodeWithText("Undo").fetchSemanticsNode().boundsInRoot
        val mark = compose.onNodeWithText("Skip 1").fetchSemanticsNode().boundsInRoot
        assertTrue("snackbar above the bar", undo.bottom <= mark.top)
        compose.onNodeWithText("Skip 1").performClick()
        settle { state(ids.getValue("more1")) == ArticleState.SKIPPED }
    }

    @Test
    @Config(qualifiers = "w411dp-h1600dp")
    fun anUndoOfferEndsWithTheScreenAndMarkingTheSameArticleAgainOffersItAgain() {
        val (id, ids) = sourceWithArticles()
        val vm = viewModels.add(SourceDetailViewModel(repo, id, flowOf(1)))
        var shown by mutableStateOf(true)
        compose.setContent { atClock { if (shown) SourceDetailScreen(vm, onBack = {}) } }
        compose.idleUntil { visible("Article waiting") }

        row("Article waiting").performTouchInput { longClick() }
        compose.onNodeWithText("Skip 1").performClick()
        settle { visible("Undo") }
        shown = false
        settle { vm.undoOffer.value == null }

        shown = true
        compose.waitForIdle()
        assertFalse("no stale Undo when coming back", visible("Undo"))
        runBlocking { repo.undoSkip(MarkedRead(ids.getValue("waiting"), null)) }
        settle { state(ids.getValue("waiting")) == ArticleState.NEW }
        row("Article waiting").performTouchInput { longClick() }
        // The action counts what the list shows as waiting, which can trail the database.
        settle { visible("Skip 1") }
        compose.onNodeWithText("Skip 1").performClick()
        settle { visible("Undo") }
    }

    @Test
    @Config(qualifiers = "w411dp-h1600dp")
    fun articlesAreDatedByWhenTheyWerePublished() {
        val id = runBlocking { repo.addFeed("https://example.com/feed", "Example") }
        runBlocking {
            db.articles().insertNew(
                listOf(ArticleEntity(sourceId = id, guid = "old", url = "https://example.com/old", title = "An old essay", published = Instant.parse("2023-03-03T12:00:00Z"), discoveredAt = clock.instant())),
            )
        }
        val vm = viewModels.add(SourceDetailViewModel(repo, id, flowOf(1)))
        compose.setContent { atClock { SourceDetailScreen(vm, onBack = {}) } }
        compose.idleUntil { visible("An old essay") }
        assertTrue(visible("Mar 3, 2023"))
    }

    @Test
    fun aDateFromTheFutureIsAFeedsMistakeAndRowsGoByTheDateShown() = runBlocking {
        val id = repo.addFeed("https://example.com/feed", "Example")
        val now = clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MILLIS)
        db.articles().insertNew(
            listOf(
                // Fetched together; one feed lists them oldest first.
                ArticleEntity(sourceId = id, guid = "a", url = "https://example.com/a", title = "Older", published = now.minus(Duration.ofDays(9)), discoveredAt = now),
                ArticleEntity(sourceId = id, guid = "b", url = "https://example.com/b", title = "Newer", published = now.minus(Duration.ofDays(2)), discoveredAt = now),
                ArticleEntity(sourceId = id, guid = "c", url = "https://example.com/c", title = "Scheduled", published = Instant.parse("2099-12-31T00:00:00Z"), discoveredAt = now.minus(Duration.ofDays(1))),
            ),
        )
        assertEquals(listOf("Scheduled", "Newer", "Older"), repo.observeRecentArticles(id).first().map { it.title })
        assertEquals(now.minus(Duration.ofDays(1)), repo.observeRecentArticles(id).first().single { it.title == "Scheduled" }.shownDate)
    }

    @Test
    fun failuresAreOnlyCalledOutOnceTheyOutlastTheDay() {
        val now = Instant.parse("2026-09-29T10:00:00Z")
        val utc = ZoneOffset.UTC
        assertNull(failingLine(Instant.parse("2026-09-29T01:00:00Z"), Locale.US, now, utc))
        assertEquals("Failing since yesterday", failingLine(Instant.parse("2026-09-28T23:00:00Z"), Locale.US, now, utc))
        assertEquals("Failing for 3 days, since Sep 26", failingLine(Instant.parse("2026-09-26T08:00:00Z"), Locale.US, now, utc))
        val evening = Instant.parse("2026-09-29T18:02:00Z")
        val later = Instant.parse("2026-09-29T20:00:00Z")
        assertEquals("Last checked today at 6:02 PM", lastCheckedLine(evening, Locale.US, is24Hour = false, now = later, zone = utc)?.replace('\u202f', ' '))
        assertEquals("the phone's 24-hour setting wins", "Last checked today at 18:02", lastCheckedLine(evening, Locale.US, is24Hour = true, now = later, zone = utc))
        assertEquals("Last checked Sep 27", lastCheckedLine(Instant.parse("2026-09-27T06:02:00Z"), Locale.US, is24Hour = false, now = now, zone = utc))

        // The year shows once the date is in another year than "now", whatever year it really is.
        assertEquals("Failing for 4 days, since Dec 30, 2026", failingLine(Instant.parse("2026-12-30T08:00:00Z"), Locale.US, Instant.parse("2027-01-03T10:00:00Z"), utc))
    }

    /**
     * The paid-posts switch shows before any paid post arrives, so it can be set ahead; once one
     * has, it says so, and how many it left out.
     */
    @Test
    @Config(qualifiers = "w411dp-h1600dp")
    fun aSourceWithPaidPostsCanSkipTheOnesWithNothingFree() {
        val (id, ids) = sourceWithArticles()
        show(id)
        openSettings()
        compose.idleUntil { visible("Skip posts with nothing free") }
        assertTrue(visible("Leaves out posts for subscribers"))

        runBlocking { repo.markPaidOnly(ids.getValue("delivered"), skip = false) }
        compose.idleUntil { visible("Some of its posts are for subscribers") }
        compose.onNodeWithText("Skip posts with nothing free").performClick()
        compose.idleUntil { runBlocking { db.sources().publication(id, PublicationEntity.OWN)?.skipPaidPosts == true } }
        compose.idleUntil { compose.onAllNodes(hasContentDescription(". Skips posts with nothing free", substring = true)).fetchSemanticsNodes().isNotEmpty() }

        runBlocking { repo.markPaidOnly(ids.getValue("waiting"), skip = true) }
        compose.idleUntil { visible("1 post skipped so far") }
        compose.idleUntil { visible("Skipped: nothing free") }
        assertEquals(ArticleState.EXPIRED, state(ids.getValue("waiting")))
    }
}

package com.app.newspaperss.ui

import com.app.newspaperss.testutil.TestDataStores
import androidx.compose.ui.test.hasText
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.app.newspaperss.core.feed.FeedFinder
import com.app.newspaperss.data.AppDatabase
import com.app.newspaperss.data.ArticleEntity
import com.app.newspaperss.data.FeedChoice
import com.app.newspaperss.data.PublicationEntity
import com.app.newspaperss.data.SourceRepository
import com.app.newspaperss.settings.SettingsStore
import com.app.newspaperss.testutil.FakeHttp
import com.app.newspaperss.testutil.TestApp
import com.app.newspaperss.testutil.ViewModels
import com.app.newspaperss.testutil.closeAfter
import com.app.newspaperss.testutil.idleUntil
import com.app.newspaperss.ui.sources.NotInPaperScreen
import com.app.newspaperss.ui.sources.accountProblem
import com.app.newspaperss.data.SourceEntity
import com.app.newspaperss.data.SourceKind
import com.app.newspaperss.data.insertNew
import com.app.newspaperss.settings.FeedsFrom
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasContentDescription
import java.time.ZoneOffset
import java.util.Locale
import com.app.newspaperss.ui.sources.LeftOutScreen
import com.app.newspaperss.ui.sources.SourceDetailScreen
import com.app.newspaperss.ui.sources.SourceDetailViewModel
import com.app.newspaperss.ui.sources.SourcesScreen
import com.app.newspaperss.ui.sources.SourcesViewModel
import com.app.newspaperss.ui.sources.cantFetchLine
import com.app.newspaperss.ui.sources.feedNote
import com.app.newspaperss.ui.sources.ttrssFeedSettings
import com.app.newspaperss.data.sameFeed
import com.app.newspaperss.core.extract.ContentMode
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.time.Duration
import java.time.Instant

/** A tt-rss account's feeds: on Sources under their categories in the server setup, each with a page of its own. */
@RunWith(AndroidJUnit4::class)
@Config(application = TestApp::class)
class TtrssFeedsTest {
    @get:Rule(order = 0) val closeDb = closeAfter { db.close() }
    @get:Rule(order = 1) val tmp = TemporaryFolder()
    @get:Rule(order = 2) val compose = createComposeRule()
    @get:Rule(order = 3) val stores = TestDataStores()
    @get:Rule(order = 4) val viewModels = ViewModels()

    private val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java)
        .allowMainThreadQueries().build()
    private val repo = SourceRepository(db)

    private fun visible(text: String) = compose.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()

    /**
     * An account listed by tt-rss: feeds in two categories, one left out, two uncategorized (one
     * with no category at all, one in tt-rss's own Uncategorized).
     */
    private fun account(): Long = runBlocking {
        val account = repo.addTtrss("https://rss.example/api/")
        fun listed(key: String, title: String, url: String, category: String?) =
            PublicationEntity(account, key, title = title, feedUrl = url, category = category, listed = true)
        db.sources().savePublication(listed("7", "Quarterly Review", "https://quarterly.example/feed", "Essays"))
        db.sources().savePublication(listed("8", "Morning Wire", "https://wire.example/rss", "News").copy(maxArticles = 2))
        db.sources().savePublication(listed("9", "The Bay Dispatch", "https://bay.example/rss", "News").copy(skipPaidPosts = true))
        db.sources().savePublication(listed("42", "Press Office", "https://press.example/feed", "News").copy(leftOut = true))
        db.sources().savePublication(listed("50", "Garden Log", "https://garden.example/rss", " "))
        db.sources().savePublication(listed("51", "A Friend's Journal", "https://friend.example/rss", "Uncategorized"))
        db.sources().setFeedsListed(account, Instant.now())
        db.articles().insertNew(
            listOf("7" to "Quarterly Review", "8" to "Morning Wire").flatMap { (feed, title) ->
                (1..2).map { ArticleEntity(sourceId = account, guid = "ttrss:$feed$it", url = "https://news.example/$feed/$it", title = "$title story $it", originId = feed, originTitle = title) }
            },
        )
        account
    }

    private val settings by lazy { SettingsStore(stores.preferences("settings")) }

    private fun sources(from: FeedsFrom): SourcesViewModel {
        runBlocking { settings.update { it.copy(feedsFrom = from) } }
        return SourcesViewModel(repo, FeedFinder(FakeHttp()), settings = settings) {}
    }

    /** The last category's heading is pinned while its feeds scroll by, but not over the groups after it. */
    @Config(qualifiers = "w320dp-h360dp")
    @Test
    fun theLastCategorysHeadingDoesNotCoverTheGroupsAfterIt() {
        account()
        runBlocking { repo.addList(com.app.newspaperss.core.lists.CuratedLists.all.first()) }
        val vm = sources(FeedsFrom.SERVER)
        compose.setContent { SourcesScreen(vm) }
        compose.idleUntil { visible("Quarterly Review") }

        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Left out"))
        compose.waitForIdle()
        compose.onNode(isHeading("Uncategorized, 2 feeds")).assertIsNotDisplayed()
        compose.onNodeWithText("Not in your paper").assertIsDisplayed()
    }

    @Test
    fun aFoldedCategoryHidesItsFeedsAndStaysFolded() {
        account()
        val vm = sources(FeedsFrom.SERVER)
        compose.setContent { SourcesScreen(vm) }
        compose.idleUntil { visible("The Bay Dispatch") }

        compose.onNode(isHeading("News, 2 feeds")).assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Expanded")).performClick()
        compose.idleUntil { !visible("The Bay Dispatch") }
        assertFalse(visible("Morning Wire"))
        assertTrue("the others stay open", visible("Quarterly Review") && visible("Garden Log"))
        compose.onNode(isHeading("News, 2 feeds")).assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Collapsed"))
        assertEquals("kept for next time", setOf("News"), runBlocking { settings.current().foldedCategories })

        compose.onNode(isHeading("Uncategorized, 2 feeds")).performClick()
        compose.idleUntil { !visible("Garden Log") }
        assertEquals("Uncategorized is folded by its own key", setOf("News", ""), runBlocking { settings.current().foldedCategories })

        compose.onNode(isHeading("News, 2 feeds")).performClick()
        compose.idleUntil { visible("The Bay Dispatch") && visible("Morning Wire") }
        assertEquals(setOf(""), runBlocking { settings.current().foldedCategories })
    }

    private fun isHeading(description: String) =
        SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading) and hasContentDescription(description)

    // Tall enough for the whole list, so every row is composed.
    @Config(qualifiers = "w411dp-h1400dp")
    @Test
    fun withAServerTheFeedsAreListedOpenUnderTheirCategories() {
        val account = account()
        runBlocking {
            repo.addFeed("http://www.wire.example/rss/", "The Wire, on the phone")
            repo.addList(com.app.newspaperss.core.lists.CuratedLists.all.first())
        }
        val vm = sources(FeedsFrom.SERVER)
        var feed: Pair<Long, String>? = null
        var leftOut = false
        compose.setContent {
            SourcesScreen(vm, onOpenFeed = { id, key -> feed = id to key }, onOpenLeftOut = { leftOut = true })
        }
        compose.idleUntil { visible("Quarterly Review") }

        assertEquals(
            "A to Z, Uncategorized last, holding the feeds with no category too",
            listOf("Essays" to listOf("Quarterly Review"), "News" to listOf("The Bay Dispatch", "Morning Wire"), null to listOf("A Friend's Journal", "Garden Log")),
            vm.screen.value!!.server!!.categories.map { c -> c.name to c.feeds.map { it.title } },
        )
        compose.onNode(isHeading("News, 2 feeds")).assertExists()
        compose.onNode(isHeading("Uncategorized, 2 feeds")).assertExists()
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading) and hasText("Still on this phone")).assertExists()
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading) and hasText("Curated lists")).assertExists()
        assertTrue("its own settings, and nothing about the phone feed with its address", visible("At most 2") && visible("Skips posts with nothing free"))
        assertFalse(visible("Also"))
        assertFalse("a left-out feed is counted, not listed", visible("Press Office"))
        assertFalse("nothing splits tt-rss from the phone", visible("From your tt-rss") || visible("On this phone"))
        assertFalse("with nothing wrong, nothing about the account", visible("Your tt-rss") || visible("Settings"))

        fun top(text: String) = compose.onNode(hasText(text)).fetchSemanticsNode().boundsInRoot.top
        val order = listOf("Your reading list", "Still on this phone", "The Wire, on the phone", "Essays", "Uncategorized", "Curated lists", "Not in your paper", "Left out")
        assertEquals("the reading list, the phone's feeds to move, the server's, curated lists, then what's not in the paper", order, order.sortedBy(::top))

        compose.onNodeWithText("Quarterly Review").performClick()
        assertEquals(account to "7", feed)
        compose.onNodeWithText("Left out").performClick()
        assertTrue(leftOut)
    }

    @Test
    fun aProblemWithTheAccountIsABannerThatGoesWhenItsPutRight() {
        val account = account()
        runBlocking {
            db.sources().recordSuccess(account, Instant.now(), null, null, SourceRepository.TTRSS_TITLE)
            db.sources().recordFailure(account, Instant.now(), "Couldn't reach tt-rss.")
        }
        val vm = sources(FeedsFrom.SERVER)
        var settingsOpened = false
        compose.setContent { SourcesScreen(vm, onOpenAccount = { settingsOpened = true }) }
        // The banner draws at once; the list once the folded categories have been read.
        compose.idleUntil { visible("⚠ Couldn't reach tt-rss.") && visible("Quarterly Review") }
        assertTrue("it says what's listed is from before", visible("Showing what it last listed."))
        compose.onNodeWithContentDescription("Your tt-rss settings").performClick()
        assertTrue(settingsOpened)

        runBlocking { db.sources().recordSuccess(account, Instant.now(), null, null, SourceRepository.TTRSS_TITLE) }
        compose.idleUntil { !visible("Couldn't reach") }
        assertFalse(visible("Settings"))

        runBlocking { db.sources().setPaused(account, true) }
        compose.idleUntil { visible("Your tt-rss is left out of your paper") }
        runBlocking { db.sources().setServerNote(account, "Couldn't mark articles read") }
        runBlocking { db.sources().setPaused(account, false) }
        compose.idleUntil { visible("⚠ Couldn't mark articles read") }
    }

    @Test
    fun thePhoneSetupShowsNothingOfTtrss() {
        account()
        runBlocking { repo.addFeed("https://phone.example/feed", "A phone feed") }
        val vm = sources(FeedsFrom.PHONE)
        compose.setContent { SourcesScreen(vm) }
        compose.idleUntil { visible("A phone feed") }
        assertNull(vm.screen.value!!.server)
        assertEquals(listOf("A phone feed"), vm.screen.value!!.rows.map { it.source.title })
        assertFalse(visible("tt-rss"))
        assertFalse(visible("on this phone"))
    }

    /**
     * With one category chosen, the account's other feeds are counted in a row of their own,
     * from the list drawn for that category only.
     */
    @Config(qualifiers = "w411dp-h1400dp")
    @Test
    fun feedsOutsideTheChosenCategoryAreNotInYourPaper() {
        val account = account()
        runBlocking {
            db.sources().setTtrssCategory(account, 3, "News")
            listOf(Triple("20", "Field Station", "Science"), Triple("21", "Deep Time", "Science"), Triple("22", "Someone's Blog", null)).forEach { (key, title, category) ->
                db.sources().savePublication(PublicationEntity(account, key, title = title, category = category, outsideCategory = true))
            }
            db.sources().setFeedsListed(account, Instant.now())
        }
        val vm = sources(FeedsFrom.SERVER)
        var notIn: Long? = null
        compose.setContent { SourcesScreen(vm, onOpenNotInPaper = { notIn = it }) }
        compose.idleUntil { visible("Not in your paper") }

        assertTrue(visible("Outside News") && visible("3 feeds"))
        compose.onNodeWithText("Outside News").performClick()
        assertEquals(account, notIn)

        // Until the next list, the feeds known are the old category's: none are shown as in the paper.
        runBlocking { db.sources().setTtrssCategory(account, 4, "Science") }
        compose.idleUntil { visible("Your feeds in Science show here after the next check.") }
        assertFalse(visible("Quarterly Review"))
        assertFalse(visible("Outside News"))
        assertTrue("a left-out feed can still be brought back", visible("Left out") && visible("1 feed"))
    }

    @Test
    fun notInYourPaperListsTheOtherCategoriesAndPointsToSettings() {
        val account = account()
        runBlocking {
            db.sources().setTtrssCategory(account, 3, "News")
            db.sources().savePublication(PublicationEntity(account, "20", title = "Field Station", category = "Science", outsideCategory = true))
            db.sources().savePublication(PublicationEntity(account, "21", title = "Deep Time", category = "Science", outsideCategory = true, leftOut = true))
            db.sources().setFeedsListed(account, Instant.now())
        }
        val vm = viewModels.add(SourceDetailViewModel(repo, account, flowOf(1)))
        var opened = false
        compose.setContent { NotInPaperScreen(vm, onBack = {}, onOpenAccount = { opened = true }) }
        // The list and the hint come from separate queries.
        compose.idleUntil { visible("2 feeds: Deep Time (left out), Field Station") && visible("Your paper takes articles from News only") }
        compose.onNodeWithText("Change Articles from in Settings").performClick()
        assertTrue(opened)
    }

    @Test
    fun theAccountsProblemIsSaidInWords() {
        val now = Instant.parse("2026-10-03T09:00:00Z")
        val account = SourceEntity(kind = SourceKind.TTRSS, url = "https://rss.example/api/", title = SourceRepository.TTRSS_TITLE, lastFetchedAt = now)
        fun problem(source: SourceEntity) = accountProblem(source, Locale.US, is24Hour = false, now = now, zone = ZoneOffset.UTC)
        assertNull(problem(account))
        val down = problem(account.copy(lastError = "Couldn't reach tt-rss.", failingSince = Instant.parse("2026-10-03T06:10:00Z")))!!
        assertTrue(down, down.startsWith("⚠ Couldn't reach tt-rss. Since 6:10") && down.endsWith("Showing what it last listed."))
        assertTrue(problem(account.copy(lastError = "Couldn't reach tt-rss.", failingSince = Instant.parse("2026-09-30T06:10:00Z")))!!.contains("Since Sep 30."))
        assertTrue("left out says so rather than the error", problem(account.copy(paused = true, lastError = "Couldn't reach tt-rss."))!!.startsWith("Your tt-rss is left out of your paper"))
        assertEquals("⚠ Couldn't mark articles read", problem(account.copy(serverNote = "Couldn't mark articles read")))
    }

    @Test
    fun aFeedsPageHasItsOwnSettingsAndArticles() {
        val account = account()
        val vm = viewModels.add(SourceDetailViewModel(repo, account, flowOf(1), key = "7"))
        compose.setContent { SourceDetailScreen(vm, onBack = {}) }
        compose.idleUntil { visible("Quarterly Review story 1") }

        assertTrue(visible("quarterly.example"))
        assertEquals("only this feed's articles", setOf("7"), vm.detail.value!!.articles.map { it.originId }.toSet())
        // Its menu opens the feed; leaving it is the account's, in Settings.
        compose.onNodeWithContentDescription("More options").performClick()
        assertTrue(visible("Open feed"))
        assertFalse(visible("Remove source"))
        compose.onNodeWithText("Open feed").performClick()
        openSettings()
        assertFalse("no Pause or Remove: those are the account's", visible("Pause"))
        // The path tapped through on Sources, at the foot of its settings.
        assertTrue(visible("In your tt-rss · category Essays"))

        compose.onNodeWithContentDescription("More articles from this site").performClick()
        compose.idleUntil { runBlocking { db.sources().publication(account, "7")!!.maxArticles } == 2 }

        compose.onNodeWithText("Article text").performClick()
        compose.onNodeWithText("Always fetch the full page").performClick()
        compose.idleUntil { runBlocking { db.sources().publication(account, "7")!!.chosenMode } == ContentMode.PAGE }
        compose.idleUntil { visible("Full page") }

        compose.onNodeWithText("Leave out of my paper").performClick()
        compose.idleUntil { visible("its waiting articles go") }
        compose.onNodeWithText("Leave out").performClick()
        compose.idleUntil { visible("Left out of your paper") }
        val left = runBlocking { db.sources().publication(account, "7")!! }
        assertTrue(left.leftOut)
        assertEquals("its settings stay for when it comes back", 2, left.maxArticles)
        // Left out, the sheet closes and the page has no settings row: Bring back is all it would hold.
        compose.idleUntil { !visible("Article text") }
        assertFalse(hasSettingsRow())

        compose.onNodeWithText("Bring back").performClick()
        compose.idleUntil { runBlocking { db.sources().publication(account, "7")!!.leftOut } == false }
        compose.idleUntil { hasSettingsRow() }
        compose.onNodeWithContentDescription("This site's settings: At most 2 articles an edition. Full page (your choice)").assertExists()
    }

    /** The row, as TalkBack reads it, whatever it says after its title. */
    private fun hasSettingsRow() = compose.onAllNodes(hasContentDescription("This site's settings", substring = true)).fetchSemanticsNodes().isNotEmpty()

    /** Every row on a feed's page is from that feed, so the rows don't repeat its name; the account's page mixes feeds, so its rows keep them. */
    @Test
    fun onlyAFeedsOwnPageDropsTheFeedsNameFromItsRows() {
        val account = account()
        var page by mutableStateOf(viewModels.add(SourceDetailViewModel(repo, account, flowOf(1), key = "7")))
        compose.setContent { key(page) { SourceDetailScreen(page, onBack = {}) } }
        compose.idleUntil { visible("Quarterly Review story 1") }
        assertFalse(visible("Quarterly Review ·"))

        page = viewModels.add(SourceDetailViewModel(repo, account, flowOf(1)))
        compose.idleUntil { visible("Morning Wire story 1") }
        assertTrue(visible("Morning Wire ·"))
    }

    private fun openSettings() {
        compose.onNode(hasContentDescription("This site's settings:", substring = true)).performClick()
        compose.idleUntil { visible("This site's settings") }
    }

    /** Skipping paid posts is each feed's own: its page has the switch, the account's page doesn't. */
    @Test
    fun aFeedSkipsPaidPostsOnItsOwn() {
        val account = account()
        runBlocking { repo.markPaidOnly(db.articles().allForSource(account).first { it.originId == "7" }.id, skip = false) }
        val vm = viewModels.add(SourceDetailViewModel(repo, account, flowOf(1), key = "7"))
        compose.setContent { SourceDetailScreen(vm, onBack = {}) }
        compose.idleUntil { hasSettingsRow() }
        openSettings()
        compose.idleUntil { visible("Skip posts with nothing free") }

        compose.onNodeWithText("Skip posts with nothing free").performClick()
        compose.idleUntil { runBlocking { db.sources().publication(account, "7")!!.skipPaidPosts } }
        assertFalse(runBlocking { db.sources().publication(account, "8")!!.skipPaidPosts })
    }

    /** The account's own page has no posts of its own, so nothing to skip, though its feeds' pages offer it ahead. */
    @Test
    fun theAccountsPageHasNoPaidPostsSwitch() {
        val account = account()
        val vm = viewModels.add(SourceDetailViewModel(repo, account, flowOf(1)))
        compose.setContent { SourceDetailScreen(vm, onBack = {}) }
        val row = hasContentDescription("This account's settings", substring = true)
        compose.idleUntil { compose.onAllNodes(row).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(row).performClick()
        compose.idleUntil { visible("Leave out of my paper") }
        assertFalse(visible("Skip posts with nothing free"))
    }

    /**
     * A left-out feed's page has no settings at all, its paid posts' included: one button brings
     * it back, and then they're there again.
     */
    @Test
    fun aLeftOutFeedHasOnlyBringBack() {
        val account = account()
        runBlocking { repo.setSkipPaidPosts(account, "42", true) }
        val vm = viewModels.add(SourceDetailViewModel(repo, account, flowOf(1), key = "42"))
        compose.setContent { SourceDetailScreen(vm, onBack = {}) }
        compose.idleUntil { visible("Left out of your paper") }
        assertFalse(hasSettingsRow())

        compose.onNodeWithText("Bring back").performClick()

        compose.idleUntil { runBlocking { db.sources().publication(account, "42")!!.leftOut } == false }
        compose.idleUntil { hasSettingsRow() }
        compose.onNodeWithContentDescription("This site's settings: 1 article an edition, more if there's room. Skips posts with nothing free").assertExists()
        assertFalse(visible("Bring back"))
    }

    @Test
    fun theLeftOutListOpensEachFeed() {
        val account = account()
        val vm = sources(FeedsFrom.SERVER)
        var opened: Pair<Long, String>? = null
        compose.setContent { LeftOutScreen(vm, onBack = {}, onOpenSource = {}, onOpenFeed = { id, key -> opened = id to key }) }
        compose.idleUntil { visible("Press Office") }

        assertFalse(visible("Quarterly Review"))
        compose.onNodeWithText("Press Office").performClick()
        assertEquals(account to "42", opened)

        runBlocking { repo.remove(db.sources().byId(account)!!) }
        compose.idleUntil { visible("Nothing is left out of your paper.") }
    }

    /** With both kinds left out, each group has its heading: a feed can be on the phone and in tt-rss under one title. */
    @Test
    fun theLeftOutPageTellsThePhonesFromTheAccounts() {
        account()
        val wire = runBlocking { repo.addFeed("http://www.wire.example/rss/", "Press Office").also { repo.setLeftOut(it, true) } }
        val vm = sources(FeedsFrom.SERVER)
        compose.setContent { LeftOutScreen(vm, onBack = {}, onOpenSource = {}, onOpenFeed = { _, _ -> }) }
        fun heading(text: String) = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading) and hasText(text)).fetchSemanticsNodes().size
        compose.idleUntil { heading("On this phone") == 1 && heading("In your tt-rss") == 1 }
        assertEquals(2, compose.onAllNodes(hasText("Press Office")).fetchSemanticsNodes().size)

        runBlocking { repo.setLeftOut(wire, false) }
        compose.idleUntil { heading("On this phone") == 0 }
        assertEquals("one kind needs no heading", 0, heading("In your tt-rss"))
        assertTrue(visible("These stay in your tt-rss."))
    }

    /**
     * A phone feed or curated list left out leaves Sources' own lists for the Left out page, in
     * either setup, and its row there opens its page, where Bring back is.
     */
    @Config(qualifiers = "w411dp-h1400dp")
    @Test
    fun aPhoneSourceLeftOutMovesToTheLeftOutPage() {
        val (wire, list) = runBlocking {
            val wire = repo.addFeed("http://www.wire.example/rss/", "The Wire")
            repo.addFeed("http://www.kept.example/rss/", "Kept Weekly")
            val list = repo.addList(com.app.newspaperss.core.lists.CuratedLists.all.first())
            repo.setLeftOut(wire, true)
            wire to list
        }
        val vm = sources(FeedsFrom.PHONE)
        var page by mutableStateOf("sources")
        var opened: Long? = null
        compose.setContent {
            if (page == "sources") SourcesScreen(vm, onOpenLeftOut = { page = "left-out" })
            else LeftOutScreen(vm, onBack = { page = "sources" }, onOpenSource = { opened = it }, onOpenFeed = { _, _ -> })
        }
        compose.idleUntil { visible("Kept Weekly") }
        assertFalse("left out, so not among what's in the paper", visible("The Wire"))
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading) and hasText("Not in your paper")).assertExists()
        assertTrue(visible("1 feed"))

        runBlocking { repo.setLeftOut(list, true) }
        compose.idleUntil { visible("2 sources") }
        compose.onNodeWithText("Left out").performClick()
        compose.idleUntil { visible("The Wire") && visible("Curated list") }
        assertFalse(visible("Kept Weekly"))
        compose.onNodeWithText("The Wire").performClick()
        assertEquals(wire, opened)

        runBlocking { repo.setLeftOut(wire, false); repo.setLeftOut(list, false) }
        compose.idleUntil { visible("Nothing is left out of your paper.") }
        page = "sources"
        compose.idleUntil { visible("The Wire") && visible("Kept Weekly") }
        assertFalse(visible("Not in your paper"))
    }

    /** The banner names the feeds tt-rss can't fetch, so they're found under folded categories too. */
    @Test
    fun theFeedsTtrssCantFetchAreNamed() {
        assertNull(cantFetchLine(emptyList()))
        assertEquals("⚠ tt-rss couldn't fetch one of your feeds last time it tried: Aeon. If this stays, check its address in tt-rss.", cantFetchLine(listOf("Aeon")))
        assertEquals(
            "⚠ tt-rss couldn't fetch 2 of your feeds last time it tried: Aeon and Wired. If this stays, check their addresses in tt-rss.",
            cantFetchLine(listOf("Aeon", "Wired")),
        )
        assertEquals(
            "⚠ tt-rss couldn't fetch 5 of your feeds last time it tried: A, B, C and 2 more. If this stays, check their addresses in tt-rss.",
            cantFetchLine(listOf("A", "B", "C", "D", "E")),
        )
    }

    @Test
    fun aFeedsLineSaysOnlyWhatsWorthSaying() {
        fun feed(publication: PublicationEntity?) = FeedChoice("7", "Q", inPaper = true, publication)
        assertNull(feedNote(now = Instant.EPOCH, feed = feed(null)))
        assertNull(feedNote(now = Instant.EPOCH, feed = feed(PublicationEntity(1, "7", title = "Q", listed = true))))
        assertEquals(
            "Feed's text · At most 1 · Skips posts with nothing free",
            feedNote(now = Instant.EPOCH, feed = feed(PublicationEntity(1, "7", chosenMode = ContentMode.FEED, maxArticles = 1, skipPaidPosts = true))),
        )
        assertEquals("Full page", feedNote(now = Instant.EPOCH, feed = feed(PublicationEntity(1, "7", chosenMode = ContentMode.PAGE))))
        // A feed tt-rss can't fetch says so first; waiting for a first fetch that failed is the same news.
        assertEquals(
            "tt-rss couldn't fetch it last time · Full page",
            feedNote(now = Instant.EPOCH, feed = feed(PublicationEntity(1, "7", chosenMode = ContentMode.PAGE, awaitingFirstFetch = true, serverError = "HTTP Code: 404"))),
        )
        // Quiet: from three weeks, in weeks, then months; not over a reason tt-rss already gives.
        val now = Instant.parse("2026-10-16T12:00:00Z")
        fun posted(daysAgo: Long, serverError: String? = null) =
            feedNote(feed(PublicationEntity(1, "7", newestPostAt = now.minus(Duration.ofDays(daysAgo)), serverError = serverError)), now)
        assertNull(posted(20))
        assertEquals("Nothing new in 3 weeks", posted(21))
        assertEquals("Nothing new in 8 weeks", posted(59))
        assertEquals("Nothing new in 2 months", posted(60))
        assertEquals("tt-rss couldn't fetch it last time", posted(90, serverError = "HTTP Code: 404"))
        // Nothing seen since the app started watching it, four weeks ago.
        assertEquals("Nothing new in 4 weeks", feedNote(feed(PublicationEntity(1, "7", watchedSince = now.minus(Duration.ofDays(28)))), now))
        // A post seen counts, however recent the watching.
        assertNull(feedNote(feed(PublicationEntity(1, "7", newestPostAt = now.minus(Duration.ofDays(2)), watchedSince = now.minus(Duration.ofDays(60)))), now))
        // A feed tt-rss hasn't fetched yet has its own line. Once a listing of the account's feeds a day
        // or more after the app first saw it still says so, it has never been tried: a failure would show.
        val waiting = PublicationEntity(1, "7", awaitingFirstFetch = true, watchedSince = now.minus(Duration.ofDays(28)))
        assertEquals("Never fetched by tt-rss", feedNote(feed(waiting), now, listedAt = now.minus(Duration.ofHours(3))))
        assertEquals("not listed since: tt-rss may have fetched it since", "Not fetched by tt-rss yet", feedNote(feed(waiting), now, listedAt = waiting.watchedSince))
        assertEquals("Not fetched by tt-rss yet", feedNote(feed(waiting), now, listedAt = null))
        assertEquals("Not fetched by tt-rss yet", feedNote(feed(PublicationEntity(1, "7", awaitingFirstFetch = true)), now, listedAt = now))
        // tt-rss's own page for the feed's settings, from the account's API address.
        assertEquals("https://rss.example.org/tt-rss/prefs.php?tab=feeds&method=editfeed&methodparam=7", ttrssFeedSettings("https://rss.example.org/tt-rss/api/", "7"))
        assertEquals("https://rss.example.org/prefs.php?tab=feeds&method=editfeed&methodparam=7", ttrssFeedSettings("https://rss.example.org/api", "7"))
        assertNull("not the API's usual address: no guess", ttrssFeedSettings("https://rss.example.org/tt-rss/", "7"))
        assertNull("not a feed id", ttrssFeedSettings("https://rss.example.org/tt-rss/api/", "7&tab=users"))
        assertTrue(sameFeed("https://www.Example.com/feed/", "http://example.com/feed"))
        assertFalse(sameFeed("https://example.com/feed", "https://example.com/rss"))
    }
}

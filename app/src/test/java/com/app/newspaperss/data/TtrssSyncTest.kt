package com.app.newspaperss.data

import com.app.newspaperss.core.episodes.EpisodeKind
import com.app.newspaperss.testutil.TestDataStores
import kotlinx.coroutines.flow.first
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.app.newspaperss.testutil.DbRule
import com.app.newspaperss.testutil.FakeHttp
import com.app.newspaperss.testutil.FakeTtrss
import com.app.newspaperss.testutil.TestApp
import com.app.newspaperss.testutil.rss
import com.app.newspaperss.testutil.testCipher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import com.app.newspaperss.core.ttrss.TtrssCategory
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

@RunWith(AndroidJUnit4::class)
@Config(application = TestApp::class)
class TtrssSyncTest {
    @get:Rule val tmp = TemporaryFolder()
    @get:Rule val stores = TestDataStores()
    @get:Rule val dbRule = DbRule()
    private val db = dbRule.db
    private val http = FakeHttp()
    private val server = FakeTtrss(http)
    private val now = Instant.parse("2026-09-29T06:00:00Z")
    private val accountData by lazy { stores.preferences("ttrss") }
    private val accounts by lazy { TtrssAccountStore(accountData, testCipher()) }
    private val sources by lazy { SourceRepository(db, Clock.fixed(now, ZoneOffset.UTC)) }
    private val ttrss by lazy { TtrssRepository(db, http, accounts, sources) }
    private val sync by lazy { FeedSync(db, http, Clock.fixed(now, ZoneOffset.UTC), Duration.ofDays(7), accounts) }

    private suspend fun connect(): SourceEntity {
        assertNull(ttrss.connect("rss.example.com/tt-rss", "reader", "secret"))
        return db.sources().ofKind(SourceKind.TTRSS).single()
    }

    @Test
    fun connectingChecksTheLoginAndAddsOneSource() = runTest {
        val source = connect()
        assertEquals(server.apiUrl, source.url)
        assertEquals(SourceRepository.TTRSS_TITLE, source.title)
        assertEquals(StoredAccount.Ready(TtrssAccount(server.apiUrl, "reader", "secret")), accounts.load())
        assertEquals("the feed list read, and the login closed again", listOf("login", "getFeeds", "logout"), server.ops)
    }

    @Test
    fun aRefusalSoonAfterAnotherSaysTtrssMayBeMakingThemWait() = runTest {
        var at = now
        val clock = object : Clock() {
            override fun getZone() = ZoneOffset.UTC
            override fun withZone(zone: java.time.ZoneId?) = this
            override fun instant() = at
        }
        server.lockoutClock = clock
        val ttrss = TtrssRepository(db, http, accounts, sources, clock)
        val wrong = "tt-rss didn't accept that username and password."
        assertEquals(wrong, ttrss.connect("rss.example.com/tt-rss", "reader", "wrong"))

        at += Duration.ofSeconds(4)
        assertEquals("the right password, turned away", TtrssRepository.REFUSED_SOON_AFTER, ttrss.connect("rss.example.com/tt-rss", "Reader", "secret"))
        at += Duration.ofSeconds(1)
        assertEquals("another account on the same server isn't held up", wrong, ttrss.connect("rss.example.com/tt-rss", "someone-else", "secret"))
        at += Duration.ofSeconds(6)
        assertNull(ttrss.connect("rss.example.com/tt-rss", "reader", "secret"))

        at += Duration.ofSeconds(60)
        assertEquals("a wrong password a minute later is just that", wrong, ttrss.connect("rss.example.com/tt-rss", "reader", "wrong"))
    }

    @Test
    fun aRejectedLoginSavesNothingAndSaysWhy() = runTest {
        assertEquals("tt-rss didn't accept that username and password.", ttrss.connect("rss.example.com/tt-rss", "reader", "wrong"))
        server.apiEnabled = false
        assertTrue(ttrss.connect("rss.example.com/tt-rss", "reader", "secret")!!.startsWith("Enable the API in tt-rss preferences"))
        http.unreachable += server.apiUrl
        assertEquals(
            "Couldn't reach rss.example.com/tt-rss. Check the address and your connection.",
            ttrss.connect("rss.example.com/tt-rss", "reader", "secret"),
        )
        http.unreachable.clear()
        http.timingOut += server.apiUrl
        assertEquals("rss.example.com/tt-rss took too long to answer. Try again in a moment.", ttrss.connect("rss.example.com/tt-rss", "reader", "secret"))
        assertEquals(StoredAccount.None, accounts.load())
        assertTrue(db.sources().all().isEmpty())
    }

    @Test
    fun connectingAnotherAccountReplacesTheFirst() = runTest {
        val first = connect()
        db.articles().insertNew(listOf(ArticleEntity(sourceId = first.id, guid = "ttrss:1", url = "https://news.example/1", title = "Old")))
        FakeTtrss(http, apiUrl = "https://other.example/api/")
        assertNull(ttrss.connect("https://other.example", "reader", "secret"))
        assertEquals(listOf("https://other.example/api/"), db.sources().all().map { it.url })
        assertEquals("https://other.example/api/", (accounts.load() as StoredAccount.Ready).account.apiUrl)
    }

    @Test
    fun anotherUserOnTheSameServerStartsWithNoneOfTheFirstUsersArticles() = runTest {
        // Feed ids are each user's own: the reader's articles would go in under the partner's feeds.
        val first = connect()
        server.add(10, "The reader's", feedId = 1, feedTitle = "A Blog")
        sync.syncAll()
        db.articles().setStarred(db.articles().allForSource(first.id).single().id, true, now)

        server.user = "partner"
        assertNull(ttrss.connect("rss.example.com/tt-rss", "partner", "secret"))

        val second = db.sources().ofKind(SourceKind.TTRSS).single()
        assertTrue(db.articles().allForSource(second.id).isEmpty())
        assertEquals(0, db.articles().observeStarredWaiting().first())
    }

    @Test
    fun aSyncUnderWayWhenAnotherUserSignsInAddsNoneOfTheFirstUsersArticles() = runTest {
        connect()
        server.add(10, "The reader's", feedId = 1, feedTitle = "A Blog")
        // The partner signs in on the same server once the reader's articles have been read.
        server.afterUnreadHeadlines = {
            server.afterUnreadHeadlines = null
            server.user = "partner"
            kotlinx.coroutines.runBlocking { assertNull(ttrss.connect("rss.example.com/tt-rss", "partner", "secret")) }
        }
        sync.syncAll()

        val second = db.sources().ofKind(SourceKind.TTRSS).single()
        assertEquals("partner", (accounts.load() as StoredAccount.Ready).account.user)
        assertTrue(db.articles().allForSource(second.id).isEmpty())
    }

    @Test
    fun unreadArticlesArriveOnceWithTheirPublication() = runTest {
        val source = connect()
        server.add(12345, "Rates rise", feedId = 111, feedTitle = "Example News")
        server.add(12346, "A long walk", feedId = 7, feedTitle = "A Blog")

        assertEquals(SyncResult(newArticles = 2, failedSources = 0, sources = 1), sync.syncAll())
        assertEquals("still unread on the server, but already known", 0, sync.syncAll().newArticles)
        assertEquals(2, db.articles().allForSource(source.id).size)

        val article = db.articles().allForSource(source.id).single { it.guid == "ttrss:12345" }
        assertEquals("Rates rise", article.title)
        assertEquals("https://news.example/12345", article.url)
        assertEquals("<p>Text of Rates rise.</p>", article.feedHtml)
        assertEquals("111", article.originId)
        assertEquals("Example News", article.originTitle)
        assertEquals(Instant.ofEpochSecond(1_759_125_600L), article.published)
        assertNull("a blank author is no author", article.author)
        assertNull(db.sources().byId(source.id)!!.lastError)
        assertEquals(SourceRepository.TTRSS_TITLE, db.sources().byId(source.id)!!.title)
        assertEquals("each sync logs out again", server.ops.count { it == "login" }, server.ops.count { it == "logout" })
    }

    @Test
    fun aHostileFeedInTtrssCantMakeARowTooBigToReadBack() = runTest {
        val source = connect()
        val huge = "語".repeat(1_000_000)
        server.feeds[7] = FakeTtrss.Feed(huge, "https://hostile.example/feed")
        server.add(1, huge, feedId = 7, feedTitle = huge)

        sync.syncAll()

        val article = db.articles().allForSource(source.id).single()
        assertEquals(RowLimits.MAX_TITLE, article.title.length)
        assertEquals(RowLimits.MAX_TITLE, article.originTitle!!.length)
        assertEquals(listOf(RowLimits.MAX_TITLE), sources.observeFeeds(source.id).first().map { it.title.length })
    }

    @Test
    fun aQuietFeedIsntCrowdedOutByABusyOne() = runTest {
        val source = connect()
        server.add(1, "A monthly essay", feedId = 7, feedTitle = "Quarterly Review")
        (2L..301L).forEach { server.add(it, "Headline $it", feedId = 111, feedTitle = "Busy News") }

        sync.syncAll()

        val articles = db.articles().allForSource(source.id)
        assertTrue(articles.any { it.title == "A monthly essay" })
        assertEquals(
            "the busy feed's newest few",
            (297L..301L).map { "ttrss:$it" }.toSet(),
            articles.filter { it.originId == "111" }.map { it.guid }.toSet(),
        )
    }

    @Test
    fun aLeftOutFeedIsntFetchedAndStaysListedByName() = runTest {
        val source = connect()
        server.add(1, "An essay", feedId = 7, feedTitle = "Quarterly Review")
        server.add(2, "A press release", feedId = 42, feedTitle = "Press Office")
        sync.syncAll()
        val press = sources.observeFeeds(source.id).first().single { it.originId == "42" }
        sources.setFeedInPaper(source.id, press, inPaper = false)
        server.add(3, "Another press release", feedId = 42, feedTitle = "Press Office")

        sync.syncAll()

        assertTrue(db.articles().allForSource(source.id).none { it.title == "Another press release" })
        assertEquals("nothing left waiting in vain", ArticleState.EXPIRED, db.articles().allForSource(source.id).single { it.title == "A press release" }.state)
        assertEquals(
            listOf(Triple("42", "Press Office", false), Triple("7", "Quarterly Review", true)),
            sources.observeFeeds(source.id).first().map { Triple(it.originId, it.title, it.inPaper) },
        )
    }

    /** tt-rss's own list names every feed, read ones too, with its address and category; once a day is enough. */
    @Test
    fun theAccountsFeedListNamesEveryFeedOnceADayOrForANewFeed() = runTest {
        server.categories[2] = "Essays"
        server.feeds[7] = FakeTtrss.Feed("Quarterly Review", "https://quarterly.example/feed", 2)
        server.feeds[9] = FakeTtrss.Feed("Quiet Blog", "https://quiet.example/rss", 2)
        server.add(1, "An essay", feedId = 7, feedTitle = "Quarterly Review", categoryId = 2)
        val source = connect()

        sync.syncAll()

        val feeds = sources.observeFeeds(source.id).first()
        assertEquals(listOf("Quarterly Review", "Quiet Blog"), feeds.map { it.title })
        val quiet = feeds.single { it.title == "Quiet Blog" }.publication!!
        assertEquals("https://quiet.example/rss" to "Essays", quiet.feedUrl to quiet.category)

        server.feeds.remove(9)
        sync.syncAll()
        assertEquals("not asked again the same day", listOf("Quarterly Review", "Quiet Blog"), sources.observeFeeds(source.id).first().map { it.title })

        // A feed subscribed since, sending articles, has the list asked for again at once.
        server.feeds[11] = FakeTtrss.Feed("Subscribed Today", "https://today.example/feed", 0)
        server.add(2, "First post", feedId = 11, feedTitle = "Subscribed Today")
        sync.syncAll()
        assertEquals("unsubscribed in tt-rss", listOf("Quarterly Review", "Subscribed Today"), sources.observeFeeds(source.id).first().map { it.title })
    }

    /** A feed's site comes with its articles, for its page on Sources; a feed with none has its address only. */
    @Test
    fun aFeedsSiteIsLearnedFromItsArticles() = runTest {
        server.feeds[7] = FakeTtrss.Feed("Quarterly Review", "https://quarterly.example/feed", 0)
        server.feeds[9] = FakeTtrss.Feed("Quiet Blog", "https://quiet.example/rss", 0)
        server.add(1, "An essay", feedId = 7, feedTitle = "Quarterly Review", siteUrl = "https://quarterly.example/")
        val source = connect()

        sync.syncAll()

        val feeds = sources.observeFeeds(source.id).first().associate { it.title to it.publication!! }
        assertEquals("https://quarterly.example/", feeds.getValue("Quarterly Review").siteUrl)
        assertNull(feeds.getValue("Quiet Blog").siteUrl)
    }

    /** tt-rss fetches its feeds itself: one it can't is said so, until it's fetched again. */
    @Test
    fun aFeedTtrssCantFetchSaysSoUntilItsArticlesComeAgain() = runTest {
        server.feeds[7] = FakeTtrss.Feed("Moved Magazine", "https://moved.example/feed")
        server.feeds[8] = FakeTtrss.Feed("Working Blog", "https://working.example/rss")
        server.fetchErrors[7] = "HTTP Code: 404"
        server.add(1, "A post", feedId = 8, feedTitle = "Working Blog")
        val source = connect()

        sync.syncAll()

        assertEquals("HTTP Code: 404", db.sources().publication(source.id, "7")!!.serverError)
        assertNull(db.sources().publication(source.id, "8")!!.serverError)

        // Its address fixed in tt-rss, it sends articles again: the same day, before the next full list.
        server.fetchErrors.remove(7)
        server.add(2, "Back again", feedId = 7, feedTitle = "Moved Magazine")
        sync.syncAll()
        assertNull(db.sources().publication(source.id, "7")!!.serverError)

        // Unsubscribed in tt-rss with its error standing: the next day's list drops the feed, and the error with it.
        server.fetchErrors[8] = "HTTP Code: 410"
        sync.syncAll()
        assertEquals("HTTP Code: 410", db.sources().publication(source.id, "8")!!.serverError)
        server.feeds.remove(8)
        server.unread.removeAll { it.feedId == 8 }
        FeedSync(db, http, Clock.fixed(now.plus(Duration.ofDays(1)), ZoneOffset.UTC), Duration.ofDays(7), accounts).syncAll()
        assertNull(db.sources().publication(source.id, "8")!!.serverError)
    }

    /** A feed subscribed after the day's list is listed at once, with its category, not left Uncategorized till tomorrow. */
    @Test
    fun aFeedSubscribedSinceTheDaysListGetsItsCategoryAtTheNextSync() = runTest {
        server.categories[2] = "Essays"
        server.feeds[7] = FakeTtrss.Feed("Quarterly Review", "https://quarterly.example/feed", 2)
        server.add(1, "First", feedId = 7, feedTitle = "Quarterly Review", categoryId = 2)
        val source = connect()
        sync.syncAll()

        // The same day: subscribed in tt-rss, into a category, and posting.
        server.feeds[9] = FakeTtrss.Feed("Slow Essays", "https://slow.example/feed", 2)
        server.add(2, "Second", feedId = 9, feedTitle = "Slow Essays", categoryId = 2)
        sync.syncAll()

        assertEquals("Essays", db.sources().publication(source.id, "9")?.category)
        assertEquals(listOf("Essays" to "Quarterly Review", "Essays" to "Slow Essays"), sources.observeFeeds(source.id).first().map { it.publication?.category to it.title })
    }

    @Test
    fun anotherCategoryListsItsOwnFeedsAtTheNextSync() = runTest {
        server.categories[2] = "Essays"
        server.feeds[7] = FakeTtrss.Feed("Quarterly Review", "https://quarterly.example/feed", 2)
        server.feeds[8] = FakeTtrss.Feed("Daily News", "https://news.example/feed", 0)
        val source = connect()
        sync.syncAll()
        assertEquals(2, sources.observeFeeds(source.id).first().size)

        db.sources().setTtrssCategory(source.id, 2, "Essays")
        sync.syncAll()

        assertEquals(listOf("Quarterly Review"), sources.observeFeeds(source.id).first().map { it.title })
    }

    /**
     * With a category chosen, the rest of the account's feeds are listed as outside it, for
     * "Not in your paper"; a subcategory's feeds are in the chosen one, not outside it, and
     * tt-rss's Uncategorized is no category whatever it's called.
     */
    /** Left out before the paper was narrowed to another category: its list is its only way back, so it stays on it. */
    @Test
    fun aLeftOutFeedOutsideTheChosenCategoryStaysOnTheLeftOutList() = runTest {
        server.categories[2] = "Essays"
        server.categories[3] = "News"
        server.feeds[7] = FakeTtrss.Feed("Quarterly Review", "https://quarterly.example/feed", 2)
        server.feeds[8] = FakeTtrss.Feed("Daily News", "https://news.example/feed", 3)
        val source = connect()
        sync.syncAll()
        val news = sources.observeFeeds(source.id).first().single { it.title == "Daily News" }
        sources.setFeedInPaper(source.id, news, inPaper = false)

        db.sources().setTtrssCategory(source.id, 2, "Essays")
        sync.syncAll()

        assertEquals(
            listOf("Daily News" to false, "Quarterly Review" to true),
            sources.observeFeeds(source.id).first().map { it.title to it.inPaper },
        )

        // Unsubscribed in tt-rss: nothing is left to bring back.
        server.feeds.remove(8)
        db.sources().setTtrssCategory(source.id, 2, "Essays")
        sync.syncAll()
        assertEquals(listOf("Quarterly Review"), sources.observeFeeds(source.id).first().map { it.title })
    }

    @Test
    fun feedsOutsideTheChosenCategoryAreListedApart() = runTest {
        server.categories[2] = "Essays"
        server.categories[3] = "News"
        server.categories[5] = "Long reads"
        // Uncategorized under the server's own language: still no category here.
        server.categories[0] = "Sans catégorie"
        server.subcategories[5] = 2
        server.feeds[7] = FakeTtrss.Feed("Quarterly Review", "https://quarterly.example/feed", 2)
        server.feeds[10] = FakeTtrss.Feed("Slow Essays", "https://slow.example/feed", 5)
        server.feeds[8] = FakeTtrss.Feed("Daily News", "https://news.example/feed", 3)
        server.feeds[9] = FakeTtrss.Feed("Someone's Blog", "https://blog.example/rss", 0)
        val source = connect()
        db.sources().setTtrssCategory(source.id, 2, "Essays")

        sync.syncAll()

        assertEquals(listOf("Quarterly Review", "Slow Essays"), sources.observeFeeds(source.id).first().map { it.title })
        assertEquals(
            setOf("Daily News" to "News", "Someone's Blog" to null),
            sources.observeOutsideCategory(source.id).first().map { it.title to it.category }.toSet(),
        )

        db.sources().setTtrssCategory(source.id, null, null)
        assertEquals("the old list isn't read against the new choice", emptyList<PublicationEntity>(), sources.observeOutsideCategory(source.id).first())
        sync.syncAll()
        assertEquals(4, sources.observeFeeds(source.id).first().size)
        assertTrue(db.sources().allPublications().none { it.outsideCategory })
    }

    /** The list is extra: a sync that got its articles has succeeded even if the list fails, and tries it again next time. */
    @Test
    fun aFeedListThatFailsDoesntFailTheSync() = runTest {
        server.add(1, "An essay", feedId = 7, feedTitle = "Quarterly Review")
        server.failFeedList = true
        val source = connect()

        sync.syncAll()

        val synced = db.sources().byId(source.id)!!
        assertNull(synced.lastError)
        assertNull(synced.feedsListedAt)
        assertEquals(1, db.articles().allForSource(source.id).size)
        server.failFeedList = false
        sync.syncAll()
        assertNotNull(db.sources().byId(source.id)!!.feedsListedAt)
    }

    @Test
    fun theFeedListShowsRecentFeedsUnderTheirLatestName() = runTest {
        val source = connect()
        fun article(guid: String, feed: String, title: String, daysAgo: Long) =
            ArticleEntity(sourceId = source.id, guid = guid, url = "https://news.example/$guid", title = guid, originId = feed, originTitle = title, discoveredAt = now.minus(Duration.ofDays(daysAgo)))
        db.articles().insertNew(listOf(article("a", "1", "Zeit Online", 10), article("b", "1", "Die Zeit", 2), article("c", "2", "Unsubscribed long ago", 60)))
        assertEquals(listOf(FeedChoice("1", "Die Zeit", inPaper = true)), sources.observeFeeds(source.id).first())
    }

    @Test
    fun feedChoicesStayForTheSameUserAndGoForAnother() = runTest {
        // Feed ids belong to each tt-rss user; another user on the same server has their own.
        val source = connect()
        sources.setFeedInPaper(source.id, FeedChoice("42", "Press Office", inPaper = true), inPaper = false)

        assertNull(ttrss.connect("rss.example.com/tt-rss", "reader", "secret"))
        assertEquals(listOf("42"), leftOutKeys())

        db.sources().savePublication(PublicationEntity(source.id, "42", com.app.newspaperss.core.extract.ContentMode.PAGE))
        server.user = "partner"
        assertNull(ttrss.connect("rss.example.com/tt-rss", "partner", "secret"))
        assertTrue(leftOutKeys().isEmpty())
        assertTrue("what was learned about feed 42 was about another user's feed", db.sources().allPublications().isEmpty())
    }

    @Test
    fun feedChoicesStayForTheSameUserSigningInAfterThePhoneLostThePasswordsKey() = runTest {
        val source = connect()
        sources.setFeedInPaper(source.id, FeedChoice("42", "Press Office", inPaper = true), inPaper = false)
        val lostKey = TtrssAccountStore(accountData, AesGcmCipher { javax.crypto.spec.SecretKeySpec(ByteArray(32) { 7 }, "AES") })
        assertEquals(StoredAccount.Locked, lostKey.load())

        assertNull(TtrssRepository(db, http, lostKey, sources).connect("rss.example.com/tt-rss", "reader", "secret"))

        assertEquals(listOf("42"), leftOutKeys())
    }

    @Test
    fun oneFeedTtrssCantServeDoesntCostTheOthers() = runTest {
        val source = connect()
        server.add(1, "Fine", feedId = 7, feedTitle = "A Blog")
        server.add(2, "Broken", feedId = 8, feedTitle = "Bad Feed")
        server.brokenFeed = 8

        sync.syncAll()

        assertEquals(listOf("Fine"), db.articles().allForSource(source.id).map { it.title })
        assertNull(db.sources().byId(source.id)!!.lastError)
    }

    @Test
    fun aCategorysSubcategoryFeedsArriveButNotAFeedSharingItsId() = runTest {
        val source = connect()
        server.categories[1] = "Ideas"
        server.categories[3] = "Essays"
        server.subcategories[3] = 1
        server.add(1, "In Ideas", feedId = 20, feedTitle = "Ideas Feed", categoryId = 1)
        server.add(2, "In Essays", feedId = 50, feedTitle = "Essays Feed", categoryId = 3)
        // Feed ids and category ids are separate sequences: this feed shares the subcategory's id.
        server.add(3, "Unrelated", feedId = 3, feedTitle = "Elsewhere", categoryId = 0)
        ttrss.chooseCategory(source.id, TtrssCategory(1, "Ideas"))

        sync.syncAll()

        assertEquals(setOf("In Ideas", "In Essays"), db.articles().allForSource(source.id).map { it.title }.toSet())
    }

    @Test
    fun problemsShowOnTheSourceAndClearOnSuccess() = runTest {
        val source = connect()
        server.password = "changed"
        sync.syncAll()
        assertEquals("tt-rss didn't accept that username and password.", db.sources().byId(source.id)!!.lastError)

        server.password = "secret"
        server.failWith = 502
        sync.syncAll()
        assertEquals("The tt-rss server answered with error 502.", db.sources().byId(source.id)!!.lastError)

        server.failWith = null
        http.unreachable += server.apiUrl
        sync.syncAll()
        assertEquals("Couldn't reach tt-rss.", db.sources().byId(source.id)!!.lastError)

        // A slow home server isn't a connection problem, and shouldn't send the reader to check one.
        http.unreachable.clear()
        http.timingOut += server.apiUrl
        sync.syncAll()
        assertEquals("tt-rss took too long to answer. It'll be tried again at the next sync.", db.sources().byId(source.id)!!.lastError)

        http.timingOut.clear()
        sync.syncAll()
        assertNull(db.sources().byId(source.id)!!.lastError)
    }

    @Test
    fun aSourceWithoutASavedLoginAsksToSignInAgain() = runTest {
        val source = connect()
        accounts.clear()
        assertEquals(1, sync.syncAll().failedSources)
        assertEquals(FeedSync.SIGN_IN_AGAIN, db.sources().byId(source.id)!!.lastError)
    }

    @Test
    fun ttrssAndFeedSourcesSyncSideBySide() = runTest {
        connect()
        server.add(1, "From tt-rss", feedId = 1, feedTitle = "Example News")
        sources.addFeed("https://blog.example/feed", "Blog")
        http.page("https://blog.example/feed", rss("Blog", "b1" to "From a feed"))
        assertEquals(SyncResult(newArticles = 2, failedSources = 0, sources = 2), sync.syncAll())
    }

    @Test
    fun unpickedTtrssArticlesExpireLikeFeedArticles() = runTest {
        val source = connect()
        db.articles().insertNew(
            listOf(ArticleEntity(sourceId = source.id, guid = "ttrss:1", url = "https://news.example/1", title = "Old", discoveredAt = now.minus(Duration.ofDays(8)))),
        )
        sync.syncAll()
        assertFalse(db.articles().buildCandidates().any { it.guid == "ttrss:1" })
    }

    @Test
    fun deliveredArticlesAreMarkedReadOnTheServer() = runTest {
        val source = connect()
        server.add(10, "One", feedId = 1, feedTitle = "Example News")
        server.add(11, "Two", feedId = 2, feedTitle = "A Blog")
        server.add(12, "Not picked", feedId = 2, feedTitle = "A Blog")
        sync.syncAll()
        val editionId = editionWith(source.id, "ttrss:10", "ttrss:11")
        db.articles().setDelivered(db.editions().articleIds(editionId))

        assertTrue(ttrss.markRead(editionId))
        assertEquals(listOf(10L, 11L), server.markedRead.sorted())
        assertEquals(listOf(12L), server.unread.map { it.id })
        assertEquals(server.ops.count { it == "login" }, server.ops.count { it == "logout" })
    }

    /** A story already delivered from a feed isn't delivered again, and tt-rss hears it's been read rather than keeping it unread for good. */
    @Test
    fun aLinkDeliveredFromAFeedIsMarkedReadInTtrssInsteadOfArrivingAgain() = runTest {
        connect()
        val feed = sources.addFeed("https://news.example/feed", "News")
        db.articles().insertNew(listOf(ArticleEntity(sourceId = feed, guid = "n10", url = "https://news.example/10", title = "One")))
        EditionRepository(db, tmp.root, Clock.fixed(now, ZoneOffset.UTC)).markDelivered(editionWith(feed, "n10"))
        server.add(10, "One", feedId = 1, feedTitle = "Example News")
        server.add(11, "Two", feedId = 1, feedTitle = "Example News")

        assertEquals(1, sync.syncAll().newArticles)
        assertEquals(listOf(10L), server.markedRead)
    }

    /** A pick read through tt-rss is the story it points to, like one from the feed itself, so a story already delivered isn't sent again. */
    @Test
    fun aTtrssLinkPostIsItsStoryAndIsMarkedReadIfTheStoryWasDelivered() = runTest {
        val source = connect()
        val feed = sources.addFeed("https://other.example/feed", "Other")
        db.articles().insertNew(listOf(ArticleEntity(sourceId = feed, guid = "o1", url = "https://story.example/delivered", title = "Delivered")))
        EditionRepository(db, tmp.root, Clock.fixed(now, ZoneOffset.UTC)).markDelivered(editionWith(feed, "o1"))
        fun pitchFor(link: String) = "<p>A short pitch.</p><p><a href=\"$link\">Read the story</a></p>"
        server.unread += FakeTtrss.Item(20, "Pick", feedId = 1, feedTitle = "News", content = pitchFor("https://story.example/new?src=news"))
        server.unread += FakeTtrss.Item(21, "Old pick", feedId = 1, feedTitle = "News", content = pitchFor("https://story.example/delivered?src=news"))

        assertEquals(1, sync.syncAll().newArticles)

        val pick = db.articles().allForSource(source.id).single()
        assertEquals("https://story.example/new", pick.url)
        assertEquals("https://news.example/20", pick.viaUrl)
        assertEquals(listOf(21L), server.markedRead)
    }

    /**
     * A link remembered as delivered with its tracking tags (as it went out) is still recognised
     * once stored links lose them: tt-rss is told it's read, and it isn't stored to go out again.
     */
    @Test
    fun aLinkDeliveredWithItsTrackingTagsIsMarkedReadAndNotStoredAgain() = runTest {
        val source = connect()
        db.openHelper.writableDatabase.execSQL("INSERT INTO delivered_urls (url, deliveredAt) VALUES ('https://news.example/30?utm_source=rss', 0)")
        server.unread += FakeTtrss.Item(30, "Sent before", feedId = 1, feedTitle = "News", link = "https://news.example/30?utm_source=rss")

        assertEquals(0, sync.syncAll().newArticles)

        assertEquals(listOf(30L), server.markedRead)
        assertTrue(db.articles().allForSource(source.id).isEmpty())
    }

    /**
     * A tt-rss copy of a story that went out from another source isn't offered again, and is
     * marked read on the server along with the edition's own tt-rss articles.
     */
    @Test
    fun aTtrssCopyOfALinkDeliveredFromAFeedIsUsedUpAndMarkedRead() = runTest {
        val source = connect()
        server.add(40, "Shared story", feedId = 1, feedTitle = "News")
        sync.syncAll()
        val feed = sources.addFeed("https://other.example/feed", "Other")
        db.articles().insertNew(listOf(ArticleEntity(sourceId = feed, guid = "o40", url = "https://news.example/40", title = "Shared story")))
        val editionId = editionWith(feed, "o40")

        EditionRepository(db, tmp.root, Clock.fixed(now, ZoneOffset.UTC)).markDelivered(editionId)

        assertTrue("not offered again", db.articles().buildCandidates().none { it.sourceId == source.id })
        assertTrue(ttrss.markRead(editionId))
        assertEquals(listOf(40L), server.markedRead)
    }

    /** Marking read runs later, in a worker: a used-up copy the reader has starred since is going out again, so it stays unread. */
    @Test
    fun aTtrssCopyStarredSinceDeliveryIsntMarkedRead() = runTest {
        val source = connect()
        server.add(41, "Shared story", feedId = 1, feedTitle = "News")
        sync.syncAll()
        val feed = sources.addFeed("https://other.example/feed", "Other")
        db.articles().insertNew(listOf(ArticleEntity(sourceId = feed, guid = "o41", url = "https://news.example/41", title = "Shared story")))
        val editionId = editionWith(feed, "o41")
        EditionRepository(db, tmp.root, Clock.fixed(now, ZoneOffset.UTC)).markDelivered(editionId)

        assertTrue(db.articles().setStarred(db.articles().allForSource(source.id).single().id, true, now))
        assertTrue(ttrss.markRead(editionId))

        assertTrue(server.markedRead.isEmpty())
    }

    /**
     * A skipped article tells tt-rss nothing: it stays unread there, and here it stays skipped,
     * though every sync brings its headline back as unread. Marked not done, it's waiting again,
     * and tt-rss is told unread once, in case it was read there since.
     */
    @Test
    fun aSkippedArticleStaysUnreadInTtrssAndSkippedHere() = runTest {
        val source = connect()
        server.add(10, "Skipped", feedId = 1, feedTitle = "Example News")
        server.add(11, "Skipped, then wanted", feedId = 1, feedTitle = "Example News")
        server.add(12, "Still waiting", feedId = 1, feedTitle = "Example News")
        sync.syncAll()
        val byGuid = db.articles().allForSource(source.id).associateBy { it.guid }
        sources.skip(listOf(byGuid.getValue("ttrss:10").id, byGuid.getValue("ttrss:11").id))

        repeat(2) { sync.syncAll() }

        assertTrue("nothing said to tt-rss", server.markedRead.isEmpty() && server.markedUnread.isEmpty())
        assertEquals("not waiting again, nor taken for read there", ArticleState.SKIPPED to ArticleEnd.SKIPPED, stateOf(source, "ttrss:10") to endingOf(source, "ttrss:10"))
        assertEquals(3, db.articles().allForSource(source.id).size)

        sources.toggleDone(byGuid.getValue("ttrss:11").id)
        repeat(2) { sync.syncAll() }
        assertEquals(ArticleState.NEW, stateOf(source, "ttrss:11"))
        assertEquals(emptyList<Long>() to listOf(11L), server.markedRead to server.markedUnread)
    }

    /**
     * Skipped here, which tt-rss isn't told, then read in tt-rss: nothing here knows. Marked
     * not done, it's asked for, so it ends waiting here and unread there, where a sync that only
     * found it read there would have taken it straight back out of the paper.
     */
    @Test
    fun aSkippedArticleReadInTtrssSinceIsWaitingHereAndUnreadThereOnceMarkedNotDone() = runTest {
        val source = connect()
        server.add(10, "Skipped, read there, wanted after all", feedId = 1, feedTitle = "Example News")
        server.add(11, "Still waiting", feedId = 1, feedTitle = "Example News")
        sync.syncAll()
        val id = db.articles().allForSource(source.id).single { it.guid == "ttrss:10" }.id
        sources.skip(listOf(id))
        sync.syncAll()
        server.readThere(10)
        sync.syncAll()
        assertEquals("skipped and unreported, it isn't asked about", ArticleState.SKIPPED to ArticleEnd.SKIPPED, stateOf(source, "ttrss:10") to endingOf(source, "ttrss:10"))

        assertEquals(SourceRepository.Toggled.CHANGED, sources.toggleDone(id))
        repeat(2) { sync.syncAll() }

        assertEquals(ArticleState.NEW to null, stateOf(source, "ttrss:10") to endingOf(source, "ttrss:10"))
        assertEquals(listOf(10L), server.markedUnread)
        assertTrue("unread there again", server.unread.any { it.id == 10L })
    }

    /**
     * Skipped, marked not done and then done again before a sync: where the mark stands is what
     * tt-rss hears, so it's read there and stays done here, however many syncs follow. Nothing
     * is left of the not done: marked unread in tt-rss later, it's waiting here like any other.
     */
    @Test
    fun notDoneThenDoneAgainBeforeASyncIsReadInTtrssAndStaysDone() = runTest {
        val source = connect()
        server.add(10, "Skipped, wanted, read", feedId = 1, feedTitle = "Example News")
        server.add(11, "Still waiting", feedId = 1, feedTitle = "Example News")
        sync.syncAll()
        val id = db.articles().allForSource(source.id).single { it.guid == "ttrss:10" }.id
        sources.skip(listOf(id))
        sync.syncAll()

        repeat(2) { assertEquals(SourceRepository.Toggled.CHANGED, sources.toggleDone(id)) }
        assertEquals(ArticleState.DELIVERED to ArticleEnd.READ_HERE, stateOf(source, "ttrss:10") to endingOf(source, "ttrss:10"))
        repeat(3) { sync.syncAll() }

        assertEquals(ArticleState.DELIVERED to ArticleEnd.READ_HERE, stateOf(source, "ttrss:10") to endingOf(source, "ttrss:10"))
        assertEquals("told read once, and never unread", listOf(10L) to emptyList<Long>(), server.markedRead to server.markedUnread)
        assertTrue("read there", server.unread.none { it.id == 10L })

        server.unreadThere(10)
        sync.syncAll()
        assertEquals(ArticleState.NEW, stateOf(source, "ttrss:10"))
    }

    /**
     * Skipped, marked not done and then skipped again before a sync, by the row's swipe or by
     * two more taps on its mark: it stays skipped here and unread in tt-rss, which hears nothing.
     */
    @Test
    fun notDoneThenSkippedAgainBeforeASyncStaysSkippedHereAndUnreadInTtrss() = runTest {
        val source = connect()
        server.add(10, "Skipped twice", feedId = 1, feedTitle = "Example News")
        server.add(11, "Skipped, then round to skipped", feedId = 1, feedTitle = "Example News")
        server.add(12, "Still waiting", feedId = 1, feedTitle = "Example News")
        sync.syncAll()
        val ids = db.articles().allForSource(source.id).associate { it.guid to it.id }
        sources.skip(listOf(ids.getValue("ttrss:10"), ids.getValue("ttrss:11")))
        sync.syncAll()

        sources.toggleDone(ids.getValue("ttrss:10"))
        sources.skip(listOf(ids.getValue("ttrss:10")))
        repeat(3) { sources.toggleDone(ids.getValue("ttrss:11")) }
        repeat(3) { sync.syncAll() }

        listOf("ttrss:10", "ttrss:11").forEach { assertEquals(it, ArticleState.SKIPPED to ArticleEnd.SKIPPED, stateOf(source, it) to endingOf(source, it)) }
        assertTrue("nothing said to tt-rss", server.markedRead.isEmpty() && server.markedUnread.isEmpty())
        assertEquals("both unread there", setOf(10L, 11L, 12L), server.unread.map { it.id }.toSet())
    }

    /**
     * With read sync off, a skipped article marked not done goes out in an edition. Turning read
     * sync on leaves it sent: it's marked read in tt-rss as any sent article still unread there
     * is, not taken for one marked unread there and brought back to be sent again. Sent the same
     * way with read sync on, it comes back only when it is marked unread there.
     */
    @Test
    fun anArticleMarkedNotDoneAndSentWhileReadSyncWasOffStaysSentOnceItsOn() = runTest {
        val source = connect()
        server.add(10, "Skipped, wanted, sent", feedId = 1, feedTitle = "Example News")
        server.add(11, "Still waiting", feedId = 1, feedTitle = "Example News")
        sync.syncAll()
        val id = db.articles().allForSource(source.id).single { it.guid == "ttrss:10" }.id
        sources.skip(listOf(id))
        sync.syncAll()
        ttrss.setMarkRead(source.id, false)
        assertEquals(SourceRepository.Toggled.CHANGED, sources.toggleDone(id))
        val editionId = editionWith(source.id, "ttrss:10")
        tmp.newFile("off.epub")
        db.editions().update(db.editions().byId(editionId)!!.copy(fileName = "off.epub"))
        EditionRepository(db, tmp.root, Clock.fixed(now, ZoneOffset.UTC)).markDelivered(editionId)
        assertTrue(ttrss.syncRead(editionId))
        sync.syncAll()
        assertTrue("off, tt-rss hears nothing", server.markedRead.isEmpty() && server.markedUnread.isEmpty())

        ttrss.setMarkRead(source.id, true)
        repeat(3) { sync.syncAll() }

        assertEquals(ArticleState.DELIVERED to ArticleEnd.SENT, stateOf(source, "ttrss:10") to endingOf(source, "ttrss:10"))
        assertEquals(listOf(10L) to emptyList<Long>(), server.markedRead to server.markedUnread)
        assertTrue("read there", server.unread.none { it.id == 10L })

        val other = db.articles().allForSource(source.id).single { it.guid == "ttrss:11" }.id
        sources.skip(listOf(other))
        assertEquals(SourceRepository.Toggled.CHANGED, sources.toggleDone(other))
        val second = editionWith(source.id, "ttrss:11")
        tmp.newFile("on.epub")
        db.editions().update(db.editions().byId(second)!!.copy(fileName = "on.epub"))
        EditionRepository(db, tmp.root, Clock.fixed(now, ZoneOffset.UTC)).markDelivered(second)
        assertTrue(ttrss.syncRead(second))
        sync.syncAll()
        assertEquals(ArticleState.DELIVERED to listOf(10L, 11L), stateOf(source, "ttrss:11") to server.markedRead)
        assertTrue("never told unread", server.markedUnread.isEmpty())
        server.unreadThere(11)
        sync.syncAll()
        assertEquals(ArticleState.NEW, stateOf(source, "ttrss:11"))
    }

    /**
     * A sent article taken to not done and back to done before a sync is still one tt-rss has as
     * read, so marking it unread there afterwards brings it back, as for any sent article.
     */
    @Test
    fun aSentArticleMarkedNotDoneAndDoneAgainStillComesBackWhenMarkedUnreadInTtrss() = runTest {
        val source = connect()
        server.add(10, "Sent, then fiddled with", feedId = 1, feedTitle = "Example News")
        sync.syncAll()
        val id = db.articles().allForSource(source.id).single { it.guid == "ttrss:10" }.id
        val editionId = editionWith(source.id, "ttrss:10")
        tmp.newFile("sent.epub")
        db.editions().update(db.editions().byId(editionId)!!.copy(fileName = "sent.epub"))
        EditionRepository(db, tmp.root, Clock.fixed(now, ZoneOffset.UTC)).markDelivered(editionId)
        assertTrue(ttrss.syncRead(editionId))
        sync.syncAll()
        assertEquals(listOf(10L), server.markedRead)

        assertEquals(SourceRepository.Toggled.CHANGED, sources.toggleDone(id))
        assertEquals(SourceRepository.Toggled.CHANGED, sources.toggleDone(id))
        assertEquals(ArticleState.DELIVERED to ArticleEnd.SENT, stateOf(source, "ttrss:10") to endingOf(source, "ttrss:10"))
        repeat(2) { sync.syncAll() }
        assertTrue("nothing changed, so nothing told", server.markedUnread.isEmpty())
        assertEquals(ArticleState.DELIVERED, stateOf(source, "ttrss:10"))

        server.unreadThere(10)
        sync.syncAll()
        assertEquals("unread there, so waiting here again", ArticleState.NEW, stateOf(source, "ttrss:10"))
        assertTrue("and left unread there", server.unread.any { it.id == 10L })
    }

    /**
     * Turning read sync on tells tt-rss nothing of the articles marked not done while it was off,
     * or just before: one of them read in tt-rss meanwhile stays read there, and counts as read here.
     */
    @Test
    fun turningReadSyncOnDoesntTellTtrssOfEveryArticleMarkedNotDoneWhileItWasOff() = runTest {
        val source = connect()
        (10L..13L).forEach { server.add(it, "Article $it", feedId = 1, feedTitle = "Example News") }
        sync.syncAll()
        val ids = db.articles().allForSource(source.id).associate { it.guid to it.id }
        fun id(n: Int) = ids.getValue("ttrss:$n")
        sources.skip(listOf(id(10), id(12)))
        sync.syncAll()
        // 12: not done just before read sync goes off. 10: after, and read in tt-rss since. 11: all the way round.
        sources.toggleDone(id(12))
        ttrss.setMarkRead(source.id, false)
        sources.toggleDone(id(10))
        repeat(3) { sources.toggleDone(id(11)) }
        server.readThere(10)
        sync.syncAll()

        ttrss.setMarkRead(source.id, true)
        repeat(2) { sync.syncAll() }

        assertTrue("nothing said to tt-rss", server.markedRead.isEmpty() && server.markedUnread.isEmpty())
        assertEquals(ArticleState.SKIPPED to ArticleEnd.READ_ELSEWHERE, stateOf(source, "ttrss:10") to endingOf(source, "ttrss:10"))
        assertEquals(listOf(ArticleState.NEW, ArticleState.NEW), listOf("ttrss:11", "ttrss:12").map { stateOf(source, it) })
    }

    /**
     * An article from before feeds were recorded on articles can't be asked about, so tt-rss
     * never confirms it unread. Marked not done, it's told once and taken on trust, not told
     * again at every sync, which would undo a read made in tt-rss each time.
     */
    @Test
    fun anArticleTtrssCantBeAskedAboutIsToldUnreadOnceWhenMarkedNotDone() = runTest {
        val source = connect()
        server.add(10, "Still waiting", feedId = 1, feedTitle = "Example News")
        db.articles().insertNew(listOf(ArticleEntity(sourceId = source.id, guid = "ttrss:30", url = "https://old.example/30", title = "Old", state = ArticleState.SKIPPED)))
        sync.syncAll()
        val id = db.articles().allForSource(source.id).single { it.guid == "ttrss:30" }.id

        assertEquals(SourceRepository.Toggled.CHANGED, sources.toggleDone(id))
        repeat(3) { sync.syncAll() }

        assertEquals(listOf(30L), server.markedUnread)
        assertEquals(ArticleState.NEW, stateOf(source, "ttrss:30"))
    }

    /**
     * A skipped article read in tt-rss and then marked not done, when tt-rss answers the
     * "unread" without taking it: it waits here until tt-rss does take it, rather than being
     * found read there and taken out of the paper by the sync that was telling it.
     */
    @Test
    fun anArticleMarkedNotDoneWaitsHereThoughTtrssHasntTakenItAsUnreadYet() = runTest {
        val source = connect()
        server.add(10, "Skipped, read there, wanted after all", feedId = 1, feedTitle = "Example News")
        server.add(11, "Still waiting", feedId = 1, feedTitle = "Example News")
        sync.syncAll()
        val id = db.articles().allForSource(source.id).single { it.guid == "ttrss:10" }.id
        sources.skip(listOf(id))
        server.readThere(10)
        sync.syncAll()
        sources.toggleDone(id)

        server.ignoreUpdates = true
        sync.syncAll()
        assertEquals(ArticleState.NEW, stateOf(source, "ttrss:10"))

        server.ignoreUpdates = false
        repeat(2) { sync.syncAll() }
        assertEquals(ArticleState.NEW, stateOf(source, "ttrss:10"))
        assertEquals("told until it took, and not after", listOf(10L, 10L), server.markedUnread)
        assertTrue(server.unread.any { it.id == 10L })
    }

    /**
     * What was to be told as unread isn't once skips are marked read in tt-rss, whether the
     * switch went on before the sync or the article was skipped again with it on: it's read
     * there, and turning the switch off later doesn't make it unread.
     */
    @Test
    fun whatWasToBeToldUnreadIsReadInTtrssOnceSkipsAreAndStaysSoWithTheSwitchOffAgain() = runTest {
        val source = connect()
        (10L..12L).forEach { server.add(it, "Article $it", feedId = 1, feedTitle = "Example News", updated = fresh) }
        sync.syncAll()
        val ids = db.articles().allForSource(source.id).associate { it.guid to it.id }
        fun id(n: Int) = ids.getValue("ttrss:$n")
        // 10: read here and reported, then skipped: to be told unread. 11: read, reported, taken round to not done.
        sources.toggleDone(id(10))
        sources.toggleDone(id(11))
        sync.syncAll()
        assertEquals(listOf(10L, 11L), server.markedRead.sorted())
        sources.toggleDone(id(10))
        repeat(2) { sources.toggleDone(id(11)) }
        assertEquals(listOf(ArticleState.SKIPPED, ArticleState.NEW), listOf(stateOf(source, "ttrss:10"), stateOf(source, "ttrss:11")))

        ttrss.setMarkExpiredRead(source.id, true)
        sources.skip(listOf(id(11)))
        sync.syncAll()
        ttrss.setMarkExpiredRead(source.id, false)
        repeat(2) { sync.syncAll() }

        assertTrue("never told unread", server.markedUnread.isEmpty())
        assertEquals("read there", listOf(12L), server.unread.map { it.id })
        assertEquals(listOf(ArticleState.SKIPPED, ArticleState.SKIPPED), listOf(stateOf(source, "ttrss:10"), stateOf(source, "ttrss:11")))
    }

    /**
     * Read on the phone and reported so, then skipped: for an account that leaves skips unread in
     * tt-rss the article is unread there again, and stays skipped here though tt-rss offers it
     * again. Only that step does it: a skip reported while skips were marked read stays read
     * there once the switch goes off, and so does one she read in tt-rss herself, however it's
     * counted here.
     */
    @Test
    fun aReportedReadThatIsThenSkippedIsUnreadInTtrssUnlessSkipsAreReadThere() = runTest {
        val source = connect()
        ttrss.setReadThereIsSkipped(source.id, true)
        (10L..13L).forEach { server.add(it, "Article $it", feedId = 1, feedTitle = "Example News") }
        sync.syncAll()
        val ids = db.articles().allForSource(source.id).associate { it.guid to it.id }
        fun id(n: Int) = ids.getValue("ttrss:$n")
        // 10: read here, reported, then skipped. 11: skipped while skips are read there. 12: read in tt-rss.
        sources.toggleDone(id(10))
        ttrss.setMarkExpiredRead(source.id, true)
        sources.skip(listOf(id(11)))
        server.readThere(12)
        sync.syncAll()
        assertEquals(listOf(10L, 11L), server.markedRead.sorted())
        assertEquals(ArticleEnd.SKIPPED_ELSEWHERE, endingOf(source, "ttrss:12"))
        ttrss.setMarkExpiredRead(source.id, false)

        assertEquals(SourceRepository.Toggled.CHANGED, sources.toggleDone(id(10)))
        assertEquals(ArticleState.SKIPPED to ArticleEnd.SKIPPED, stateOf(source, "ttrss:10") to endingOf(source, "ttrss:10"))
        repeat(3) { sync.syncAll() }

        assertEquals("only the one skipped after it was reported, once", listOf(10L), server.markedUnread)
        assertTrue(server.unread.any { it.id == 10L })
        assertEquals(
            "all still skipped here, the one tt-rss offers again included",
            listOf(ArticleEnd.SKIPPED, ArticleEnd.SKIPPED, ArticleEnd.SKIPPED_ELSEWHERE),
            listOf("ttrss:10", "ttrss:11", "ttrss:12").map { endingOf(source, it) },
        )
        assertEquals(listOf(ArticleState.SKIPPED, ArticleState.SKIPPED, ArticleState.SKIPPED), listOf("ttrss:10", "ttrss:11", "ttrss:12").map { stateOf(source, it) })
        assertEquals("nothing told read again", listOf(10L, 11L), server.markedRead.sorted())
    }

    /** With skips marked read in tt-rss, one skipped after it was reported read simply stays read there. */
    @Test
    fun aReportedReadThatIsThenSkippedStaysReadInTtrssWhenSkipsAreReadThere() = runTest {
        val source = connect()
        server.add(10, "Read, then skipped", feedId = 1, feedTitle = "Example News", updated = fresh)
        sync.syncAll()
        ttrss.setMarkExpiredRead(source.id, true)
        val id = db.articles().allForSource(source.id).single().id
        sources.toggleDone(id)
        sync.syncAll()
        sources.toggleDone(id)
        repeat(2) { sync.syncAll() }
        assertEquals(listOf(10L) to emptyList<Long>(), server.markedRead to server.markedUnread)
        assertEquals(ArticleState.SKIPPED, stateOf(source, "ttrss:10"))
    }

    /**
     * A skipped article in an edition that goes out takes a waiting tt-rss copy of its link
     * with it: the copy is skipped, not sent, so tt-rss isn't told it was read unless skips are.
     */
    @Test
    fun aTtrssCopyOfAnArticleSkippedInASentEditionIsSkippedAndNotMarkedReadUnlessAsked() = runTest {
        val source = connect()
        server.add(12, "The same story", feedId = 1, feedTitle = "Example News")
        sync.syncAll()
        val copy = db.articles().allForSource(source.id).single()
        val feed = sources.addFeed("https://news.example/feed", "News")
        db.articles().insertNew(listOf(ArticleEntity(sourceId = feed, guid = "n12", url = copy.url, title = "The same story")))
        val editionId = editionWith(feed, "n12")
        val article = db.articles().allForSource(feed).single()
        db.articles().setState(listOf(article.id), ArticleState.IN_EDITION)
        sources.skip(listOf(article.id))
        tmp.newFile("skipped.epub")
        db.editions().update(db.editions().byId(editionId)!!.copy(fileName = "skipped.epub"))

        EditionRepository(db, tmp.root, Clock.fixed(now, ZoneOffset.UTC)).markDelivered(editionId)

        assertEquals(ArticleState.SKIPPED to ArticleEnd.SKIPPED, stateOf(source, "ttrss:12") to endingOf(source, "ttrss:12"))
        assertTrue(ttrss.syncRead(editionId))
        repeat(2) { sync.syncAll() }
        assertTrue("skipped, tt-rss hears nothing", server.markedRead.isEmpty())

        ttrss.setMarkExpiredRead(source.id, true)
        sync.syncAll()
        assertEquals(listOf(12L), server.markedRead)
    }

    /**
     * Turning the switch for skipped and expired articles off stops what hasn't been told yet:
     * an article that expired as read while it was on, and wasn't reported before it went off,
     * stays unread in tt-rss. A skip from before endings were recorded is still told: it was
     * made when every skip was.
     */
    @Test
    fun withTheSwitchOffAnExpiredAsReadArticleNotYetToldStaysUntoldAndALegacySkipIsStillTold() = runTest {
        val source = connect()
        server.add(10, "Expired as read, not yet told", feedId = 1, feedTitle = "Example News")
        server.add(11, "Skipped before the upgrade", feedId = 1, feedTitle = "Example News")
        sync.syncAll()
        val ids = db.articles().allForSource(source.id).associate { it.guid to it.id }
        ttrss.setMarkExpiredRead(source.id, true)
        db.articles().expireOlderThan(now.plus(Duration.ofDays(1)))
        db.openHelper.writableDatabase.execSQL("UPDATE articles SET state = 'SKIPPED', ending = NULL WHERE id = ${ids.getValue("ttrss:11")}")
        assertEquals(ArticleState.SKIPPED to ArticleEnd.EXPIRED, stateOf(source, "ttrss:10") to endingOf(source, "ttrss:10"))
        ttrss.setMarkExpiredRead(source.id, false)

        repeat(2) { sync.syncAll() }

        assertEquals(listOf(11L), server.markedRead)
        assertEquals("still as it expired, and unread there", ArticleState.SKIPPED to ArticleEnd.EXPIRED, stateOf(source, "ttrss:10") to endingOf(source, "ttrss:10"))
        assertFalse(db.articles().byId(ids.getValue("ttrss:10"))!!.reportedRead)
    }

    /**
     * Asked to, a skip is passed on as read at the next sync, so an Undo before then never has to
     * reach tt-rss; skips from before the switch go with it. Not done after that, the article is
     * unread there again.
     */
    @Test
    fun askedToASkippedArticleIsMarkedReadInTtrssAndUnreadAgainOnceNotDone() = runTest {
        val source = connect()
        server.add(10, "Skipped", feedId = 1, feedTitle = "Example News")
        server.add(11, "Undone", feedId = 1, feedTitle = "Example News")
        server.add(12, "Still waiting", feedId = 1, feedTitle = "Example News")
        sync.syncAll()
        val byGuid = db.articles().allForSource(source.id).associateBy { it.guid }
        sources.skip(listOf(byGuid.getValue("ttrss:10").id))
        sources.undoSkip(sources.skip(listOf(byGuid.getValue("ttrss:11").id)).marked)
        sync.syncAll()
        assertTrue(server.markedRead.isEmpty())

        ttrss.setMarkExpiredRead(source.id, true)
        assertTrue("nothing is sent before a sync", server.markedRead.isEmpty())
        sync.syncAll()

        assertEquals(listOf(10L), server.markedRead)
        assertEquals("told as read there, it still says skipped here", ArticleState.SKIPPED to ArticleEnd.SKIPPED, db.articles().byId(byGuid.getValue("ttrss:10").id)!!.let { it.state to it.ending })

        sources.toggleDone(byGuid.getValue("ttrss:10").id)
        repeat(2) { sync.syncAll() }
        assertEquals(listOf(10L), server.markedUnread)
        assertEquals(ArticleState.NEW, stateOf(source, "ttrss:10"))
        assertEquals("each told once", listOf(10L), server.markedRead)
    }

    /**
     * An article skipped in an edition that then goes out was in the book, and its link is
     * remembered as sent, but it was skipped: tt-rss isn't told it was read, unless asked.
     */
    @Test
    fun anArticleSkippedInAnEditionThatIsSentIsntMarkedReadInTtrssUnlessAsked() = runTest {
        val source = connect()
        server.add(10, "Skipped", feedId = 1, feedTitle = "Example News")
        server.add(11, "Sent", feedId = 1, feedTitle = "Example News")
        sync.syncAll()
        val editionId = editionWith(source.id, "ttrss:10", "ttrss:11")
        val byGuid = db.articles().allForSource(source.id).associateBy { it.guid }
        db.articles().setState(byGuid.values.map { it.id }, ArticleState.IN_EDITION)
        sources.skip(listOf(byGuid.getValue("ttrss:10").id))
        EditionRepository(db, tmp.root, Clock.fixed(now, ZoneOffset.UTC)).markDelivered(editionId)

        assertTrue(ttrss.syncRead(editionId))
        repeat(2) { sync.syncAll() }
        assertEquals(listOf(11L), server.markedRead)

        ttrss.setMarkExpiredRead(source.id, true)
        sync.syncAll()
        assertEquals(listOf(11L, 10L), server.markedRead)
    }

    /**
     * For a reader who marks things read in tt-rss to be rid of them, a read there counts as
     * skipped here: out of the paper as before, but ○ "Skipped", not ✓. tt-rss already has it
     * read, so it isn't told again whatever the switch for skips says, nothing flips at the next
     * sync, and marked not done here it's unread there again. The choice is for reads from then
     * on: what was recorded as read there stays so.
     */
    @Test
    fun anArticleReadInTtrssCountsAsReadOrSkippedAsTheAccountIsSet() = runTest {
        val source = connect()
        server.add(10, "Read there, counted as read", feedId = 1, feedTitle = "A Blog")
        server.add(11, "Read there, counted as skipped", feedId = 1, feedTitle = "A Blog")
        server.add(12, "Unread", feedId = 1, feedTitle = "A Blog")
        sync.syncAll()
        server.readThere(10)
        sync.syncAll()
        assertEquals(ArticleState.SKIPPED to ArticleEnd.READ_ELSEWHERE, stateOf(source, "ttrss:10") to endingOf(source, "ttrss:10"))

        ttrss.setReadThereIsSkipped(source.id, true)
        server.readThere(11)
        sync.syncAll()
        assertEquals(ArticleState.SKIPPED to ArticleEnd.SKIPPED_ELSEWHERE, stateOf(source, "ttrss:11") to endingOf(source, "ttrss:11"))
        assertEquals("the earlier one stays as it was recorded", ArticleEnd.READ_ELSEWHERE, endingOf(source, "ttrss:10"))

        ttrss.setMarkExpiredRead(source.id, true)
        repeat(2) { sync.syncAll() }
        assertTrue("tt-rss has both as read already", server.markedRead.isEmpty() && server.markedUnread.isEmpty())
        assertEquals(listOf(ArticleState.SKIPPED, ArticleState.SKIPPED, ArticleState.NEW), listOf("ttrss:10", "ttrss:11", "ttrss:12").map { stateOf(source, it) })

        val skipped = db.articles().allForSource(source.id).single { it.guid == "ttrss:11" }
        assertEquals(SourceRepository.Toggled.CHANGED, sources.toggleDone(skipped.id))
        repeat(2) { sync.syncAll() }
        assertEquals(listOf(11L), server.markedUnread)
        assertEquals(ArticleState.NEW to null, stateOf(source, "ttrss:11") to endingOf(source, "ttrss:11"))
    }

    /**
     * Where a mark stands at the sync is what tt-rss hears, once: read for one marked done on its
     * source's page, unread again once it's been taken round to not done. One taken all the way
     * round between two syncs is never told as read, only as unread, as any marked not done is;
     * taken a step further, to done again, it's told as read and not as unread.
     */
    @Test
    fun whereAMarkStandsAtTheSyncIsWhatTtrssHears() = runTest {
        val source = connect()
        server.add(10, "Toggled", feedId = 1, feedTitle = "Example News")
        server.add(11, "Changed my mind", feedId = 1, feedTitle = "Example News")
        server.add(12, "Changed it back", feedId = 1, feedTitle = "Example News")
        sync.syncAll()
        val byGuid = db.articles().allForSource(source.id).associateBy { it.guid }
        val toggled = byGuid.getValue("ttrss:10").id
        val changedMind = byGuid.getValue("ttrss:11").id
        val changedBack = byGuid.getValue("ttrss:12").id

        assertEquals(SourceRepository.Toggled.CHANGED, sources.toggleDone(toggled))
        assertEquals(ArticleState.DELIVERED, db.articles().byId(toggled)!!.state)
        repeat(3) { assertEquals(SourceRepository.Toggled.CHANGED, sources.toggleDone(changedMind)) }
        assertEquals(ArticleState.NEW, db.articles().byId(changedMind)!!.state)
        repeat(4) { assertEquals(SourceRepository.Toggled.CHANGED, sources.toggleDone(changedBack)) }
        assertEquals(ArticleState.DELIVERED, db.articles().byId(changedBack)!!.state)
        sync.syncAll()
        assertEquals(listOf(10L, 12L), server.markedRead.sorted())
        assertEquals(listOf(11L), server.markedUnread)

        repeat(2) { assertEquals(SourceRepository.Toggled.CHANGED, sources.toggleDone(toggled)) }
        assertEquals(ArticleState.NEW, db.articles().byId(toggled)!!.state)
        sync.syncAll()
        assertEquals(listOf(11L, 10L), server.markedUnread)

        sync.syncAll()
        assertEquals("each told once", listOf(10L, 12L) to listOf(11L, 10L), server.markedRead.sorted() to server.markedUnread)
        assertEquals(ArticleState.DELIVERED, db.articles().byId(changedBack)!!.state)
    }

    /**
     * A delivered article marked unread is unread in tt-rss again and waits for an edition, even one
     * found weeks ago, which would otherwise expire at the next sync.
     */
    @Test
    fun aDeliveredArticleMarkedUnreadIsUnreadInTtrssAndDoesntExpire() = runTest {
        val source = connect()
        db.articles().insertNew(
            listOf(ArticleEntity(sourceId = source.id, guid = "ttrss:20", url = "https://news.example/20", title = "Old", discoveredAt = now.minus(Duration.ofDays(20)))),
        )
        val editionId = editionWith(source.id, "ttrss:20")
        tmp.newFile("old.epub")
        db.editions().update(db.editions().byId(editionId)!!.copy(fileName = "old.epub"))
        EditionRepository(db, tmp.root, Clock.fixed(now, ZoneOffset.UTC)).markDelivered(editionId)
        assertTrue(ttrss.syncRead(editionId))
        val article = db.articles().allForSource(source.id).single()

        assertEquals(SourceRepository.Toggled.CHANGED, sources.toggleDone(article.id))
        sync.syncAll()

        assertEquals(listOf(20L), server.markedUnread)
        assertEquals(ArticleState.NEW, db.articles().byId(article.id)!!.state)
        assertEquals("delivery told tt-rss; the sync doesn't again", listOf(20L), server.markedRead)

        // Unread there now, so tt-rss offers it again: its link went out, but the app has it waiting.
        server.add(20, "Old", feedId = 1, feedTitle = "Example News")
        sync.syncAll()
        assertEquals("not marked read again for its delivered link", listOf(20L), server.markedRead)
    }

    /**
     * One article of an unsent edition, sent on its own, is read in tt-rss; brought back, unread
     * again. Only that one: one of the others read in tt-rss meanwhile stays read there.
     */
    @Test
    fun anArticleSentOnItsOwnFromAnUnsentEditionIsReadInTtrssAndUnreadOnceBack() = runTest {
        val source = connect()
        server.add(10, "Heard", feedId = 1, feedTitle = "Example News")
        server.add(11, "Still to come", feedId = 1, feedTitle = "Example News")
        sync.syncAll()
        val editionId = editionWith(source.id, "ttrss:10", "ttrss:11")
        val byGuid = db.articles().allForSource(source.id).associateBy { it.guid }
        db.articles().setState(byGuid.values.map { it.id }, ArticleState.IN_EDITION)
        val changed = mutableListOf<Long>()
        val editions = EditionRepository(db, tmp.root, Clock.fixed(now, ZoneOffset.UTC), onTtrssArticleChanged = { changed += it })
        val heard = byGuid.getValue("ttrss:10").id
        server.readThere(11)

        assertEquals(SourceRepository.Toggled.CHANGED, editions.toggleDone(editionId, heard))
        assertEquals(listOf(heard), changed)
        assertTrue(ttrss.syncArticleRead(heard))
        assertEquals(listOf(10L), server.markedRead)
        assertTrue(server.markedUnread.isEmpty())

        // Skipped on the way round: a skip is unread in tt-rss, so the read it was told is taken back.
        assertEquals(SourceRepository.Toggled.CHANGED, editions.toggleDone(editionId, heard))
        assertEquals(ArticleState.SKIPPED, stateOf(source, "ttrss:10"))
        assertEquals(listOf(heard, heard), changed)
        assertTrue(ttrss.syncArticleRead(heard))
        assertEquals(listOf(10L), server.markedUnread)
        assertEquals(SourceRepository.Toggled.CHANGED, editions.toggleDone(editionId, heard))
        assertEquals(ArticleState.IN_EDITION, stateOf(source, "ttrss:10"))
        // Not done is told as unread whatever tt-rss last heard: it can't be known what happened there since a skip.
        assertTrue(ttrss.syncArticleRead(heard))
        assertEquals(listOf(10L, 10L), server.markedUnread)
        sync.syncAll()
        assertEquals("not marked read again", listOf(10L), server.markedRead)
        assertEquals("nor unread again", listOf(10L, 10L), server.markedUnread)
    }

    /** Sent on its own, a feed's article uses up a tt-rss copy of its link, which is read in tt-rss too. */
    @Test
    fun aTtrssCopyOfAnArticleSentOnItsOwnIsReadInTtrss() = runTest {
        val source = connect()
        server.add(12, "The same story", feedId = 1, feedTitle = "Example News")
        sync.syncAll()
        val copy = db.articles().allForSource(source.id).single()
        val feed = sources.addFeed("https://news.example/feed", "News")
        db.articles().insertNew(listOf(ArticleEntity(sourceId = feed, guid = "n12", url = copy.url, title = "The same story")))
        val editionId = editionWith(feed, "n12")
        val article = db.articles().allForSource(feed).single()
        db.articles().setState(listOf(article.id), ArticleState.IN_EDITION)
        val changed = mutableListOf<Long>()
        val editions = EditionRepository(db, tmp.root, Clock.fixed(now, ZoneOffset.UTC), onTtrssArticleChanged = { changed += it })

        assertEquals(SourceRepository.Toggled.CHANGED, editions.toggleDone(editionId, article.id))
        assertEquals(ArticleState.DELIVERED, db.articles().byId(copy.id)!!.state)
        assertEquals(listOf(article.id), changed)
        assertTrue(ttrss.syncArticleRead(article.id))
        assertEquals(listOf(12L), server.markedRead)
    }

    /**
     * A sync tells tt-rss of what was marked on the phone, which nothing else reports: read or
     * heard there, and skipped if skips are read there. A sent article is its edition's worker's to report, once "Mark as
     * not sent" has had its chance, and one delivered before the app recorded endings was
     * reported then, or never meant to be: turning read sync on mustn't mark years of them read.
     */
    @Test
    fun aSyncReportsWhatWasMarkedOnThePhoneAndLeavesSentArticlesToTheirEdition() = runTest {
        val source = connect()
        (10L..14L).forEach { server.add(it, "Article $it", feedId = 1, feedTitle = "Example News") }
        sync.syncAll()
        val ids = db.articles().allForSource(source.id).associate { it.guid to it.id }
        fun id(n: Int) = ids.getValue("ttrss:$n")
        sources.toggleDone(id(10))
        db.articles().setDelivered(listOf(id(11)), ArticleEnd.HEARD_HERE)
        db.articles().setDelivered(listOf(id(12)), ArticleEnd.SENT)
        // Sent just now: its edition's worker has it.
        db.editions().byId(editionWith(source.id, "ttrss:12"))!!.let { db.editions().update(it.copy(status = EditionStatus.DELIVERED, deliveredAt = now)) }
        db.articles().setState(listOf(id(13)), ArticleState.DELIVERED)
        sources.skip(listOf(id(14)))

        sync.syncAll()
        assertEquals(listOf(10L, 11L), server.markedRead.sorted())

        ttrss.setMarkExpiredRead(source.id, true)
        sync.syncAll()
        assertEquals(listOf(10L, 11L, 14L), server.markedRead.sorted())
    }

    /**
     * An article tt-rss can't be asked about (its feed unsubscribed there, or no feed or id of
     * tt-rss's on its row) can never be confirmed read: it isn't told again at every sync, nor
     * do five hundred of them keep a new mark from ever being told.
     */
    @Test
    fun whatTtrssCantBeAskedAboutIsntToldAtEverySyncNorAheadOfNewMarks() = runTest {
        val source = connect()
        ttrss.setMarkExpiredRead(source.id, true)
        server.feeds[1] = FakeTtrss.Feed("Example News", "https://news.example/feed")
        server.feeds[2] = FakeTtrss.Feed("Unsubscribed soon", "https://gone.example/feed")
        // From before feeds were recorded on articles: stored first, so first in line.
        db.articles().insertNew((1..500).map { ArticleEntity(sourceId = source.id, guid = "ttrss:${9000 + it}", url = "https://old.example/$it", title = "Old $it", state = ArticleState.SKIPPED) })
        server.add(10, "Skipped", feedId = 1, feedTitle = "Example News", updated = fresh)
        server.add(20, "From the feed that goes", feedId = 2, feedTitle = "Unsubscribed soon", updated = fresh)
        sync.syncAll()
        val byGuid = db.articles().allForSource(source.id).associateBy { it.guid }
        sources.skip(listOf(byGuid.getValue("ttrss:10").id, byGuid.getValue("ttrss:20").id))
        // Unsubscribed in tt-rss, which then answers nothing for it; the next list of feeds lacks it.
        server.feeds.remove(2)
        server.unread.removeAll { it.feedId == 2 }
        server.brokenFeed = 2
        db.sources().setTtrssCategory(source.id, null, null)

        sync.syncAll()
        assertTrue("the new mark is told, behind none of the old rows", 10L in server.markedRead)
        assertTrue("none of the old rows is", server.markedRead.none { it > 9000 })
        val toldOfGone = server.markedRead.count { it == 20L }

        sync.syncAll()
        assertEquals("not again once the list shows its feed gone", toldOfGone, server.markedRead.count { it == 20L })
        assertEquals("nor the one that was confirmed", 1, server.markedRead.count { it == 10L })
    }

    /** A delivered article tt-rss still has unread (its marking failed, say) is marked read at the next sync. */
    @Test
    fun aDeliveredArticleTtrssStillHasUnreadIsMarkedReadAtTheNextSync() = runTest {
        val source = connect()
        db.articles().insertNew(listOf(ArticleEntity(sourceId = source.id, guid = "ttrss:30", url = "https://news.example/30", title = "Sent")))
        val article = db.articles().allForSource(source.id).single()
        db.articles().setDelivered(listOf(article.id))
        db.articles().rememberDelivered(listOf(article.id), now)
        server.add(30, "Sent", feedId = 1, feedTitle = "Example News")

        sync.syncAll()

        assertEquals(listOf(30L), server.markedRead)
    }

    private suspend fun stateOf(source: SourceEntity, guid: String) = db.articles().allForSource(source.id).single { it.guid == guid }.state

    private suspend fun endingOf(source: SourceEntity, guid: String) = db.articles().allForSource(source.id).single { it.guid == guid }.ending

    /** Read on the laptop, so it stays out of the paper: from a quiet feed, and from a busy one where it's asked about. */
    @Test
    fun anArticleReadInTtrssWhileWaitingHereIsReadHereAtTheNextSync() = runTest {
        val source = connect()
        server.add(10, "Quiet feed", feedId = 1, feedTitle = "A Blog")
        server.add(11, "Quiet, still unread", feedId = 1, feedTitle = "A Blog")
        (20L..27L).forEach { server.add(it, "Busy $it", feedId = 2, feedTitle = "Example News") }
        sync.syncAll()
        // Fetched last time; this time the busy feed's newest five no longer include them.
        (28L..32L).forEach { server.add(it, "Busy $it", feedId = 2, feedTitle = "Example News") }

        server.readThere(10)
        server.readThere(23)
        sync.syncAll()

        assertEquals(ArticleState.SKIPPED, stateOf(source, "ttrss:10"))
        assertEquals(ArticleState.SKIPPED, stateOf(source, "ttrss:23"))
        assertEquals("it was read, there: not skipped", listOf(ArticleEnd.READ_ELSEWHERE, ArticleEnd.READ_ELSEWHERE), listOf(endingOf(source, "ttrss:10"), endingOf(source, "ttrss:23")))
        assertEquals(ArticleState.NEW, stateOf(source, "ttrss:11"))
        assertEquals("unread there, just not among the newest five", ArticleState.NEW, stateOf(source, "ttrss:24"))
        assertTrue("nothing written back to tt-rss", server.markedRead.isEmpty())
    }

    /** A star is a deliberate wish for the paper; a read in tt-rss may just be opening it. Nor does an unsent edition change. */
    @Test
    fun aStarredOrAlreadyPlannedArticleReadInTtrssStaysAsItIs() = runTest {
        val source = connect()
        server.add(10, "Starred", feedId = 1, feedTitle = "A Blog")
        server.add(11, "In an edition", feedId = 1, feedTitle = "A Blog")
        sync.syncAll()
        val byGuid = db.articles().allForSource(source.id).associateBy { it.guid }
        assertTrue(sources.setStarred(byGuid.getValue("ttrss:10").id, true))
        editionWith(source.id, "ttrss:11")
        db.articles().setState(listOf(byGuid.getValue("ttrss:11").id), ArticleState.IN_EDITION)

        server.readThere(10)
        server.readThere(11)
        sync.syncAll()

        assertEquals(ArticleState.NEW, stateOf(source, "ttrss:10"))
        assertTrue(db.articles().byId(byGuid.getValue("ttrss:10").id)!!.starredAt != null)
        assertEquals(ArticleState.IN_EDITION, stateOf(source, "ttrss:11"))
    }

    /** Marked unread on the laptop after it went out: back with the waiting ones here too. */
    @Test
    fun aDeliveredArticleMarkedUnreadInTtrssWaitsAgainHere() = runTest {
        val source = connect()
        server.add(10, "Sent", feedId = 1, feedTitle = "A Blog")
        sync.syncAll()
        val editionId = editionWith(source.id, "ttrss:10")
        tmp.newFile("sent.epub")
        db.editions().update(db.editions().byId(editionId)!!.copy(fileName = "sent.epub"))
        EditionRepository(db, tmp.root, Clock.fixed(now, ZoneOffset.UTC)).markDelivered(editionId)
        assertTrue(ttrss.syncRead(editionId))
        sync.syncAll()
        assertEquals("still delivered while tt-rss agrees", ArticleState.DELIVERED, stateOf(source, "ttrss:10"))

        server.unreadThere(10)
        sync.syncAll()

        assertEquals(ArticleState.NEW, stateOf(source, "ttrss:10"))
        assertEquals("not marked read again", listOf(10L), server.markedRead)
    }

    /** A change tt-rss answered OK to but didn't make isn't taken on trust: it's sent again, and not mistaken for a change made there. */
    @Test
    fun aChangeTtrssDidntTakeIsSentAgainAtTheNextSync() = runTest {
        val source = connect()
        server.add(10, "Read here", feedId = 1, feedTitle = "A Blog")
        sync.syncAll()
        val article = db.articles().allForSource(source.id).single()
        assertEquals(SourceRepository.Toggled.CHANGED, sources.toggleDone(article.id))

        server.ignoreUpdates = true
        sync.syncAll()
        assertEquals(ArticleState.DELIVERED, stateOf(source, "ttrss:10"))
        assertFalse(db.articles().byId(article.id)!!.reportedRead)

        server.ignoreUpdates = false
        sync.syncAll()
        assertEquals(listOf(10L, 10L), server.markedRead)
        assertTrue(db.articles().byId(article.id)!!.reportedRead)
        assertEquals(ArticleState.DELIVERED, stateOf(source, "ttrss:10"))
    }

    /** A read-back that fails confirms nothing: the change stays to be checked at the next sync. */
    @Test
    fun aChangeWhoseFeedCantBeReadBackIsntTakenAsConfirmed() = runTest {
        val source = connect()
        server.add(10, "Read here", feedId = 1, feedTitle = "A Blog")
        server.add(20, "Other", feedId = 2, feedTitle = "Example News")
        sync.syncAll()
        val article = db.articles().allForSource(source.id).single { it.guid == "ttrss:10" }
        assertEquals(SourceRepository.Toggled.CHANGED, sources.toggleDone(article.id))

        server.brokenFeed = 1
        sync.syncAll()
        assertFalse(db.articles().byId(article.id)!!.reportedRead)

        server.brokenFeed = null
        sync.syncAll()
        assertTrue(db.articles().byId(article.id)!!.reportedRead)
        assertEquals(ArticleState.DELIVERED, stateOf(source, "ttrss:10"))
    }

    /** One feed tt-rss can't serve neither makes its articles look read nor stops the others syncing. */
    @Test
    fun aFeedThatFailsToFetchDoesntMakeItsArticlesLookReadOrFailTheSync() = runTest {
        val source = connect()
        server.add(10, "One", feedId = 1, feedTitle = "A Blog")
        server.add(20, "Other", feedId = 2, feedTitle = "Example News")
        sync.syncAll()

        server.brokenFeed = 1
        server.add(21, "Newer", feedId = 2, feedTitle = "Example News")
        assertEquals(1, sync.syncAll().newArticles)

        assertEquals(ArticleState.NEW, stateOf(source, "ttrss:10"))
        assertNull(db.sources().byId(source.id)!!.lastError)
    }

    /** The delivery's own marking can land mid-sync, after the headlines showed the article unread: that isn't a change made in tt-rss. */
    @Test
    fun aDeliveryMarkedReadMidSyncIsntTakenForUnreadInTtrss() = runTest {
        val source = connect()
        server.add(10, "Sent", feedId = 1, feedTitle = "A Blog")
        server.add(11, "Other", feedId = 1, feedTitle = "A Blog")
        sync.syncAll()
        val article = db.articles().allForSource(source.id).single { it.guid == "ttrss:10" }
        db.articles().setDelivered(listOf(article.id))

        server.afterUnreadHeadlines = {
            server.readThere(10)
            kotlinx.coroutines.runBlocking { db.articles().setReportedRead(source.id, listOf("ttrss:10")) }
            server.afterUnreadHeadlines = null
        }
        sync.syncAll()

        assertEquals(ArticleState.DELIVERED, stateOf(source, "ttrss:10"))
    }

    /** Off: tt-rss and the app keep their own read and unread. */
    @Test
    fun withSyncOffNothingFlowsEitherWay() = runTest {
        val source = connect()
        ttrss.setMarkRead(source.id, false)
        server.add(10, "Read there", feedId = 1, feedTitle = "A Blog")
        server.add(11, "Read here", feedId = 1, feedTitle = "A Blog")
        sync.syncAll()
        assertEquals(SourceRepository.Toggled.CHANGED, sources.toggleDone(db.articles().allForSource(source.id).single { it.guid == "ttrss:11" }.id))

        server.readThere(10)
        server.ops.clear()
        sync.syncAll()

        assertEquals(ArticleState.NEW, stateOf(source, "ttrss:10"))
        assertFalse(server.ops.contains("updateArticle"))
    }

    @Test
    fun anArticleMarkedReadReachesTtrssEvenOncePushedOutOfItsFeedsFewNewestAndOnlyOnce() = runTest {
        val source = connect()
        server.add(10, "Read it", feedId = 1, feedTitle = "Example News")
        sync.syncAll()
        sources.toggleDone(db.articles().allForSource(source.id).single().id)
        (11L..16L).forEach { server.add(it, "Newer $it", feedId = 1, feedTitle = "Example News") }

        sync.syncAll()
        assertEquals(listOf(10L), server.markedRead)

        sync.syncAll()
        assertEquals("not sent again", listOf(10L), server.markedRead)
    }

    private val fresh = now.epochSecond

    /**
     * Each sync looks at every article since the last, read or not, so a feed read on the laptop
     * is still known to post; the first looks back over the newest few hundred.
     */
    @Test
    fun eachFeedsLastPostIsKnownReadOrNot() = runTest {
        val source = connect()
        server.feeds[7] = FakeTtrss.Feed("Quarterly Review", "https://quarterly.example/feed")
        server.feeds[8] = FakeTtrss.Feed("Example News", "https://news.example/feed")
        server.feeds[9] = FakeTtrss.Feed("Gone Quiet", "https://quiet.example/feed")
        val monthAgo = now.minus(Duration.ofDays(30))
        server.add(70, "An essay", feedId = 7, feedTitle = "Quarterly Review", updated = monthAgo.epochSecond)
        server.readThere(70)
        server.add(80, "Today's news", feedId = 8, feedTitle = "Example News", updated = fresh)

        sync.syncAll()

        suspend fun publication(key: String) = db.sources().allPublications().single { it.sourceId == source.id && it.key == key }
        assertEquals("read in tt-rss, still a post", monthAgo, publication("7").newestPostAt)
        assertEquals(now, publication("8").newestPostAt)
        assertNull("nothing left in tt-rss to date it by", publication("9").newestPostAt)
        assertEquals("watched from now", now, publication("9").watchedSince)

        // Later, the quiet one posts and it's read at once on the laptop: the next sync still sees it.
        val later = FeedSync(db, http, Clock.fixed(now.plus(Duration.ofDays(1)), ZoneOffset.UTC), Duration.ofDays(7), accounts)
        server.add(90, "Back again", feedId = 9, feedTitle = "Gone Quiet", updated = now.plus(Duration.ofHours(20)).epochSecond)
        server.readThere(90)
        later.syncAll()
        assertEquals(now.plus(Duration.ofHours(20)), publication("9").newestPostAt)
        assertEquals("only what's new is asked for", listOf<Long?>(null, 80L), server.postsAskedSince)
    }

    /**
     * Asked to, what the reader stars in tt-rss goes in the next edition, once: delivering it or
     * taking it out here leaves the star in tt-rss, and it isn't taken again. Stars already there
     * when the option was turned on are kept stars, not requests.
     */
    @Test
    fun aStarInTtrssGoesInTheNextEditionOnce() = runTest {
        val source = connect()
        server.add(5, "Kept for years", feedId = 1, feedTitle = "A Blog")
        server.readThere(5)
        server.starred += 5L
        ttrss.setTakeStars(source.id, true)
        sync.syncAll()
        assertNull("there before it was turned on", db.articles().allForSource(source.id).firstOrNull { it.guid == "ttrss:5" })

        // Starred on the laptop, long read there; and one waiting here unread already.
        server.add(6, "Read it on paper", feedId = 1, feedTitle = "A Blog")
        server.readThere(6)
        server.add(7, "Waiting", feedId = 2, feedTitle = "Example News")
        sync.syncAll()
        server.starred += listOf(6L, 7L)
        sync.syncAll()
        suspend fun article(guid: String) = db.articles().allForSource(source.id).single { it.guid == guid }
        assertEquals(now, article("ttrss:6").starredAt)
        assertEquals("<p>Text of Read it on paper.</p>", article("ttrss:6").feedHtml)
        assertEquals(now, article("ttrss:7").starredAt)

        // The reader changes their mind here: still starred there, it isn't taken again.
        db.articles().setStarred(article("ttrss:7").id, false, now)
        sync.syncAll()
        assertNull(article("ttrss:7").starredAt)

        // Unstarred there and starred again: asked for again.
        server.starred -= 7L
        sync.syncAll()
        server.starred += 7L
        sync.syncAll()
        assertEquals(now, article("ttrss:7").starredAt)
    }

    /** tt-rss lists stars by the article's date: a new star on an old article comes last, behind every kept one. */
    @Test
    fun aNewStarOnAnOldArticleIsFoundBehindManyKeptOnes() = runTest {
        val source = connect()
        (1L..1300L).forEach { server.add(it, "Article $it", feedId = 1, feedTitle = "A Blog"); server.readThere(it) }
        server.starred += (2L..1300L)
        ttrss.setTakeStars(source.id, true)
        sync.syncAll()
        server.starred += 1L
        sync.syncAll()
        assertEquals(listOf("ttrss:1"), db.articles().allForSource(source.id).filter { it.starredAt != null }.map { it.guid })
    }

    @Test
    fun aStarOnAnArticleInAnUnsentEditionGoesInOnceItComesBack() = runTest {
        val source = connect()
        ttrss.setTakeStars(source.id, true)
        server.add(7, "Waiting", feedId = 2, feedTitle = "Example News")
        sync.syncAll()
        // More held than one sync takes, and one that isn't: the held ones don't hold it up.
        (100L..159L).forEach { server.add(it, "In the edition $it", feedId = 3, feedTitle = "Busy") }
        db.articles().insertNew((100L..159L).map { ArticleEntity(sourceId = source.id, guid = "ttrss:$it", url = "https://news.example/$it", title = "In the edition $it") })
        db.openHelper.writableDatabase.execSQL("UPDATE articles SET state = 'IN_EDITION' WHERE guid = 'ttrss:7' OR guid LIKE 'ttrss:1__'")
        server.add(8, "Starred on the laptop", feedId = 1, feedTitle = "A Blog")
        server.readThere(8)
        server.starred += (100L..159L) + listOf(7L, 8L)
        sync.syncAll()
        suspend fun article(guid: String = "ttrss:7") = db.articles().allForSource(source.id).single { it.guid == guid }
        assertNull(article().starredAt)
        assertEquals(now, article("ttrss:8").starredAt)

        // The edition is marked as not sent: its articles wait again.
        db.openHelper.writableDatabase.execSQL("UPDATE articles SET state = 'NEW' WHERE guid = 'ttrss:7'")
        sync.syncAll()
        assertEquals(now, article().starredAt)
    }

    @Test
    fun aServerCanOnlyStarWhatWasStarred() = runTest {
        val source = connect()
        ttrss.setTakeStars(source.id, true)
        sync.syncAll()
        server.add(6, "Starred", feedId = 1, feedTitle = "A Blog")
        server.readThere(6)
        server.starred += 6L
        server.unaskedArticles += FakeTtrss.Item(66, "Never starred", feedId = 1, feedTitle = "A Blog")
        sync.syncAll()
        assertEquals(listOf("ttrss:6"), db.articles().allForSource(source.id).map { it.guid })
    }

    @Test
    fun starsStayInTtrssUnlessAskedAndTurningItOnAgainStartsFromThen() = runTest {
        val source = connect()
        server.add(6, "Starred there", feedId = 1, feedTitle = "A Blog")
        server.readThere(6)
        sync.syncAll()
        server.starred += 6L
        sync.syncAll()
        assertTrue("off by default", db.articles().allForSource(source.id).none { it.guid == "ttrss:6" })

        ttrss.setTakeStars(source.id, true)
        sync.syncAll()
        server.add(8, "Starred later", feedId = 1, feedTitle = "A Blog")
        server.readThere(8)
        server.starred += 8L
        ttrss.setTakeStars(source.id, false)
        sync.syncAll()
        ttrss.setTakeStars(source.id, true)
        sync.syncAll()
        sync.syncAll()
        assertTrue("starred while it was off", db.articles().allForSource(source.id).none { it.starredAt != null })
    }

    /** More arrived between two syncs than one look takes: the rest are looked at next time, not skipped. */
    @Test
    fun aLookCutShortGoesOnFromWhereItStopped() = runTest {
        val source = connect()
        server.feeds[7] = FakeTtrss.Feed("Quarterly Review", "https://quarterly.example/feed")
        server.feeds[9] = FakeTtrss.Feed("Weekly Notes", "https://weekly.example/feed")
        server.add(10, "Today's news", feedId = 8, feedTitle = "Example News", updated = fresh)
        sync.syncAll()

        // A week off: the weekly feed posted first, then a busy feed more than a look's worth, then the quarterly.
        val weekly = now.plus(Duration.ofHours(1))
        server.add(11, "This week", feedId = 9, feedTitle = "Weekly Notes", updated = weekly.epochSecond)
        (12L..1211L).forEach { server.add(it, "News $it", feedId = 8, feedTitle = "Example News", updated = fresh) }
        val quarterly = now.plus(Duration.ofHours(2))
        server.add(1212, "Autumn issue", feedId = 7, feedTitle = "Quarterly Review", updated = quarterly.epochSecond)
        val later = FeedSync(db, http, Clock.fixed(now.plus(Duration.ofDays(7)), ZoneOffset.UTC), Duration.ofDays(7), accounts)
        later.syncAll()
        later.syncAll()

        suspend fun publication(key: String) = db.sources().allPublications().single { it.sourceId == source.id && it.key == key }
        assertEquals(weekly, publication("9").newestPostAt)
        assertEquals(quarterly, publication("7").newestPostAt)
        assertEquals(listOf<Long?>(null, 10L, 1010L), server.postsAskedSince)
    }

    /**
     * Asked to, a feed's backlog of old unread articles is marked read as it arrives rather than
     * coming through the paper five at a time: marking the newest five read brings in the next.
     */
    @Test
    fun aNeverPickedFeedsOldBacklogDrainsWithoutReachingThePaper() = runTest {
        val source = connect()
        ttrss.setMarkExpiredRead(source.id, true)
        val monthAgo = now.minus(Duration.ofDays(30)).epochSecond
        (1L..8L).forEach { server.add(it, "Old $it", feedId = 1, feedTitle = "Slow Blog", updated = monthAgo) }
        server.add(20, "New today", feedId = 2, feedTitle = "Example News", updated = fresh)

        // Each sync reads the headlines before sending what was marked read, so a five takes two syncs.
        repeat(4) {
            sync.syncAll()
            assertEquals("only the new one ever waits", listOf("New today"), db.articles().allForSource(source.id).filter { it.state == ArticleState.NEW }.map { it.title })
        }
        assertEquals((1L..8L).toList(), server.markedRead.sorted())
    }

    /** One the reader marks unread keeps its week, however old: only arriving counts. */
    @Test
    fun anOldArticleMarkedUnreadHereStaysWaiting() = runTest {
        val source = connect()
        ttrss.setMarkExpiredRead(source.id, true)
        server.add(10, "An old essay", feedId = 1, feedTitle = "Slow Blog", updated = now.minus(Duration.ofDays(30)).epochSecond)
        sync.syncAll()
        val article = db.articles().allForSource(source.id).single()
        assertEquals(ArticleState.SKIPPED to ArticleEnd.EXPIRED, article.state to article.ending)

        sources.toggleDone(article.id)
        sync.syncAll()
        sync.syncAll()

        assertEquals(ArticleState.NEW, db.articles().byId(article.id)!!.state)
    }

    /** A paused account's articles expire as usual, rather than going out as read when it resumes. */
    @Test
    fun aPausedAccountsArticlesExpireAsUsual() = runTest {
        val source = connect()
        ttrss.setMarkExpiredRead(source.id, true)
        server.add(10, "Never picked", feedId = 1, feedTitle = "Example News", updated = fresh)
        sync.syncAll()
        sources.setLeftOut(source.id, true)
        FeedSync(db, http, Clock.fixed(now.plus(Duration.ofDays(8)), ZoneOffset.UTC), Duration.ofDays(7), accounts).syncAll()

        assertEquals(ArticleState.EXPIRED, db.articles().allForSource(source.id).single().state)
    }

    /** Asked to, an article that waited its week out here is read in tt-rss too; otherwise it stays unread there. */
    @Test
    fun anArticleThatExpiresHereIsMarkedReadInTtrssOnlyWhenAsked() = runTest {
        val source = connect()
        server.add(10, "Never picked", feedId = 1, feedTitle = "Example News", updated = fresh)
        sync.syncAll()
        val later = FeedSync(db, http, Clock.fixed(now.plus(Duration.ofDays(8)), ZoneOffset.UTC), Duration.ofDays(7), accounts)

        later.syncAll()
        later.syncAll()
        assertEquals(ArticleState.EXPIRED to ArticleEnd.EXPIRED, db.articles().allForSource(source.id).single().let { it.state to it.ending })
        assertTrue("left unread by default", server.markedRead.isEmpty())

        server.add(11, "Also never picked", feedId = 1, feedTitle = "Example News", updated = fresh)
        sync.syncAll()
        ttrss.setMarkExpiredRead(source.id, true)
        later.syncAll()
        assertEquals(ArticleState.SKIPPED, db.articles().allForSource(source.id).single { it.guid == "ttrss:11" }.state)
        assertEquals("read in tt-rss it may be, but here it expired: nobody read or skipped it", ArticleEnd.EXPIRED, endingOf(source, "ttrss:11"))
        later.syncAll()
        assertEquals("the one that expired since", listOf(11L), server.markedRead)
    }

    /** Only waiting out its week counts: a category change also expires articles, and those stay unread in tt-rss. */
    @Test
    fun articlesExpiredByAChangeOfCategoryStayUnreadInTtrss() = runTest {
        val source = connect()
        ttrss.setMarkExpiredRead(source.id, true)
        server.categories[5] = "Tech"
        server.add(11, "Recipe", feedId = 2, feedTitle = "Food", categoryId = 0, updated = fresh)
        sync.syncAll()
        val tech = (ttrss.categories() as TtrssRepository.Categories.Loaded).categories.single { it.title == "Tech" }
        ttrss.chooseCategory(source.id, tech)
        val later = FeedSync(db, http, Clock.fixed(now.plus(Duration.ofDays(8)), ZoneOffset.UTC), Duration.ofDays(7), accounts)

        later.syncAll()
        later.syncAll()

        assertEquals(ArticleState.EXPIRED, db.articles().allForSource(source.id).single().state)
        assertTrue(server.markedRead.isEmpty())
    }

    /** With read sync off, nothing reaches tt-rss, whatever the expiry switch says. */
    @Test
    fun anAccountNotSyncingReadStatusLeavesExpiredArticlesAlone() = runTest {
        val source = connect()
        ttrss.setMarkExpiredRead(source.id, true)
        ttrss.setMarkRead(source.id, false)
        server.add(10, "Never picked", feedId = 1, feedTitle = "Example News", updated = fresh)
        sync.syncAll()
        val later = FeedSync(db, http, Clock.fixed(now.plus(Duration.ofDays(8)), ZoneOffset.UTC), Duration.ofDays(7), accounts)

        later.syncAll()

        assertEquals(ArticleState.EXPIRED, db.articles().allForSource(source.id).single().state)
    }

    @Test
    fun anAccountSetToLeaveArticlesUnreadIsntToldWhatWasMarkedRead() = runTest {
        val source = connect()
        ttrss.setMarkRead(source.id, false)
        ttrss.setMarkExpiredRead(source.id, true)
        server.add(10, "Read it", feedId = 1, feedTitle = "Example News")
        server.add(11, "Skipped it", feedId = 1, feedTitle = "Example News")
        sync.syncAll()
        val (read, skipped) = db.articles().allForSource(source.id).sortedBy { it.guid }.map { it.id }
        sources.toggleDone(read)
        sources.skip(listOf(skipped))

        sync.syncAll()

        assertTrue(server.markedRead.isEmpty())
    }

    @Test
    fun aSourceSetToACategoryTakesOnlyItsArticles() = runTest {
        val source = connect()
        server.categories[5] = "Tech"
        server.add(10, "Gadget", feedId = 1, feedTitle = "Tech News", categoryId = 5)
        server.add(11, "Recipe", feedId = 2, feedTitle = "Food", categoryId = 0)

        val tech = (ttrss.categories() as TtrssRepository.Categories.Loaded).categories.single { it.title == "Tech" }
        ttrss.chooseCategory(source.id, tech)
        sync.syncAll()

        assertEquals(listOf("Gadget"), db.articles().allForSource(source.id).map { it.title })
        assertEquals("Tech", db.sources().byId(source.id)!!.ttrssCategoryTitle)
    }

    @Test
    fun choosingACategoryDropsArticlesWaitingFromBefore() = runTest {
        val source = connect()
        server.add(11, "Recipe", feedId = 2, feedTitle = "Food")
        sync.syncAll()
        val starred = db.articles().allForSource(source.id).single()
        server.add(12, "Soup", feedId = 2, feedTitle = "Food")
        sync.syncAll()
        sources.setStarred(starred.id, true)

        ttrss.chooseCategory(source.id, TtrssCategory(5, "Tech"))

        assertEquals("the reader's own star stays", listOf("Recipe"), db.articles().buildCandidates().map { it.title })
    }

    /** tt-rss answers a missing category with an empty list, which must not look like a quiet day. */
    @Test
    fun aCategoryThatsGoneIsReportedOnTheSource() = runTest {
        val source = connect()
        ttrss.chooseCategory(source.id, TtrssCategory(9, "Deleted"))

        assertEquals(1, sync.syncAll().failedSources)
        assertEquals(FeedSync.CATEGORY_GONE, db.sources().byId(source.id)!!.lastError)
    }

    @Test
    fun anAccountSetToLeaveArticlesUnreadIsntToldWhatWasDelivered() = runTest {
        val source = connect()
        ttrss.setMarkRead(source.id, false)
        server.add(10, "One", feedId = 1, feedTitle = "Example News")
        sync.syncAll()
        val editionId = editionWith(source.id, "ttrss:10")
        var enqueued = false
        EditionRepository(db, tmp.root, Clock.fixed(now, ZoneOffset.UTC), onTtrssChanged = { enqueued = true }).markDelivered(editionId)

        assertFalse(enqueued)
        assertTrue(ttrss.markRead(editionId))
        assertTrue(server.markedRead.isEmpty())
        assertEquals("already known, so not offered again", 0, sync.syncAll().newArticles)

        ttrss.signOut()
        connect()
        assertEquals("nor after connecting again", 0, sync.syncAll().newArticles)
    }

    @Test
    fun aFailedMarkReadIsNotedOnTheSourceAndRetried() = runTest {
        val source = connect()
        server.add(10, "One", feedId = 1, feedTitle = "Example News")
        sync.syncAll()
        val editionId = editionWith(source.id, "ttrss:10")
        db.articles().setDelivered(db.editions().articleIds(editionId))

        http.unreachable += server.apiUrl
        assertFalse("unreachable is worth retrying", ttrss.markRead(editionId))
        assertEquals("Sent articles weren't marked read in tt-rss. Couldn't reach tt-rss.", db.sources().byId(source.id)!!.serverNote)
        sync.syncAll()
        assertNotNull("a successful sync doesn't hide it", db.sources().byId(source.id)!!.serverNote)

        http.unreachable.clear()
        server.password = "changed"
        assertTrue("a rejected login won't fix itself", ttrss.markRead(editionId))
        assertTrue(server.markedRead.isEmpty())

    }

    /**
     * An edition marked as not sent puts its tt-rss articles back to unread, and a late retry of
     * the delivery's mark-read can't undo that.
     */
    @Test
    fun anEditionMarkedAsNotSentHasItsArticlesMarkedUnreadAgain() = runTest {
        val source = connect()
        server.add(10, "One", feedId = 1, feedTitle = "Example News")
        server.add(11, "Two", feedId = 1, feedTitle = "Example News")
        sync.syncAll()
        val editionId = editionWith(source.id, "ttrss:10", "ttrss:11")
        db.articles().setState(db.articles().allForSource(source.id).map { it.id }, ArticleState.IN_EDITION)
        tmp.newFile("tuesday.epub")
        db.editions().update(db.editions().byId(editionId)!!.copy(fileName = "tuesday.epub"))
        val editions = EditionRepository(db, tmp.root, Clock.fixed(now, ZoneOffset.UTC))
        editions.markDelivered(editionId)
        assertTrue(ttrss.syncRead(editionId))
        assertEquals(listOf(10L, 11L), server.markedRead.sorted())

        assertTrue(editions.markNotSent(editionId))
        http.unreachable += server.apiUrl
        assertFalse("unreachable is worth retrying", ttrss.syncRead(editionId))
        assertEquals(
            "Articles from an edition that wasn't sent weren't marked unread in tt-rss. Couldn't reach tt-rss.",
            db.sources().byId(source.id)!!.serverNote,
        )
        http.unreachable.clear()
        assertTrue(ttrss.syncRead(editionId))

        assertEquals(listOf(10L, 11L), server.markedUnread.sorted())
        assertEquals("not marked read again", 2, server.markedRead.size)
        assertNull(db.sources().byId(source.id)!!.serverNote)

        editions.markSent(editionId)
        assertTrue(ttrss.syncRead(editionId))
        assertEquals("sent again, read again", listOf(10L, 10L, 11L, 11L), server.markedRead.sorted())
    }

    @Test
    fun anEditionWithoutTtrssArticlesNeedsNothing() = runTest {
        val feed = sources.addFeed("https://blog.example/feed", "Blog")
        db.articles().insertNew(listOf(ArticleEntity(sourceId = feed, guid = "b1", url = "https://blog.example/b1", title = "B")))
        val editionId = editionWith(feed, "b1")
        server.ops.clear()
        assertTrue(ttrss.markRead(editionId))
        assertTrue(server.ops.isEmpty())
    }

    /**
     * A sent article is its edition's worker's to report, which waits so "Mark as not sent" can
     * come first. If the worker never told tt-rss (it gave up, or the app's work was cleared), a
     * sync long after the delivery tells it; one soon after leaves it to the worker.
     */
    @Test
    fun aSentArticleItsEditionsWorkerNeverReportedIsReportedByALaterSync() = runTest {
        val source = connect()
        server.add(10, "Sent", feedId = 1, feedTitle = "Example News")
        sync.syncAll()
        val editionId = editionWith(source.id, "ttrss:10")
        db.articles().setState(db.articles().allForSource(source.id).map { it.id }, ArticleState.IN_EDITION)
        EditionRepository(db, tmp.root, Clock.fixed(now, ZoneOffset.UTC)).markDelivered(editionId)
        // Newer posts fill the feed's few unread headlines, so the sync doesn't meet the sent one again.
        (20L..24L).forEach { server.add(it, "Newer $it", feedId = 1, feedTitle = "Example News") }

        sync.syncAll()
        assertEquals("the worker's, for now", emptyList<Long>(), server.markedRead)
        // The worker gave up and said so on the source.
        val note = "${FeedSync.SENT_NOT_READ} tt-rss couldn't be reached."
        db.sources().setServerNote(source.id, note)
        sync.syncAll()
        assertEquals("still true: the sent one hasn't been told", note, db.sources().byId(source.id)!!.serverNote)

        FeedSync(db, http, Clock.fixed(now.plus(Duration.ofHours(2)), ZoneOffset.UTC), Duration.ofDays(7), accounts).syncAll()
        assertEquals(listOf(10L), server.markedRead)
        assertTrue(db.articles().allForSource(source.id).single { it.guid == "ttrss:10" }.reportedRead)
        assertNull("told now, so the note is over", db.sources().byId(source.id)!!.serverNote)

        // A sync doesn't tell tt-rss about an unsent edition's articles, so that note isn't its to end.
        val unsent = "${FeedSync.UNSENT_NOT_UNREAD} tt-rss couldn't be reached."
        db.sources().setServerNote(source.id, unsent)
        FeedSync(db, http, Clock.fixed(now.plus(Duration.ofHours(3)), ZoneOffset.UTC), Duration.ofDays(7), accounts).syncAll()
        assertEquals(unsent, db.sources().byId(source.id)!!.serverNote)
    }

    /**
     * Only the last week's editions: read sync turned on after months off mustn't mark everything
     * sent in that time read in tt-rss.
     */
    @Test
    fun aSentArticleFromAnEditionOverAWeekOldIsntReportedByASync() = runTest {
        val source = connect()
        server.add(10, "Sent", feedId = 1, feedTitle = "Example News")
        sync.syncAll()
        val editionId = editionWith(source.id, "ttrss:10")
        db.articles().setState(db.articles().allForSource(source.id).map { it.id }, ArticleState.IN_EDITION)
        EditionRepository(db, tmp.root, Clock.fixed(now, ZoneOffset.UTC)).markDelivered(editionId)
        (20L..24L).forEach { server.add(it, "Newer $it", feedId = 1, feedTitle = "Example News") }

        FeedSync(db, http, Clock.fixed(now.plus(Duration.ofDays(8)), ZoneOffset.UTC), Duration.ofDays(30), accounts).syncAll()
        assertEquals(emptyList<Long>(), server.markedRead)
    }

    /** Deleted before its own marking ran, a sent edition has no rows left to go by: its articles are told one by one. */
    @Test
    fun aSentEditionDeletedBeforeTtrssWasToldStillGetsItsArticlesMarkedRead() = runTest {
        val source = connect()
        server.add(10, "Sent", feedId = 1, feedTitle = "Example News")
        server.add(11, "Sent too", feedId = 1, feedTitle = "Example News")
        sync.syncAll()
        val editionId = editionWith(source.id, "ttrss:10", "ttrss:11")
        db.articles().setState(db.articles().allForSource(source.id).map { it.id }, ArticleState.IN_EDITION)
        val told = mutableListOf<Long>()
        val editions = EditionRepository(db, tmp.root, Clock.fixed(now, ZoneOffset.UTC), onTtrssArticleChanged = { told += it })
        editions.markDelivered(editionId)

        assertTrue(editions.delete(editionId))
        assertTrue("the edition's own marking finds nothing now", ttrss.syncRead(editionId))
        assertEquals(emptyList<Long>(), server.markedRead)

        told.forEach { assertTrue(ttrss.syncArticleRead(it)) }
        assertEquals(setOf(10L, 11L), server.markedRead.toSet())
    }

    /** The delete has happened by the time tt-rss is to be told: failing to queue that mustn't fail the delete. */
    @Test
    fun aDeleteStillSucceedsWhenTheMarkingCantBeQueued() = runTest {
        val source = connect()
        server.add(10, "Sent", feedId = 1, feedTitle = "Example News")
        sync.syncAll()
        val editionId = editionWith(source.id, "ttrss:10")
        db.articles().setState(db.articles().allForSource(source.id).map { it.id }, ArticleState.IN_EDITION)
        val editions = EditionRepository(db, tmp.root, Clock.fixed(now, ZoneOffset.UTC), onTtrssArticleChanged = { error("no WorkManager") })
        editions.markDelivered(editionId)

        assertTrue(editions.delete(editionId))
        assertEquals(EditionStatus.DELETED, db.editions().byId(editionId)?.status)
    }

    /** Read sync turned on since: deleting an old sent edition mustn't mark its articles read in tt-rss now. */
    @Test
    fun deletingASentEditionOverAWeekOldTellsTtrssNothing() = runTest {
        val source = connect()
        server.add(10, "Sent", feedId = 1, feedTitle = "Example News")
        sync.syncAll()
        val editionId = editionWith(source.id, "ttrss:10")
        db.articles().setState(db.articles().allForSource(source.id).map { it.id }, ArticleState.IN_EDITION)
        EditionRepository(db, tmp.root, Clock.fixed(now, ZoneOffset.UTC)).markDelivered(editionId)
        val told = mutableListOf<Long>()

        assertTrue(EditionRepository(db, tmp.root, Clock.fixed(now.plus(Duration.ofDays(8)), ZoneOffset.UTC), onTtrssArticleChanged = { told += it }).delete(editionId))

        assertEquals(emptyList<Long>(), told)
    }

    private suspend fun editionWith(sourceId: Long, vararg guids: String): Long {
        val editionId = db.editions().insert(EditionEntity(title = "Tuesday", status = EditionStatus.READY))
        val articles = db.articles().allForSource(sourceId).filter { it.guid in guids }
        db.editions().insertArticles(articles.mapIndexed { i, a -> EditionArticleEntity(editionId = editionId, articleId = a.id, position = i, title = a.title, sourceTitle = "x", minutes = 1.0) })
        return editionId
    }

    @Test
    fun startingFreshCatchesUpTtrssAndLeavesWhatsWaitingHere() = runTest {
        val source = connect()
        db.articles().insertNew(listOf(ArticleEntity(sourceId = source.id, guid = "ttrss:1", url = "https://news.example/1", title = "Waiting")))

        assertNull(ttrss.startFresh(source.id))

        assertEquals(listOf(Triple(-4, false, "2week")), server.caughtUp)
        assertEquals(listOf("login", "catchupFeed", "logout"), server.ops.takeLast(3))
        assertEquals(ArticleState.NEW, db.articles().allForSource(source.id).single().state)
    }

    @Test
    fun startingFreshNeverReachesAServerTheSourceIsntFrom() = runTest {
        // The saved login moved to another server but this source stayed: its category id, or
        // "everything", would mean someone else's articles there.
        val source = connect()
        accounts.save(TtrssAccount("https://other.example/api/", "reader", "secret"))
        assertEquals(FeedSync.SIGN_IN_AGAIN, ttrss.startFresh(source.id))
        assertTrue(server.caughtUp.isEmpty())
    }

    @Test
    fun startingFreshKeepsToTheChosenCategory() = runTest {
        val source = connect()
        ttrss.chooseCategory(source.id, TtrssCategory(7, "Ideas"))
        assertNull(ttrss.startFresh(source.id))
        assertEquals(listOf(Triple(7, true, "2week")), server.caughtUp)
    }

    @Test
    fun anOldServerIsNotAsked() = runTest {
        val source = connect()
        server.apiLevel = 14
        assertEquals("Your tt-rss is too old for this. Update it, or use Mark as read in tt-rss itself.", ttrss.startFresh(source.id))
        assertTrue(server.caughtUp.isEmpty())
    }

    @Test
    fun aConnectTimeoutIsAConnectionProblemNotASlowServer() = runTest {
        // A switched-off VPN or a wrong address behind a firewall times out connecting.
        assertEquals("Couldn't reach tt-rss.", FeedSync.ttrssUnreachable(java.net.SocketTimeoutException("connect timed out")))
        assertEquals("tt-rss took too long to answer.", FeedSync.ttrssUnreachable(java.net.SocketTimeoutException("timeout")))
    }

    @Test
    fun startingFreshThatTimesOutDoesntPromiseARetry() = runTest {
        val source = connect()
        http.timingOut += server.apiUrl
        assertEquals("tt-rss took too long to answer. It may still be working through it: check in tt-rss before trying again.", ttrss.startFresh(source.id))
    }

    @Test
    fun startingFreshWithTtrssUnreachableSaysSo() = runTest {
        val source = connect()
        http.unreachable += server.apiUrl
        assertEquals("Couldn't reach tt-rss.", ttrss.startFresh(source.id))
    }

    @Test
    fun anEpisodesAudioIsKeptAndItsKindJudgedFeedByFeed() = runTest {
        val source = connect()
        val essay = (1..400).joinToString(" ") { "word$it" }
        server.unread += FakeTtrss.Item(1, "Episode 12: a guest", feedId = 7, feedTitle = "A Show", content = "<p>Our guest talks about trains.</p>", audio = "https://traffic.libsyn.com/ashow/12.mp3")
        server.unread += FakeTtrss.Item(2, "An essay", feedId = 7, feedTitle = "A Show", content = "<p>$essay</p>")
        server.unread += FakeTtrss.Item(3, "A post", feedId = 8, feedTitle = "A Blog")
        sync.sync(source)

        val byTitle = db.articles().buildCandidates().associateBy { it.title }
        with(byTitle.getValue("Episode 12: a guest")) {
            assertEquals("https://traffic.libsyn.com/ashow/12.mp3", audioUrl)
            assertEquals("audio/mpeg", audioType)
            assertNull("tt-rss's size for it was 0: unknown", audioBytes)
            assertEquals(EpisodeKind.NOTES, episodeKind)
        }
        assertEquals(EpisodeKind.ARTICLE, byTitle.getValue("An essay").episodeKind)
        assertEquals(EpisodeKind.ARTICLE, byTitle.getValue("A post").episodeKind)
        assertNull(byTitle.getValue("A post").audioUrl)
    }

    @Test
    fun aNarrationThatArrivesAloneFindsThePostItReads() = runTest {
        val source = connect()
        val letter = (1..1500).joinToString(" ") { "word$it" }
        server.unread += FakeTtrss.Item(1, "October 15", feedId = 7, feedTitle = "Letters", content = "<p>$letter</p>", link = "https://letters.example/october-15")
        sync.sync(source)
        // Read in tt-rss before its reading came out: the reading arrives on its own.
        server.unread.clear()
        server.unread += FakeTtrss.Item(
            2, "Corruption as a Driving Force", feedId = 7, feedTitle = "Letters",
            content = """<p>To read this letter, <a href="https://letters.example/october-15">click here</a>.</p>""", audio = "https://traffic.libsyn.com/letters/reading.mp3",
        )
        sync.sync(source)

        val byTitle = db.articles().buildCandidates().associateBy { it.title }
        val reading = byTitle.getValue("Corruption as a Driving Force")
        val written = byTitle.getValue("October 15")
        assertEquals(EpisodeKind.AUDIO_VERSION, reading.episodeKind)
        assertEquals(written.guid, reading.episodePair)
        assertEquals("the letter learns of its reading, and stays an article", reading.guid, written.episodePair)
        assertEquals(EpisodeKind.ARTICLE, written.episodeKind)
    }

    @Test
    fun aReadingOfAPostAlreadyPairedDoesntPairWithItOneWay() = runTest {
        val source = connect()
        val letter = (1..1500).joinToString(" ") { "word$it" }
        server.unread += FakeTtrss.Item(1, "October 15", feedId = 7, feedTitle = "Letters", content = "<p>$letter</p>", link = "https://letters.example/october-15")
        sync.sync(source)
        // Already paired with an earlier reading.
        db.articles().pairEpisode(source.id, "ttrss:1", "ttrss:0", EpisodeKind.ARTICLE)
        server.unread.clear()
        server.unread += FakeTtrss.Item(
            2, "Corruption as a Driving Force", feedId = 7, feedTitle = "Letters",
            content = """<p>To read this letter, <a href="https://letters.example/october-15">click here</a>.</p>""", audio = "https://traffic.libsyn.com/letters/reading.mp3",
        )
        sync.sync(source)

        val byTitle = db.articles().buildCandidates().associateBy { it.title }
        assertEquals(EpisodeKind.AUDIO_VERSION, byTitle.getValue("Corruption as a Driving Force").episodeKind)
        assertNull("its letter keeps its own pair, so this one names none", byTitle.getValue("Corruption as a Driving Force").episodePair)
        assertEquals("ttrss:0", byTitle.getValue("October 15").episodePair)
    }

    @Test
    fun aStarredEpisodeKeepsItsAudioAndIsJudged() = runTest {
        val source = connect()
        ttrss.setTakeStars(source.id, true)
        sync.syncAll()
        // Read in tt-rss, never synced here, then starred there.
        server.read += FakeTtrss.Item(9, "Episode 9: a guest", feedId = 7, feedTitle = "A Show", content = "<p>Our guest talks about trains.</p>", audio = "https://traffic.libsyn.com/ashow/9.mp3")
        server.starred += 9L
        sync.syncAll()

        val starred = db.articles().allForSource(source.id).single { it.guid == "ttrss:9" }
        assertEquals("https://traffic.libsyn.com/ashow/9.mp3", starred.audioUrl)
        assertEquals(EpisodeKind.NOTES, starred.episodeKind)
    }

    /** Every source's feeds left out of the paper, by key, whichever source holds them now. */
    private suspend fun leftOutKeys() = db.sources().all().flatMap { db.sources().leftOut(it.id) }.map { it.key }
}

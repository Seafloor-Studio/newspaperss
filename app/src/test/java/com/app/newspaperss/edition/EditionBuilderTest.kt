package com.app.newspaperss.edition

import com.app.newspaperss.core.extract.FullTextCheck
import com.app.newspaperss.core.extract.FullTextEvidence
import com.app.newspaperss.data.FeedChoice
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.app.newspaperss.core.epub.EpubImage
import com.app.newspaperss.core.extract.ArticleExtractor
import com.app.newspaperss.core.extract.ContentMode
import com.app.newspaperss.core.edition.Reflection
import com.app.newspaperss.testutil.FakeHttp
import com.app.newspaperss.data.ArticleEnd
import com.app.newspaperss.data.ArticleEntity
import com.app.newspaperss.data.ArticleState
import com.app.newspaperss.data.EditionArticleEntity
import com.app.newspaperss.data.EditionEntity
import com.app.newspaperss.data.EditionRepository
import com.app.newspaperss.data.EditionStatus
import com.app.newspaperss.data.SkipBatch
import com.app.newspaperss.data.PublicationEntity
import com.app.newspaperss.data.PaidOnlyCount
import com.app.newspaperss.data.ReadingListRepository
import com.app.newspaperss.data.SourceRepository
import com.app.newspaperss.delivery.EditionIntents
import com.app.newspaperss.delivery.KindleSend
import com.app.newspaperss.delivery.KindleSends
import com.app.newspaperss.testutil.DbRule
import com.app.newspaperss.testutil.TestApp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import com.app.newspaperss.data.EditionFinish
import com.app.newspaperss.data.RowLimits
import com.app.newspaperss.data.insertNew
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import kotlin.random.Random
import java.util.zip.ZipFile

@RunWith(AndroidJUnit4::class)
@Config(application = TestApp::class)
class EditionBuilderTest {
    @get:Rule val tmp = TemporaryFolder()

    @get:Rule val dbRule = DbRule()
    private val db = dbRule.db
    private val clock = Clock.fixed(Instant.parse("2026-09-29T06:30:00Z"), ZoneOffset.UTC)
    private val sources = SourceRepository(db, clock)
    private val unreadable = mutableSetOf<String>()
    private val broken = mutableSetOf<String>()
    private val content = ArticleContentProvider { a, _, _, _ ->
        if (a.guid in broken) throw IllegalStateException("parser crashed on ${a.url}")
        if (a.guid in unreadable) null else ArticleContent(a.title, null, "<p>${a.title} body</p>", wordCount = 2000)
    }
    private val builder by lazy { EditionBuilder(db, content, tmp.root, clock, { ZoneOffset.UTC }) }
    private val editions by lazy { EditionRepository(db, tmp.root, clock) }

    private suspend fun source(name: String, vararg guids: String): Long {
        val id = sources.addFeed("https://$name.example/feed", name)
        db.articles().insertNew(
            guids.mapIndexed { i, g ->
                ArticleEntity(
                    sourceId = id, guid = g, url = "https://$name.example/$g", title = "$name $g",
                    published = Instant.parse("2026-09-2${i}T00:00:00Z"),
                )
            },
        )
        return id
    }

    private fun stateOf(guid: String) = db.query("SELECT state FROM articles WHERE guid = ?", arrayOf(guid)).use { c ->
        c.moveToFirst(); ArticleState.valueOf(c.getString(0))
    }

    /** A row over the 2 MB window Android reads a row through fails every query that loads it. */
    @Test
    fun aPagesHugeTitleCantMakeTheEditionsContentsUnreadable() = runTest {
        source("a", "a1")
        // The title an edition shows is the page's own when the feed gives none.
        val huge = "語".repeat(1_000_000)
        val hostile = EditionBuilder(db, { _, _, _, _ -> ArticleContent(huge, null, "<p>Body</p>", wordCount = 2000) }, tmp.root, clock, { ZoneOffset.UTC })

        val built = hostile.build(EditionSettings()) as BuildResult.Built

        val contents = editions.observeContents(built.editionId).first()
        assertEquals(listOf(RowLimits.MAX_TITLE), contents.map { it.entry.title.length })
    }

    @Test
    fun aDeliveredEditionsTitleIsntReusedOnceDeleted() = runTest {
        // Send to Kindle drops a title it has seen.
        source("a", "a1")
        val first = builder.build(EditionSettings()) as BuildResult.Built
        editions.markDelivered(first.editionId)
        assertTrue(editions.delete(first.editionId))

        source("b", "b1")
        val second = builder.build(EditionSettings()) as BuildResult.Built

        assertEquals("Tuesday Morning Edition, Sep 29 (2)", db.editions().byId(second.editionId)!!.title)
    }

    @Test
    fun aDeletedEditionThatWasNeverSentGivesItsTitleToTheNextOne() = runTest {
        source("a", "a1")
        val first = builder.build(EditionSettings()) as BuildResult.Built
        assertTrue(editions.delete(first.editionId))

        val second = builder.build(EditionSettings()) as BuildResult.Built

        assertEquals("Tuesday Morning Edition, Sep 29", db.editions().byId(second.editionId)!!.title)
        assertTrue(editions.fileOf(db.editions().byId(second.editionId)!!) != null)
    }

    @Test
    fun anEditionReleasedAsNotSentKeepsItsTitleTakenOnceDeleted() = runTest {
        // Its file was here to send, and a share while a build runs isn't recorded.
        source("a", "a1")
        val first = builder.build(EditionSettings()) as BuildResult.Built
        source("b", "b1")
        val second = builder.build(EditionSettings()) as BuildResult.Built
        assertEquals(EditionStatus.FAILED, db.editions().byId(first.editionId)!!.status)
        assertTrue(editions.delete(first.editionId))
        assertTrue(editions.delete(second.editionId))

        val third = builder.build(EditionSettings()) as BuildResult.Built

        assertEquals("Tuesday Morning Edition, Sep 29 (2)", db.editions().byId(third.editionId)!!.title)
    }

    @Test
    fun anEditionMarkedNotSentKeepsItsTitleTakenOnceDeleted() = runTest {
        // It reached the Kindle's queue once, even if it never arrived.
        source("a", "a1")
        val first = builder.build(EditionSettings()) as BuildResult.Built
        editions.markDelivered(first.editionId)
        assertTrue(editions.markNotSent(first.editionId))
        assertTrue(editions.delete(first.editionId))

        val second = builder.build(EditionSettings()) as BuildResult.Built

        assertEquals("Tuesday Morning Edition, Sep 29 (2)", db.editions().byId(second.editionId)!!.title)
    }

    @Test
    fun anEditionDeletedWhileItWasGoingOutKeepsItsTitleTaken() = runTest {
        // A folder copy or a share sheet that finishes after the delete: the book went anyway.
        source("a", "a1")
        val first = builder.build(EditionSettings()) as BuildResult.Built
        assertTrue(editions.delete(first.editionId))
        editions.markDelivered(first.editionId)

        val second = builder.build(EditionSettings()) as BuildResult.Built

        assertEquals(EditionStatus.DELETED, db.editions().byId(first.editionId)!!.status)
        assertEquals("Tuesday Morning Edition, Sep 29 (2)", db.editions().byId(second.editionId)!!.title)
    }

    @Test
    fun aTimedEditionBuiltBeforeMidnightIsTitledForTheDayItsDue() = runTest {
        source("a", "a1")
        val lateMonday = EditionBuilder(db, content, tmp.root, Clock.fixed(Instant.parse("2026-09-28T23:40:00Z"), ZoneOffset.UTC), { ZoneOffset.UTC })

        val result = lateMonday.build(EditionSettings(), dueAt = Instant.parse("2026-09-29T00:10:00Z")) as BuildResult.Built

        assertEquals("Tuesday Evening Edition, Sep 29", db.editions().byId(result.editionId)!!.title)

        // Send to Kindle drops a document whose title it has already seen.
        source("b", "b1")
        val tuesdayEvening = EditionBuilder(db, content, tmp.root, Clock.fixed(Instant.parse("2026-09-29T20:00:00Z"), ZoneOffset.UTC), { ZoneOffset.UTC })
        val second = tuesdayEvening.build(EditionSettings()) as BuildResult.Built
        assertEquals("Tuesday Evening Edition, Sep 29 (2)", db.editions().byId(second.editionId)!!.title)
    }

    @Test
    fun pastItsDeadlineABuildGoesOutWithWhatItHas() = runTest {
        source("a", "a1")
        source("b", "b1")
        source("c", "c1")

        // Past the deadline from the start: one article, so there's a paper, then no more fetching.
        val result = builder.build(EditionSettings(minutes = 25, maxPerSource = 1, wordsPerMinute = 200), deadline = clock.instant()) as BuildResult.Built

        assertEquals(1, db.editions().byId(result.editionId)!!.articleCount)
        // The rest wait for the next edition.
        assertEquals(2, db.articles().buildCandidates().size)
    }

    @Test
    fun buildsAnEpubWithinTheBudgetTakingTurnsInSourceOrder() = runTest {
        source("a", "a1", "a2")
        source("b", "b1")
        source("c", "c1")

        val result = builder.build(EditionSettings(minutes = 25, maxPerSource = 1, wordsPerMinute = 200)) as BuildResult.Built

        val edition = db.editions().byId(result.editionId)!!
        assertEquals("Tuesday Morning Edition, Sep 29", edition.title)
        assertEquals(EditionStatus.READY, edition.status)
        assertEquals(3, edition.articleCount)
        val titles = editions.observeArticles(edition.id).first().map { it.title }
        assertEquals("the reading order is the sources' order", listOf("a a2", "b b1", "c c1"), titles)

        ZipFile(editions.fileOf(edition)!!).use { zip ->
            assertTrue(zip.entries().toList().any { it.name.endsWith(".xhtml") })
        }
        // Send to Kindle titles the book after the file it's given.
        assertEquals("Tuesday Morning Edition, Sep 29.epub", edition.fileName)
        assertEquals(ArticleState.IN_EDITION, stateOf("a2"))
        assertEquals("the second article of a capped source waits", ArticleState.NEW, stateOf("a1"))
    }

    /** A link saved after a feed brought it in: the saved copy is the one kept, so it goes first. */
    @Test
    fun aSavedLinkAlsoInAFeedKeepsItsPlaceAtTheFront() = runTest {
        source("c", "c1", "c2")
        source("a", "a1")
        ReadingListRepository(db, clock).save("https://c.example/c1", "Saved from c")

        val built = builder.build(EditionSettings(minutes = 25, maxPerSource = 1, wordsPerMinute = 200)) as BuildResult.Built
        assertEquals(listOf("Saved from c", "c c2", "a a1"), editions.observeArticles(built.editionId).first().map { it.title })
    }

    /**
     * Saved links were picked on purpose, like stars: they go first, oldest saved first, though the
     * reading list was in the last edition and the feeds weren't. Held to one by default, more
     * when there's room; held to the reader's own number when they set one.
     */
    @Test
    fun savedLinksGoFirstAndTheReadingListHasItsOwnNumber() = runTest {
        val list = ReadingListRepository(db, clock)
        list.save("https://saved.example/one", "Saved one")
        list.save("https://saved.example/two", "Saved two")
        val listId = list.sourceId()
        // The list was in yesterday's edition: by turns alone it would come last.
        list.save("https://saved.example/before", "Saved before")
        val before = db.articles().allForSource(listId).single { it.guid.endsWith("before") }
        val yesterday = db.editions().insert(EditionEntity(title = "Yesterday", createdAt = clock.instant().minus(Duration.ofDays(1)), status = EditionStatus.DELIVERED))
        db.editions().insertArticles(listOf(EditionArticleEntity(editionId = yesterday, articleId = before.id, position = 0, title = before.title, sourceTitle = "Your reading list", minutes = 1.0)))
        db.articles().setState(listOf(before.id), ArticleState.DELIVERED)
        source("a", "a1")
        source("b", "b1")

        suspend fun titles(minutes: Int): List<String> {
            val built = builder.build(EditionSettings(minutes = minutes, maxPerSource = 1, wordsPerMinute = 200)) as BuildResult.Built
            val titles = editions.observeArticles(built.editionId).first().map { it.title }
            editions.delete(built.editionId)
            return titles
        }

        assertEquals("first, and one by default", listOf("Saved one", "a a1", "b b1"), titles(25))
        // Taken last, it's placed beside the first: the book keeps a source's articles together.
        assertEquals("more when there's room", listOf("Saved one", "Saved two", "a a1", "b b1"), titles(35))
        sources.setMaxArticles(listId, PublicationEntity.OWN, 2)
        assertEquals("its own number", listOf("Saved one", "Saved two", "a a1"), titles(25))
    }

    /**
     * Six sources last featured on six different days, room for one: the one featured longest ago
     * has only an article that waits out its week before the next scheduled edition. Across draws
     * it always goes in; with the next edition only a day away its article would still wait, so
     * it's mixed like the rest.
     */
    @Test
    fun anArticleThatWouldExpireBeforeTheNextEditionKeepsItsSourcesTurn() = runTest {
        val ids = (0 until 6).map { i ->
            val id = sources.addFeed("https://s$i.example/feed", "s$i")
            db.articles().insertNew(listOf(ArticleEntity(sourceId = id, guid = "s$i-before", url = "https://s$i.example/before", title = "s$i before", discoveredAt = clock.instant().minus(Duration.ofDays(30)))))
            val article = db.articles().allForSource(id).single()
            val edition = db.editions().insert(EditionEntity(title = "Edition $i", createdAt = clock.instant().minus(Duration.ofDays(10L - i)), status = EditionStatus.DELIVERED))
            db.editions().insertArticles(listOf(EditionArticleEntity(editionId = edition, articleId = article.id, position = 0, title = article.title, sourceTitle = "s$i", minutes = 1.0)))
            db.articles().setState(listOf(article.id), ArticleState.DELIVERED)
            id
        }
        ids.forEachIndexed { i, id ->
            val found = if (i == 0) clock.instant().minus(Duration.ofDays(4)) else clock.instant().minus(Duration.ofHours(1))
            db.articles().insertNew(listOf(ArticleEntity(sourceId = id, guid = "s$i-now", url = "https://s$i.example/now", title = "s$i now", discoveredAt = found)))
        }
        suspend fun firsts(nextEdition: Instant) = (0 until 20).map { seed ->
            val built = EditionBuilder(db, content, tmp.root, clock, { ZoneOffset.UTC }, random = Random(seed))
                .build(EditionSettings(minutes = 1), nextEdition = nextEdition) as BuildResult.Built
            editions.observeArticles(built.editionId).first().map { it.title }.single()
        }.toSet()

        assertEquals("next edition in four days: its article would be gone", setOf("s0 now"), firsts(clock.instant().plus(Duration.ofDays(4))))
        assertTrue("next edition tomorrow: it can wait, and is mixed", firsts(clock.instant().plus(Duration.ofDays(1))).size > 1)
    }

    @Test
    fun theClosingPageAsksTheEditionsQuestion() = runTest {
        source("a", "a1")
        val first = (builder.build(EditionSettings()) as BuildResult.Built).editionId
        val question = Reflection.forEdition(first)

        val end = ZipFile(editions.fileOf(db.editions().byId(first)!!)!!).use { zip ->
            javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(zip.getInputStream(zip.getEntry("OEBPS/end.xhtml"))).documentElement.textContent
        }
        assertTrue(end.contains(question))
    }

    @Test
    fun theNextEditionStartsWithTheSourcesTheLastOneLeftOut() = runTest {
        for (name in listOf("a", "b", "c", "d")) source(name, "${name}1", "${name}2", "${name}3")
        val settings = EditionSettings(minutes = 15, maxPerSource = 1, wordsPerMinute = 200)
        fun sourcesOf(id: Long) = runBlocking { editions.observeArticles(id).first().map { it.title.substringBefore(' ') }.toSet() }

        val first = builder.build(settings) as BuildResult.Built
        editions.markDelivered(first.editionId)
        val second = builder.build(settings) as BuildResult.Built

        assertEquals(setOf("a", "b"), sourcesOf(first.editionId))
        assertEquals("not b and c, sliding by one", setOf("c", "d"), sourcesOf(second.editionId))
    }

    @Test
    fun eachTtrssFeedTakesItsOwnTurnAcrossEditions() = runTest {
        val account = sources.addTtrss("https://rss.example/api/")
        db.articles().insertNew(
            listOf("f1", "f2", "f3", "f4").flatMap { feed ->
                (1..2).map { n ->
                    ArticleEntity(
                        sourceId = account, guid = "ttrss:$feed$n", url = "https://$feed.example/$n", title = "$feed $n",
                        published = Instant.parse("2026-09-2${n}T00:00:00Z"), originId = feed, originTitle = feed,
                    )
                }
            },
        )
        val settings = EditionSettings(minutes = 15, maxPerSource = 1, wordsPerMinute = 200)
        fun feedsOf(id: Long) = runBlocking { editions.observeArticles(id).first().map { it.title.substringBefore(' ') }.toSet() }

        val first = builder.build(settings) as BuildResult.Built
        editions.markDelivered(first.editionId)
        val second = builder.build(settings) as BuildResult.Built

        assertEquals(2, feedsOf(first.editionId).size)
        assertTrue("the next edition takes the other two feeds", feedsOf(first.editionId).intersect(feedsOf(second.editionId)).isEmpty())
    }

    @Test
    fun aLeftOutTtrssFeedStaysOutUnlessStarred() = runTest {
        val account = sources.addTtrss("https://rss.example/api/")
        db.articles().insertNew(
            listOf("news", "essays").flatMap { feed ->
                (1..2).map { n -> ArticleEntity(sourceId = account, guid = "ttrss:$feed$n", url = "https://$feed.example/$n", title = "$feed $n", originId = feed, originTitle = feed) }
            },
        )
        val starred = db.articles().allForSource(account).single { it.guid == "ttrss:news2" }.id
        db.articles().setStarred(starred, true, clock.instant())
        sources.setFeedInPaper(account, FeedChoice("news", "news", inPaper = true), inPaper = false)

        val built = builder.build(EditionSettings(minutes = 120)) as BuildResult.Built

        val titles = editions.observeArticles(built.editionId).first().map { it.title }.toSet()
        assertEquals(setOf("news 2", "essays 1", "essays 2"), titles)
        assertEquals(ArticleState.EXPIRED, stateOf("ttrss:news1"))
    }

    @Test
    fun onlyLeftOutFeedsWaitingMeansNothingNewRatherThanAFailure() = runTest {
        val account = sources.addTtrss("https://rss.example/api/")
        db.articles().insertNew(listOf(ArticleEntity(sourceId = account, guid = "ttrss:1", url = "https://news.example/1", title = "news 1", originId = "news", originTitle = "news")))
        sources.setFeedInPaper(account, FeedChoice("news", "news", inPaper = true), inPaper = false)
        assertEquals(BuildResult.NothingNew, builder.build(EditionSettings()))
    }

    @Test
    fun aFeedMovedToTtrssStillGivesWhatItHoldsThoughPaused() = runTest {
        // Paused so it fetches nothing more; its star is still the reader asking for that article.
        val moved = source("a", "a1")
        db.articles().setStarred(idOf("a1"), true, clock.instant())
        sources.setLeftOut(moved, true)
        val stillPaused = source("b", "b1")
        sources.setLeftOut(stillPaused, true)
        val withMoved = EditionBuilder(db, content, tmp.root, clock, { ZoneOffset.UTC }, retiring = { setOf(moved) })

        val built = withMoved.build(EditionSettings()) as BuildResult.Built

        assertEquals(listOf("a a1"), editions.observeArticles(built.editionId).first().map { it.title })
    }

    @Test
    fun anEditionThatWasNeverSentDoesntCountAsTheirTurn() = runTest {
        for (name in listOf("a", "b", "c", "d")) source(name, "${name}1", "${name}2", "${name}3")
        val settings = EditionSettings(minutes = 15, maxPerSource = 1, wordsPerMinute = 200)
        fun sourcesOf(id: Long) = runBlocking { editions.observeArticles(id).first().map { it.title.substringBefore(' ') }.toSet() }

        val unsent = builder.build(settings) as BuildResult.Built
        val next = builder.build(settings) as BuildResult.Built

        assertEquals(sourcesOf(unsent.editionId), sourcesOf(next.editionId))
    }

    /** Never sent, but one of its articles was read or heard on the phone: that source had its turn. */
    @Test
    fun anArticleSentOnItsOwnFromAnUnsentEditionCountsAsItsSourcesTurn() = runTest {
        for (name in listOf("a", "b", "c", "d")) source(name, "${name}1", "${name}2", "${name}3")
        val settings = EditionSettings(minutes = 15, maxPerSource = 1, wordsPerMinute = 200)
        fun sourcesOf(id: Long) = runBlocking { editions.observeArticles(id).first().map { it.title.substringBefore(' ') }.toSet() }

        val unsent = builder.build(settings) as BuildResult.Built
        val heard = editions.observeArticles(unsent.editionId).first().first()
        assertTrue(editions.markFinished(unsent.editionId, heard.position))
        val next = builder.build(settings) as BuildResult.Built

        assertTrue(heard.title.substringBefore(' ') !in sourcesOf(next.editionId))
    }

    @Test
    fun aStarredArticleDoesntUseUpItsSourcesTurn() = runTest {
        val a = source("a", "a1")
        val d = source("d", "d1", "d2")
        editions.setStarred(db.query("SELECT id FROM articles WHERE guid = 'd1'", null).use { it.moveToFirst(); it.getLong(0) }, true)

        val first = builder.build(EditionSettings(minutes = 15, maxPerSource = 1, wordsPerMinute = 200)) as BuildResult.Built
        editions.markDelivered(first.editionId)

        // d went in by its star; its own turn, for d2, still counts as never taken.
        assertEquals(listOf(a), db.editions().lastFeatured().map { it.sourceId })
        assertTrue(d !in db.editions().lastFeatured().map { it.sourceId })
    }

    /** A source's page names the edition holding an article, then the day it went out. */
    @Test
    fun anArticlesHistoryNamesItsUnsentEditionThenWhenItWentOut() = runTest {
        val id = source("a", "a1")
        val built = builder.build(EditionSettings()) as BuildResult.Built
        val title = db.editions().byId(built.editionId)!!.title

        val planned = sources.observeHistory(id).first().getValue(idOf("a1"))
        assertEquals(title, planned.editionTitle)
        assertNull(planned.sentAt)

        editions.markDelivered(built.editionId)
        val sent = sources.observeHistory(id).first().getValue(idOf("a1"))
        assertEquals(clock.instant(), sent.sentAt)
        assertNull(sent.editionTitle)
    }

    /** Starred from a sent edition that's then marked not sent, an article is in two unsent ones: name the newer. */
    @Test
    fun anArticleInTwoUnsentEditionsNamesTheNewer() = runTest {
        val id = source("a", "a1")
        val first = builder.build(EditionSettings()) as BuildResult.Built
        editions.markDelivered(first.editionId)
        editions.setStarred(idOf("a1"), true)
        val second = builder.build(EditionSettings()) as BuildResult.Built
        assertTrue(editions.markNotSent(first.editionId))

        assertEquals(db.editions().byId(second.editionId)!!.title, sources.observeHistory(id).first().getValue(idOf("a1")).editionTitle)
    }

    @Test
    fun articlesAreOnlyUsedUpOnceDelivered() = runTest {
        source("a", "a1")
        val first = builder.build(EditionSettings()) as BuildResult.Built
        assertEquals(ArticleState.IN_EDITION, stateOf("a1"))

        editions.markDelivered(first.editionId)
        assertEquals(ArticleState.DELIVERED, stateOf("a1"))
        assertEquals(EditionStatus.DELIVERED, db.editions().byId(first.editionId)!!.status)
        assertEquals(BuildResult.NothingNew, builder.build(EditionSettings()))
    }

    @Test
    fun anEditionNeverSentGivesItsArticlesToTheNextOne() = runTest {
        source("a", "a1")
        val first = builder.build(EditionSettings()) as BuildResult.Built
        source("b", "b1")

        val second = builder.build(EditionSettings(maxPerSource = 5)) as BuildResult.Built

        assertEquals(EditionStatus.FAILED, db.editions().byId(first.editionId)!!.status)
        val titles = editions.observeArticles(second.editionId).first().map { it.title }.toSet()
        assertEquals(setOf("a a1", "b b1"), titles)
        assertEquals("Tuesday Morning Edition, Sep 29 (2)", db.editions().byId(second.editionId)!!.title)
    }

    @Test
    fun unreadableArticlesAreSkippedAndAnAllUnreadableEditionFails() = runTest {
        source("a", "a1", "a2")
        unreadable += "a2"
        val built = builder.build(EditionSettings(maxPerSource = 5)) as BuildResult.Built
        assertEquals(listOf("a a1"), editions.observeArticles(built.editionId).first().map { it.title })

        unreadable += "b1"
        source("b", "b1")
        db.articles().setState(listOf(db.articles().buildCandidates().first { it.guid == "a2" }.id), ArticleState.SKIPPED)
        editions.markDelivered(built.editionId)
        val failed = builder.build(EditionSettings()) as BuildResult.Failed
        assertEquals(EditionStatus.FAILED, db.editions().byId(failed.editionId)!!.status)
        assertEquals(ArticleState.NEW, stateOf("b1"))
    }

    @Test
    fun aSourcesOwnCapIsAHardLimitWhereTheEditionsGivesWay() = runTest {
        val a = source("a", "a1", "a2", "a3")
        source("b", "b1", "b2")
        sources.setMaxArticles(a, PublicationEntity.OWN, 2)

        val built = builder.build(EditionSettings(minutes = 600, maxPerSource = 1)) as BuildResult.Built

        val titles = editions.observeArticles(built.editionId).first().map { it.title }
        assertEquals("a's own cap of 2 holds with room left", 2, titles.count { it.startsWith("a ") })
        assertEquals("the edition's cap of 1 gives way when there's room", 2, titles.count { it.startsWith("b ") })
    }

    @Test
    fun aLinkInTwoSourcesGoesInOnce() = runTest {
        source("a", "a1")
        val b = sources.addFeed("https://b.example/feed", "b")
        db.articles().insertNew(listOf(ArticleEntity(sourceId = b, guid = "b-copy", url = "https://a.example/a1", title = "b copy")))

        val built = builder.build(EditionSettings(maxPerSource = 5)) as BuildResult.Built

        assertEquals(1, editions.observeArticles(built.editionId).first().size)
    }

    /**
     * A source left out while its articles sat in an unsent edition: when that edition is let go,
     * for a newer one or by deleting it, they don't come back to wait where no edition will take
     * them. A starred one stays, and the other source's articles go back as before.
     */
    @Test
    fun anEditionLetGoExpiresWhatBelongsToASourceLeftOutSince() = runTest {
        val a = source("a", "a1", "a2")
        source("b", "b1")
        // Starred before the edition: one in an unsent edition can't be starred.
        db.articles().setStarred(idOf("a2"), true, clock.instant())
        val first = builder.build(EditionSettings()) as BuildResult.Built
        sources.setLeftOut(a, true)
        assertEquals("held by the edition, so leaving out didn't reach it", ArticleState.IN_EDITION, db.articles().byId(idOf("a1"))!!.state)
        source("c", "c1")

        val second = builder.build(EditionSettings()) as BuildResult.Built

        assertEquals(ArticleState.EXPIRED, db.articles().byId(idOf("a1"))!!.state)
        val taken = editions.observeArticles(second.editionId).first().map { it.title }.toSet()
        assertEquals("the other source's article and the star go in the next edition", setOf("a a2", "b b1", "c c1"), taken)
        assertTrue(first.editionId != second.editionId)
    }

    @Test
    fun deletingAnUnsentEditionExpiresWhatBelongsToASourceLeftOutSince() = runTest {
        val a = source("a", "a1", "a2")
        source("b", "b1")
        db.articles().setStarred(idOf("a2"), true, clock.instant())
        val built = builder.build(EditionSettings()) as BuildResult.Built
        sources.setLeftOut(a, true)

        assertTrue(editions.delete(built.editionId))

        assertEquals(ArticleState.EXPIRED, db.articles().byId(idOf("a1"))!!.state)
        assertEquals("a starred one is the reader's, and still goes in the paper", ArticleState.NEW, db.articles().byId(idOf("a2"))!!.state)
        assertEquals(ArticleState.NEW, db.articles().byId(idOf("b1"))!!.state)
    }

    /** One feed of a tt-rss account left out since: only its articles go, not the account's other feeds'. */
    @Test
    fun deletingAnUnsentEditionExpiresWhatBelongsToATtrssFeedLeftOutSince() = runTest {
        val account = sources.addTtrss("https://rss.example/api/")
        db.articles().insertNew(
            listOf("news", "essays").map { feed ->
                ArticleEntity(sourceId = account, guid = "ttrss:$feed", url = "https://$feed.example/1", title = "$feed 1", originId = feed, originTitle = feed)
            },
        )
        val built = builder.build(EditionSettings()) as BuildResult.Built
        sources.setFeedInPaper(account, FeedChoice("news", "news", inPaper = true), inPaper = false)

        assertTrue(editions.delete(built.editionId))

        assertEquals(ArticleState.EXPIRED, db.articles().byId(idOf("ttrss:news"))!!.state)
        assertEquals(ArticleState.NEW, db.articles().byId(idOf("ttrss:essays"))!!.state)
    }

    /** A phone feed moved to tt-rss is paused but still in the paper: what an edition gives back to it waits. */
    @Test
    fun anEditionLetGoKeepsWhatBelongsToAFeedMovedToTtrss() = runTest {
        val a = source("a", "a1")
        val moved = EditionRepository(db, tmp.root, clock, retiring = { setOf(a) })
        val built = builder.build(EditionSettings()) as BuildResult.Built
        db.sources().setPaused(a, true)

        assertTrue(moved.delete(built.editionId))

        assertEquals(ArticleState.NEW, db.articles().byId(idOf("a1"))!!.state)
    }

    @Test
    fun pausedSourcesAreLeftOut() = runTest {
        val id = source("a", "a1")
        sources.setLeftOut(id, true)
        assertEquals(BuildResult.NothingNew, builder.build(EditionSettings()))
    }

    private suspend fun idOf(guid: String) = db.query("SELECT id FROM articles WHERE guid = ?", arrayOf(guid)).use { c -> c.moveToFirst(); c.getLong(0) }

    private suspend fun starredAt(guid: String) = db.articles().byId(idOf(guid))!!.starredAt

    @Test
    fun aStarredDeliveredArticleComesBackAndLosesItsStarOnceDeliveredAgain() = runTest {
        source("a", "a1", "a2")
        val first = builder.build(EditionSettings(minutes = 5)) as BuildResult.Built
        editions.markDelivered(first.editionId)
        val delivered = db.editions().articleIds(first.editionId)
        assertTrue(editions.setStarred(delivered.single(), true))

        val second = builder.build(EditionSettings(minutes = 5)) as BuildResult.Built
        assertEquals("the star takes a's one slot ahead of its waiting article", delivered, db.editions().articleIds(second.editionId))
        assertTrue("the edition remembers it went in starred", editions.observeContents(second.editionId).first().single().entry.starred)
        editions.markDelivered(second.editionId)
        assertEquals(ArticleState.DELIVERED, db.articles().byId(delivered.single())!!.state)
        assertEquals(null, db.articles().byId(delivered.single())!!.starredAt)
    }

    @Test
    fun anArticleInAnUnsentEditionCantBeStarredOrUnstarred() = runTest {
        source("a", "a1")
        editions.setStarred(idOf("a1"), true)
        builder.build(EditionSettings()) as BuildResult.Built

        assertFalse(editions.setStarred(idOf("a1"), false))
        assertTrue(starredAt("a1") != null)
    }

    @Test
    fun anEditionNeverSentGivesBackItsStarsAndADeliveredLinkGoesBackToDelivered() = runTest {
        source("a", "a1", "a2")
        val first = builder.build(EditionSettings(minutes = 5)) as BuildResult.Built
        editions.markDelivered(first.editionId)
        editions.setStarred(idOf("a2"), true)
        editions.setStarred(idOf("a1"), true)
        val unsent = builder.build(EditionSettings(maxPerSource = 5)) as BuildResult.Built
        assertEquals(2, db.editions().articleIds(unsent.editionId).size)

        editions.delete(unsent.editionId)

        assertEquals("delivered before, so delivered again rather than waiting", ArticleState.DELIVERED, stateOf("a2"))
        assertEquals(ArticleState.NEW, stateOf("a1"))
        assertTrue(starredAt("a1") != null && starredAt("a2") != null)
        editions.setStarred(idOf("a2"), false)
        assertEquals(ArticleState.DELIVERED, stateOf("a2"))
    }

    @Test
    fun whenALinkWaitsInTwoSourcesTheStarredCopyGoesIn() = runTest {
        source("a", "a1")
        val b = sources.addFeed("https://b.example/feed", "b")
        db.articles().insertNew(listOf(ArticleEntity(sourceId = b, guid = "b-copy", url = "https://a.example/a1", title = "b copy")))
        editions.setStarred(idOf("b-copy"), true)

        val built = builder.build(EditionSettings(maxPerSource = 5)) as BuildResult.Built

        assertEquals(listOf("b copy"), editions.observeArticles(built.editionId).first().map { it.title })
    }

    @Test
    fun starringAnotherSourcesCopyOfALinkInAnUnsentEditionDoesntSendItTwice() = runTest {
        source("a", "a1")
        val b = sources.addFeed("https://b.example/feed", "b")
        val unsent = builder.build(EditionSettings()) as BuildResult.Built
        db.articles().insertNew(listOf(ArticleEntity(sourceId = b, guid = "b-copy", url = "https://a.example/a1", title = "b copy")))
        editions.setStarred(idOf("b-copy"), true)

        editions.markDelivered(unsent.editionId)

        assertEquals(ArticleState.DELIVERED, stateOf("b-copy"))
        assertEquals(null, starredAt("b-copy"))
        assertEquals(BuildResult.NothingNew, builder.build(EditionSettings()))
    }

    /** A sent article starred again goes in the next edition; if that one is never sent, it's sent as before, not just "done". */
    @Test
    fun anArticleStarredFromSentIsSentAgainOnceItsNewEditionIsLetGo() = runTest {
        source("a", "a1")
        val first = builder.build(EditionSettings()) as BuildResult.Built
        editions.markDelivered(first.editionId)
        editions.setStarred(idOf("a1"), true)
        val second = builder.build(EditionSettings()) as BuildResult.Built
        assertEquals(ArticleState.IN_EDITION, stateOf("a1"))
        // Skipped in it and put back: what's done to it there doesn't change how it had ended.
        assertEquals(1, sources.undoSkip(sources.skip(listOf(idOf("a1"))).marked))

        editions.delete(second.editionId)

        assertEquals(ArticleState.DELIVERED to ArticleEnd.SENT, db.articles().byId(idOf("a1"))!!.let { it.state to it.ending })
    }

    @Test
    fun marksAndUnstarsDuringABuildWaitSoTheBookAndTheArticlesAgree() = runTest {
        source("a", "a1")
        source("b", "b1")
        editions.setStarred(idOf("b1"), true)
        var markedDuringBuild: SkipBatch? = null
        var unstarredDuringBuild: Boolean? = null
        val meddling = ArticleContentProvider { a, _, _, _ ->
            if (a.guid == "a1") {
                markedDuringBuild = sources.skip(listOf(a.id))
                unstarredDuringBuild = sources.setStarred(idOf("b1"), false)
            }
            ArticleContent(a.title, null, "<p>${a.title}</p>", wordCount = 200)
        }
        val built = EditionBuilder(db, meddling, tmp.root, clock, { ZoneOffset.UTC }).build(EditionSettings(maxPerSource = 5)) as BuildResult.Built

        assertEquals(SkipBatch(emptyList(), heldBack = 1), markedDuringBuild)
        assertEquals(false, unstarredDuringBuild)
        assertEquals(2, db.editions().articleIds(built.editionId).size)
        assertEquals(ArticleState.IN_EDITION, stateOf("a1"))
        assertTrue("still starred, as the edition says", starredAt("b1") != null)

        editions.delete(built.editionId)
        assertEquals("allowed again once the build is over", 1, sources.skip(listOf(idOf("a1"))).marked.size)
    }

    @Test
    fun aBuildWithNothingToPickLeavesNoEditionBehindToHoldTheButtons() = runTest {
        assertEquals(BuildResult.NothingNew, builder.build(EditionSettings()))
        assertEquals(0, EditionStatus.entries.sumOf { db.editions().withStatus(it).size })
        assertFalse(editions.observeBuilding().first())
    }

    @Test
    fun aBuildLeftBehindByACrashStopsHoldingTheButtonsAfterTwoHours() = runTest {
        db.editions().insert(EditionEntity(title = "Crashed", createdAt = clock.instant().minus(Duration.ofHours(3))))
        assertFalse(editions.observeBuilding().first())
        db.editions().insert(EditionEntity(title = "Running", createdAt = clock.instant().minusSeconds(60)))
        assertTrue(editions.observeBuilding().first())
    }

    @Test
    fun aReSavedLinkThatWasDeliveredBeforeGoesBackToWaitingIfItsEditionIsNeverSent() = runTest {
        val list = ReadingListRepository(db)
        list.save("https://saved.example/1")
        editions.markDelivered((builder.build(EditionSettings()) as BuildResult.Built).editionId)
        // Saved again after going out, as a new row (the old one removed from the list).
        db.articles().delete(idOf("https://saved.example/1"))
        list.save("https://saved.example/1")

        val unsent = builder.build(EditionSettings()) as BuildResult.Built
        editions.delete(unsent.editionId)

        assertEquals(ArticleState.NEW, stateOf("https://saved.example/1"))
    }

    @Test
    fun aStarredArticleThatWasMarkedReadIsStillMarkedReadIfItsEditionIsNeverSentAndItsUnstarred() = runTest {
        source("a", "a1")
        sources.skip(listOf(idOf("a1")))
        editions.setStarred(idOf("a1"), true)
        val unsent = builder.build(EditionSettings()) as BuildResult.Built

        editions.delete(unsent.editionId)
        assertEquals(ArticleState.SKIPPED, stateOf("a1"))
        assertTrue(starredAt("a1") != null)
        editions.setStarred(idOf("a1"), false)

        assertEquals(ArticleState.SKIPPED, stateOf("a1"))
        assertEquals(BuildResult.NothingNew, builder.build(EditionSettings()))
    }

    @Test
    fun aLinkStarredInTwoSourcesCountsOnceOnToday() = runTest {
        source("a", "a1")
        val b = sources.addFeed("https://b.example/feed", "b")
        db.articles().insertNew(listOf(ArticleEntity(sourceId = b, guid = "b-copy", url = "https://a.example/a1", title = "b copy")))
        editions.setStarred(idOf("a1"), true)
        editions.setStarred(idOf("b-copy"), true)

        assertEquals(1, editions.observeStarredWaiting().first())
    }

    @Test
    fun aSourceLeftOutGivesOnlyItsStarsAndLetsGoOfWhatWaited() = runTest {
        val a = source("a", "a1", "a2")
        source("b", "b1")
        editions.setStarred(idOf("a1"), true)
        sources.setLeftOut(a, true)
        assertEquals("a star is the reader asking for it, left out or not", 1, editions.observeStarredWaiting().first())
        assertEquals("nothing sits waiting to expire unread", ArticleState.EXPIRED, db.articles().byId(idOf("a2"))!!.state)

        val built = builder.build(EditionSettings(maxPerSource = 5)) as BuildResult.Built

        assertEquals(setOf("a a1", "b b1"), editions.observeArticles(built.editionId).first().map { it.title }.toSet())
    }

    /** Left out with the flag alone (as an older version's pause left it): what waits stays put and out of the paper. */
    @Test
    fun aSourceLeftOutIsPassedOverByTheBuild() = runTest {
        val a = source("a", "a1")
        source("b", "b1")
        db.sources().setPaused(a, true)

        val built = builder.build(EditionSettings(maxPerSource = 5)) as BuildResult.Built

        assertEquals(listOf("b b1"), editions.observeArticles(built.editionId).first().map { it.title })
        assertEquals(ArticleState.NEW, db.articles().byId(idOf("a1"))!!.state)
    }

    @Test
    fun starsThatDontFitWaitAndAreCountedOnToday() = runTest {
        source("a", "a1", "a2", "a3")
        listOf("a1", "a2", "a3").forEach { editions.setStarred(idOf(it), true) }

        builder.build(EditionSettings(minutes = 5, maxPerSource = 5, wordsPerMinute = 200)) as BuildResult.Built

        assertEquals("one 10-minute article fills a 5-minute paper", 2, editions.observeStarredWaiting().first())
    }

    @Test
    fun removingASourceTakesItsStarsWithIt() = runTest {
        val a = source("a", "a1")
        editions.setStarred(idOf("a1"), true)
        sources.remove(db.sources().byId(a)!!)
        assertEquals(0, editions.observeStarredWaiting().first())
    }

    @Test
    fun anArticleMarkedReadIsNeverPickedUntilUndone() = runTest {
        source("a", "a1")
        val marked = sources.skip(listOf(idOf("a1"))).marked.single()
        assertEquals(BuildResult.NothingNew, builder.build(EditionSettings()))

        assertTrue(sources.undoSkip(marked))
        assertTrue(builder.build(EditionSettings()) is BuildResult.Built)
    }

    @Test
    fun eachArticlesLanguageReachesTheBook() = runTest {
        source("a", "a1")
        val french = ArticleContentProvider { a, _, _, _ -> ArticleContent(a.title, null, "<p>Bonjour</p>", wordCount = 238, language = "fr") }
        val built = EditionBuilder(db, french, tmp.root, clock, { ZoneOffset.UTC }).build(EditionSettings()) as BuildResult.Built

        ZipFile(editions.fileOf(db.editions().byId(built.editionId)!!)!!).use { zip ->
            val chapter = String(zip.getInputStream(zip.getEntry("OEBPS/article-001.xhtml")).readBytes())
            assertTrue(chapter, "<div class=\"article-body\" xml:lang=\"fr\" lang=\"fr\">" in chapter)
        }
    }

    @Test
    fun imagesPastTheEditionBudgetAreLeftOutInReadingOrder() = runTest {
        source("a", "a1", "a2")
        val withImage = ArticleContentProvider { a, _, _, _ ->
            val href = "images/a${a.id}-1.jpg"
            ArticleContent(
                a.title, null, "<p>${a.title}</p><figure><img src=\"$href\"/><figcaption>${a.guid} caption</figcaption></figure>",
                wordCount = 238, images = listOf(EpubImage(href, "image/jpeg", ByteArray(60))),
            )
        }
        val built = EditionBuilder(db, withImage, tmp.root, clock, { ZoneOffset.UTC }, imageBudgetBytes = 100)
            .build(EditionSettings(maxPerSource = 5)) as BuildResult.Built

        val edition = db.editions().byId(built.editionId)!!
        ZipFile(editions.fileOf(edition)!!).use { zip ->
            val names = zip.entries().toList().map { it.name }
            assertEquals(1, names.count { it.startsWith("OEBPS/images/") })
            val chapters = zip.entries().toList().filter { it.name.endsWith(".xhtml") }
                .map { String(zip.getInputStream(it).readBytes()) }
            assertEquals("only the first article in reading order keeps its image", 1, chapters.count { "<img" in it })
            assertEquals(1, chapters.count { "caption</figcaption>" in it })
        }
    }

    @Test
    fun theCoverShowsTheEditionInReadingOrderAndGoesIntoTheEpub() = runTest {
        source("a", "a1")
        source("b", "b1")
        source("c", "c1")
        val coverBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1)
        var drawn: CoverInfo? = null
        val built = EditionBuilder(db, content, tmp.root, clock, { ZoneOffset.UTC }) { info ->
            drawn = info
            EpubImage("images/cover.jpg", "image/jpeg", coverBytes)
        }.build(EditionSettings(maxPerSource = 5, wordsPerMinute = 200)) as BuildResult.Built

        val edition = db.editions().byId(built.editionId)!!
        val info = drawn!!
        assertEquals(java.time.LocalDate.of(2026, 9, 29), info.date)
        assertEquals(listOf(CoverHeadline("a a1", "a"), CoverHeadline("b b1", "b"), CoverHeadline("c c1", "c")), info.headlines)
        assertEquals(3, info.articleCount)
        assertEquals(edition.minutes, info.minutes, 0.001)
        ZipFile(editions.fileOf(edition)!!).use { zip ->
            assertTrue(zip.getInputStream(zip.getEntry("OEBPS/images/cover.jpg")).readBytes().contentEquals(coverBytes))
            val opf = String(zip.getInputStream(zip.getEntry("OEBPS/content.opf")).readBytes())
            assertTrue(opf.contains("properties=\"cover-image\""))
        }
    }

    @Test
    fun aCoverThatFailsToDrawLeavesATextCoverInsteadOfFailingTheEdition() = runTest {
        source("a", "a1")
        val built = EditionBuilder(db, content, tmp.root, clock, { ZoneOffset.UTC }) { error("no fonts") }
            .build(EditionSettings()) as BuildResult.Built

        val edition = db.editions().byId(built.editionId)!!
        assertEquals(EditionStatus.READY, edition.status)
        ZipFile(editions.fileOf(edition)!!).use { zip ->
            assertTrue(zip.entries().toList().none { it.name == "OEBPS/images/cover.jpg" })
            assertTrue(String(zip.getInputStream(zip.getEntry("OEBPS/cover.xhtml")).readBytes()).contains(edition.title))
        }
    }

    @Test
    fun theCoverCountsAgainstTheEditionsImageBudget() = runTest {
        source("a", "a1")
        val href = "images/a1-1.jpg"
        val withImage = ArticleContentProvider { a, _, _, _ ->
            ArticleContent(a.title, null, "<p><img src=\"$href\"/></p>", wordCount = 238, images = listOf(EpubImage(href, "image/jpeg", ByteArray(60))))
        }
        val built = EditionBuilder(db, withImage, tmp.root, clock, { ZoneOffset.UTC }, imageBudgetBytes = 100) {
            EpubImage("images/cover.jpg", "image/jpeg", ByteArray(50))
        }.build(EditionSettings()) as BuildResult.Built

        ZipFile(editions.fileOf(db.editions().byId(built.editionId)!!)!!).use { zip ->
            val images = zip.entries().toList().map { it.name }.filter { it.startsWith("OEBPS/images/") }
            assertEquals("60 + 50 bytes is over the 100 byte budget", listOf("OEBPS/images/cover.jpg"), images)
        }
    }

    @Test
    fun removingASourceKeepsPastEditionsContents() = runTest {
        val id = source("a", "a1")
        val built = builder.build(EditionSettings()) as BuildResult.Built
        editions.markDelivered(built.editionId)

        sources.remove(db.sources().byId(id)!!)

        assertEquals(listOf("a a1"), editions.observeArticles(built.editionId).first().map { it.title })
    }

    @Test
    fun removingASourceOrASavedLinkWhileAnEditionIsBeingMadeKeepsTheEdition() = runTest {
        source("a", "a1")
        val b = source("b", "b1")
        val list = ReadingListRepository(db)
        list.save("https://saved.example/post", "A saved post")
        val saved = db.articles().buildCandidates().single { it.url == "https://saved.example/post" }
        // Removed once its articles were read for the build, while it fetches the last one.
        var removed = false
        val removing = ArticleContentProvider { a, s, allowance, choice ->
            if (!removed) {
                removed = true
                sources.remove(db.sources().byId(b)!!)
                list.remove(saved)
            }
            content.contentFor(a, s, allowance, choice)
        }

        val built = EditionBuilder(db, removing, tmp.root, clock, { ZoneOffset.UTC }).build(EditionSettings(maxPerSource = 5)) as BuildResult.Built

        // The book has them; the edition lists them as it lists a removed source's past articles.
        val edition = db.editions().byId(built.editionId)!!
        assertEquals(EditionStatus.READY, edition.status)
        assertTrue(editions.fileOf(edition) != null)
        val listed = editions.observeArticles(edition.id).first().associate { it.title to it.articleId }
        assertEquals(setOf("a a1", "b b1", "A saved post"), listed.keys)
        assertEquals("only the removed ones lose their article", listOf("a a1"), listed.filterValues { it != null }.keys.toList())
        assertEquals(ArticleState.IN_EDITION, stateOf("a1"))
    }

    @Test
    fun anArticleThatCrashesTheProviderIsSkipped() = runTest {
        source("a", "a1", "a2", "a3")
        broken += "a2"

        val built = builder.build(EditionSettings(maxPerSource = 5)) as BuildResult.Built

        assertEquals(EditionStatus.READY, db.editions().byId(built.editionId)!!.status)
        assertEquals(setOf("a a1", "a a3"), editions.observeArticles(built.editionId).first().map { it.title }.toSet())
        assertEquals(ArticleState.NEW, stateOf("a2"))
    }

    @Test
    fun anEditionWhoseEveryArticleCrashesFailsInsteadOfStayingBuilding() = runTest {
        source("a", "a1", "a2")
        broken += setOf("a1", "a2")

        val failed = builder.build(EditionSettings(maxPerSource = 5)) as BuildResult.Failed

        assertEquals(EditionStatus.FAILED, db.editions().byId(failed.editionId)!!.status)
        assertEquals(ArticleState.NEW, stateOf("a1"))
    }

    @Test
    fun anUnexpectedErrorFailsTheEditionAndLeavesItsArticlesForTheNextOne() = runTest {
        source("a", "a1")

        val failed = builder.build(EditionSettings()) { error("progress reporting broke") } as BuildResult.Failed

        val edition = db.editions().byId(failed.editionId)!!
        assertEquals(EditionStatus.FAILED, edition.status)
        assertEquals(EditionBuilder.UNEXPECTED, edition.error)
        assertEquals(ArticleState.NEW, stateOf("a1"))
        assertTrue(builder.build(EditionSettings()) is BuildResult.Built)
    }

    @Test
    fun aCancelledBuildIsMarkedFailed() = runTest {
        source("a", "a1")
        val fetching = CompletableDeferred<Unit>()
        val hanging = ArticleContentProvider { _, _, _, _ ->
            fetching.complete(Unit)
            awaitCancellation()
        }
        val job = launch { EditionBuilder(db, hanging, tmp.root, clock, { ZoneOffset.UTC }).build(EditionSettings()) }
        fetching.await()

        job.cancelAndJoin()

        val edition = db.editions().withStatus(EditionStatus.FAILED).single()
        assertEquals(EditionBuilder.STOPPED, edition.error)
        assertEquals(ArticleState.NEW, stateOf("a1"))
    }

    @Test
    fun anEditionLeftBuildingByADeadProcessIsMarkedFailedByTheNextBuild() = runTest {
        val stuck = db.editions().insert(EditionEntity(title = "Monday Evening Edition", status = EditionStatus.BUILDING))
        source("a", "a1")

        builder.build(EditionSettings()) as BuildResult.Built

        val edition = db.editions().byId(stuck)!!
        assertEquals(EditionStatus.FAILED, edition.status)
        assertEquals(EditionBuilder.INTERRUPTED, edition.error)
    }

    @Test
    fun theBookOfAnEditionLeftBuildingByADeadProcessIsDeleted() = runTest {
        // Written just before the process died, before the edition could point to it.
        val title = "Monday Evening Edition, Sep 28"
        db.editions().insert(EditionEntity(title = title, status = EditionStatus.BUILDING))
        val orphan = java.io.File(tmp.root, com.app.newspaperss.delivery.FolderDelivery.fileName(title)).apply { writeText("epub") }
        source("a", "a1")

        val built = builder.build(EditionSettings()) as BuildResult.Built

        assertFalse(orphan.exists())
        assertTrue("the new edition's own book stays", editions.fileOf(db.editions().byId(built.editionId)!!) != null)
    }

    @Test
    fun eachArticleIsMadeFromItsOwnFeedText() = runTest {
        val id = sources.addFeed("https://a.example/feed", "a")
        db.articles().insertNew(
            listOf("a1", "a2").map { g -> ArticleEntity(sourceId = id, guid = g, url = "https://a.example/$g", title = g, feedHtml = "<p>Feed text of $g.</p>") },
        )
        val given = mutableMapOf<String, String?>()
        val recording = ArticleContentProvider { a, _, _, _ ->
            given[a.guid] = a.feedHtml
            ArticleContent(a.title, null, a.feedHtml ?: "<p>none</p>", wordCount = 200)
        }

        EditionBuilder(db, recording, tmp.root, clock, { ZoneOffset.UTC }).build(EditionSettings())

        assertEquals(mapOf("a1" to "<p>Feed text of a1.</p>", "a2" to "<p>Feed text of a2.</p>"), given)
    }

    /** A tt-rss account's source with articles given as guid to (feed id, feed title). */
    private suspend fun ttrss(vararg articles: Pair<String, Pair<String, String>>): Long {
        val id = sources.addTtrss("https://rss.example.com/api/")
        db.articles().insertNew(
            articles.mapIndexed { i, (guid, feed) ->
                ArticleEntity(
                    sourceId = id, guid = guid, url = "https://news.example/$guid", title = "t $guid",
                    published = Instant.parse("2026-09-2${i}T00:00:00Z"), originId = feed.first, originTitle = feed.second,
                )
            },
        )
        return id
    }

    @Test
    fun eachTtrssPublicationIsCappedAndBylinedOnItsOwn() = runTest {
        source("a", "a1", "a2")
        ttrss("n1" to ("1" to "Example News"), "n2" to ("1" to "Example News"), "b1" to ("2" to "A Blog"))

        // Room for three 10-minute articles: one per publication, if each is capped on its own.
        val built = builder.build(EditionSettings(minutes = 30, maxPerSource = 1, wordsPerMinute = 200)) as BuildResult.Built

        val contents = editions.observeArticles(built.editionId).first()
        assertEquals(listOf("a", "Example News", "A Blog").sorted(), contents.map { it.sourceTitle }.sorted())
        assertEquals("one tt-rss publication waits its turn like any capped feed", ArticleState.NEW, stateOf("n1"))
        ZipFile(editions.fileOf(db.editions().byId(built.editionId)!!)!!).use { zip ->
            val text = zip.entries().toList().filter { it.name.endsWith(".xhtml") }.joinToString { zip.getInputStream(it).reader().readText() }
            assertTrue("the EPUB names the publication, not the account", text.contains("A Blog"))
            assertFalse(text.contains(SourceRepository.TTRSS_TITLE))
        }
    }

    /** The paper follows Sources, where tt-rss is last, even when it was added before a feed. */
    @Test
    fun ttrssComesAfterFeedsAddedLaterAsOnSources() = runTest {
        ttrss("n1" to ("1" to "Example News"))
        source("a", "a1")

        val built = builder.build(EditionSettings(minutes = 600, ordering = com.app.newspaperss.core.edition.Ordering.IN_ORDER)) as BuildResult.Built

        assertEquals(listOf("a", "Example News"), editions.observeArticles(built.editionId).first().map { it.sourceTitle })
    }

    /** The planner takes turns between a tt-rss account's feeds; the book keeps each feed's articles together. */
    @Test
    fun aTtrssFeedsArticlesStayTogetherInTheBook() = runTest {
        ttrss("n1" to ("1" to "Example News"), "n2" to ("1" to "Example News"), "b1" to ("2" to "A Blog"), "b2" to ("2" to "A Blog"))

        val built = builder.build(EditionSettings(minutes = 600, maxPerSource = 3)) as BuildResult.Built

        val order = editions.observeArticles(built.editionId).first().map { it.sourceTitle }
        assertEquals(4, order.size)
        assertEquals("one run per feed", 2, order.zipWithNext().count { (a, b) -> a != b } + 1)
    }

    /** A tt-rss feed's own cap is its own: the account's other feeds keep the edition's. */
    @Test
    fun aTtrssFeedsOwnCapAppliesToItAlone() = runTest {
        val account = ttrss(
            "n1" to ("1" to "Example News"), "n2" to ("1" to "Example News"), "n3" to ("1" to "Example News"),
            "b1" to ("2" to "A Blog"), "b2" to ("2" to "A Blog"),
        )
        sources.setMaxArticles(account, "1", 1)

        val built = builder.build(EditionSettings(minutes = 600, maxPerSource = 3)) as BuildResult.Built

        val contents = editions.observeArticles(built.editionId).first()
        assertEquals(1, contents.count { it.sourceTitle == "Example News" })
        assertEquals(2, contents.count { it.sourceTitle == "A Blog" })
    }

    @Test
    fun deliveringAnEditionWithTtrssArticlesAsksForThemToBeMarkedRead() = runTest {
        val asked = mutableListOf<Long>()
        val delivering = EditionRepository(db, tmp.root, clock, onTtrssChanged = { asked += it })
        source("a", "a1")
        val feedOnly = builder.build(EditionSettings()) as BuildResult.Built
        delivering.markDelivered(feedOnly.editionId)
        assertTrue(asked.isEmpty())

        ttrss("n1" to ("1" to "Example News"))
        val withTtrss = builder.build(EditionSettings()) as BuildResult.Built
        delivering.markDelivered(withTtrss.editionId)
        assertEquals(listOf(withTtrss.editionId), asked)
    }

    @Test
    fun aFailureToScheduleMarkReadDoesntUndoDelivery() = runTest {
        val delivering = EditionRepository(db, tmp.root, clock, onTtrssChanged = { throw IllegalStateException("WorkManager isn't initialised") })
        ttrss("n1" to ("1" to "Example News"))
        val built = builder.build(EditionSettings()) as BuildResult.Built
        delivering.markDelivered(built.editionId)
        assertEquals(EditionStatus.DELIVERED, db.editions().byId(built.editionId)!!.status)
        assertEquals(ArticleState.DELIVERED, stateOf("n1"))
    }

    /** A send that never arrived can be undone: the articles aren't lost, and the edition can go again. */
    @Test
    fun anEditionMarkedAsNotSentCanBeSentAgainAsIfItNeverWent() = runTest {
        source("a", "a1", "a2")
        editions.setStarred(idOf("a2"), true)
        val built = builder.build(EditionSettings(maxPerSource = 5)) as BuildResult.Built
        editions.markDelivered(built.editionId)
        val urls = listOf("https://a.example/a1", "https://a.example/a2")

        assertTrue(editions.markNotSent(built.editionId))

        val edition = db.editions().byId(built.editionId)!!
        assertEquals(EditionStatus.READY, edition.status)
        assertEquals(ArticleState.IN_EDITION, stateOf("a1"))
        assertEquals(ArticleState.IN_EDITION, stateOf("a2"))
        assertTrue("it went in starred, so it keeps its star", starredAt("a2") != null)
        assertNull(starredAt("a1"))
        assertTrue("a new copy of its links may come in again", db.articles().deliveredAmong(urls).isEmpty())

        editions.markSent(built.editionId)
        assertEquals(EditionStatus.DELIVERED, db.editions().byId(built.editionId)!!.status)
        assertEquals(ArticleState.DELIVERED, stateOf("a1"))
        assertEquals(urls, db.articles().deliveredAmong(urls).sorted())
    }

    @Test
    fun anEditionMarkedAsNotSentAndNotSentAgainGivesItsArticlesToTheNextOne() = runTest {
        source("a", "a1", "a2")
        val first = builder.build(EditionSettings(maxPerSource = 5)) as BuildResult.Built
        editions.markDelivered(first.editionId)
        editions.markNotSent(first.editionId)

        val second = builder.build(EditionSettings(maxPerSource = 5)) as BuildResult.Built

        assertEquals(EditionStatus.FAILED, db.editions().byId(first.editionId)!!.status)
        assertEquals(listOf(idOf("a1"), idOf("a2")).sorted(), db.editions().articleIds(second.editionId).sorted())
    }

    /**
     * An edition finished on the phone gives nothing back when the next is built, and doesn't say
     * its articles went back: its note says how it finished, and it's still one let go, whose
     * book stays and which can be marked sent.
     */
    @Test
    fun anEditionFinishedOnThePhoneGivesNothingBackAndSaysHowItFinished() = runTest {
        source("a", "a1", "a2")
        val first = builder.build(EditionSettings(maxPerSource = 5)) as BuildResult.Built
        editions.toggleDone(first.editionId, idOf("a1"))
        repeat(2) { editions.toggleDone(first.editionId, idOf("a2")) }
        assertEquals(EditionFinish.READ, editions.finished(first.editionId))
        source("b", "b1")

        val second = builder.build(EditionSettings(maxPerSource = 5)) as BuildResult.Built

        val released = db.editions().byId(first.editionId)!!
        assertEquals(EditionBuilder.READ_NOTE, released.error)
        assertTrue(EditionBuilder.released(released))
        assertEquals(EditionFinish.READ, EditionBuilder.finishedWhenReleased(released))
        assertEquals("nothing of the first is in the second", listOf(idOf("b1")), db.editions().articleIds(second.editionId))
        assertEquals(ArticleState.DELIVERED, stateOf("a1"))
        assertEquals(ArticleState.SKIPPED, stateOf("a2"))
    }

    /**
     * A build that makes no edition leaves a finished one as it was, still saying "Read": only an
     * edition that takes its place lets it go.
     */
    @Test
    fun aBuildWithNothingNewLeavesAFinishedEditionAsItWas() = runTest {
        source("a", "a1")
        val first = builder.build(EditionSettings()) as BuildResult.Built
        editions.toggleDone(first.editionId, idOf("a1"))

        assertEquals(BuildResult.NothingNew, builder.build(EditionSettings()))

        assertEquals(EditionStatus.READY, db.editions().byId(first.editionId)!!.status)
        assertEquals(EditionFinish.READ, editions.finished(first.editionId))

        source("b", "b1")
        builder.build(EditionSettings()) as BuildResult.Built
        assertEquals(EditionBuilder.READ_NOTE, db.editions().byId(first.editionId)!!.error)
    }

    /** Nor does a build that fails: nothing took the finished edition's place. */
    @Test
    fun aBuildThatFailsLeavesAFinishedEditionAsItWas() = runTest {
        source("a", "a1")
        val first = builder.build(EditionSettings()) as BuildResult.Built
        editions.toggleDone(first.editionId, idOf("a1"))
        source("b", "b1")
        unreadable += "b1"

        assertTrue(builder.build(EditionSettings()) is BuildResult.Failed)

        assertEquals(EditionStatus.READY, db.editions().byId(first.editionId)!!.status)
        assertEquals(EditionFinish.READ, editions.finished(first.editionId))
    }

    /**
     * An article of the finished edition starred to come again goes in the next one, which lets
     * the finished one go: that one still says it was read, not that its articles went back.
     */
    @Test
    fun aFinishedEditionWhoseArticleGoesInTheNextStillSaysItWasRead() = runTest {
        source("a", "a1")
        val first = builder.build(EditionSettings()) as BuildResult.Built
        editions.toggleDone(first.editionId, idOf("a1"))
        editions.setStarred(idOf("a1"), true)

        val second = builder.build(EditionSettings()) as BuildResult.Built

        assertEquals(listOf(idOf("a1")), db.editions().articleIds(second.editionId))
        assertEquals(EditionBuilder.READ_NOTE, db.editions().byId(first.editionId)!!.error)
        assertEquals(ArticleState.IN_EDITION, stateOf("a1"))
    }

    /**
     * For a reader who finishes every edition on the phone and never sends one, the sources still
     * take turns: with room for one and all three featured alike, each edition takes the next,
     * not the first in her list every time.
     */
    @Test
    fun editionsFinishedOnThePhoneMoveTheSourcesTurnsAlong() = runTest {
        for (name in listOf("a", "b", "c")) source(name, *(1..6).map { "$name$it" }.toTypedArray())
        val settings = EditionSettings(minutes = 5, maxPerSource = 1, wordsPerMinute = 200)
        suspend fun next(): String {
            val built = builder.build(settings) as BuildResult.Built
            val articles = editions.observeArticles(built.editionId).first()
            articles.forEach { editions.toggleDone(built.editionId, it.articleId!!) }
            assertEquals(EditionFinish.READ, editions.finished(built.editionId))
            return articles.single().title.substringBefore(' ')
        }

        val firstRound = List(3) { next() }
        val secondRound = List(3) { next() }

        assertEquals(setOf("a", "b", "c"), firstRound.toSet())
        assertEquals("each has its turn again", setOf("a", "b", "c"), secondRound.toSet())
    }

    @Test
    fun anEditionWithEverythingSkippedSaysSoWhenTheNextIsBuilt() = runTest {
        source("a", "a1")
        val first = builder.build(EditionSettings()) as BuildResult.Built
        repeat(2) { editions.toggleDone(first.editionId, idOf("a1")) }
        source("b", "b1")

        builder.build(EditionSettings())

        assertEquals(EditionBuilder.SKIPPED_NOTE, db.editions().byId(first.editionId)!!.error)
        assertEquals(ArticleState.SKIPPED, stateOf("a1"))
    }

    /**
     * An article that is gone keeps a ready edition from finishing, but it can't go back for the
     * next either: let go with everything else done, the edition doesn't claim its articles went back.
     */
    @Test
    fun anEditionWithAnArticleGoneIsNotFinishedButGivesNothingBackWhenLetGo() = runTest {
        source("a", "a1", "a2")
        val first = builder.build(EditionSettings(maxPerSource = 5)) as BuildResult.Built
        editions.toggleDone(first.editionId, idOf("a1"))
        db.articles().delete(idOf("a2"))
        assertEquals("ready to send still", null, editions.finished(first.editionId))
        source("b", "b1")

        builder.build(EditionSettings())

        assertEquals(EditionBuilder.READ_NOTE, db.editions().byId(first.editionId)!!.error)
    }

    @Test
    fun aReleasedEditionMarkedSentUsesUpItsArticlesEvenOnesInTheNewerEdition() = runTest {
        source("a", "a1")
        val first = builder.build(EditionSettings()) as BuildResult.Built
        // Not sent before the next: released, its article taken into the second.
        val second = builder.build(EditionSettings()) as BuildResult.Built
        assertEquals(EditionBuilder.NOT_SENT, db.editions().byId(first.editionId)!!.error)
        assertEquals(listOf(idOf("a1")), db.editions().articleIds(second.editionId))

        editions.markSentByHand(first.editionId)
        assertEquals(EditionStatus.DELIVERED, db.editions().byId(first.editionId)!!.status)
        assertEquals(ArticleState.DELIVERED, stateOf("a1"))

        // The second never sent either: it went out in the first, so it doesn't come back, and
        // the second has nothing left to send.
        assertEquals(EditionFinish.READ, editions.finished(second.editionId))
        source("b", "b1")
        val third = builder.build(EditionSettings()) as BuildResult.Built
        assertEquals(EditionStatus.FAILED, db.editions().byId(second.editionId)!!.status)
        assertEquals(ArticleState.DELIVERED, stateOf("a1"))
        assertEquals(listOf(idOf("b1")), db.editions().articleIds(third.editionId))
    }

    @Test
    fun aReleasedEditionSentFromItsShareSheetOrByEmailUsesUpItsArticles() = runTest {
        // A share sheet, a Ready notification or Today's Send left open while a newer one was made.
        source("a", "a1")
        val shared = builder.build(EditionSettings()) as BuildResult.Built
        source("b", "b1")
        val emailed = builder.build(EditionSettings()) as BuildResult.Built
        builder.build(EditionSettings())
        assertEquals(EditionBuilder.NOT_SENT, db.editions().byId(shared.editionId)!!.error)
        assertEquals(EditionBuilder.NOT_SENT, db.editions().byId(emailed.editionId)!!.error)

        editions.markSent(shared.editionId, sentWith = "com.example.reader")
        editions.markEmailedToKindle(emailed.editionId)

        assertEquals(EditionStatus.DELIVERED, db.editions().byId(shared.editionId)!!.status)
        assertEquals(EditionStatus.DELIVERED, db.editions().byId(emailed.editionId)!!.status)
        assertEquals(ArticleState.DELIVERED, stateOf("a1"))
        assertEquals(ArticleState.DELIVERED, stateOf("b1"))
        // So the edition holding them now, never sent, doesn't give them back to go out again.
        assertTrue(builder.build(EditionSettings()) is BuildResult.NothingNew)
    }

    @Test
    fun aReleasedEditionCantBeMarkedSentWhileAnotherIsBeingMadeOrWithoutItsBook() = runTest {
        source("a", "a1")
        val first = builder.build(EditionSettings()) as BuildResult.Built
        builder.build(EditionSettings())
        val building = db.editions().insert(EditionEntity(title = "Being made", status = EditionStatus.BUILDING, createdAt = clock.instant()))

        editions.markSentByHand(first.editionId)
        assertEquals("a build may be taking its articles", EditionStatus.FAILED, db.editions().byId(first.editionId)!!.status)
        // Nor from the share sheet, which says no more about a send it didn't record.
        val kindleSends = KindleSends(clock)
        val sending = EditionRepository(db, tmp.root, clock, kindleSends)
        sending.markSent(first.editionId, sentWith = EditionIntents.KINDLE_PACKAGE)
        sending.markEmailedToKindle(first.editionId)
        assertEquals(EditionStatus.FAILED, db.editions().byId(first.editionId)!!.status)
        assertEquals(emptyMap<Long, KindleSend>(), kindleSends.recent.first())

        db.editions().update(db.editions().byId(building)!!.copy(status = EditionStatus.FAILED))
        editions.fileOf(db.editions().byId(first.editionId)!!)!!.delete()
        editions.markSentByHand(first.editionId)
        assertEquals("no book, nothing was sent", EditionStatus.FAILED, db.editions().byId(first.editionId)!!.status)
    }

    @Test
    fun anArticleMarkedReadInAnEditionThatsReleasedComesBackAsWaitingWhenMarkedUnread() = runTest {
        source("a", "a1")
        builder.build(EditionSettings())
        sources.skip(listOf(idOf("a1")))
        assertEquals(ArticleState.SKIPPED, stateOf("a1"))

        // Not sent before the next: skipped, it isn't taken into it.
        source("b", "b1")
        val next = builder.build(EditionSettings()) as BuildResult.Built
        assertEquals(listOf(idOf("b1")), db.editions().articleIds(next.editionId))
        assertEquals(ArticleState.SKIPPED, stateOf("a1"))
        sources.toggleDone(idOf("a1"))
        assertEquals(ArticleState.NEW, stateOf("a1"))
    }

    @Test
    fun onlyADeliveredEditionWithItsBookStillThereCanBeMarkedAsNotSent() = runTest {
        source("a", "a1")
        val ready = builder.build(EditionSettings()) as BuildResult.Built
        assertFalse("not sent yet", editions.markNotSent(ready.editionId))

        editions.markDelivered(ready.editionId)
        editions.fileOf(db.editions().byId(ready.editionId)!!)!!.delete()
        assertFalse("nothing to send again", editions.markNotSent(ready.editionId))
        assertEquals(EditionStatus.DELIVERED, db.editions().byId(ready.editionId)!!.status)
        assertEquals(ArticleState.DELIVERED, stateOf("a1"))
    }

    /** One article in two unsent editions: giving back the older one mustn't free it from the newer. */
    @Test
    fun anArticleBroughtBackIntoANewerEditionStaysThereWhenTheOldOneIsMarkedAsNotSent() = runTest {
        source("a", "a1")
        val first = builder.build(EditionSettings()) as BuildResult.Built
        editions.markDelivered(first.editionId)
        editions.setStarred(idOf("a1"), true)
        val second = builder.build(EditionSettings()) as BuildResult.Built
        assertEquals(listOf(idOf("a1")), db.editions().articleIds(second.editionId))

        assertTrue(editions.markNotSent(first.editionId))
        editions.delete(first.editionId)

        assertEquals(ArticleState.IN_EDITION, stateOf("a1"))
        assertFalse("not offered to a third edition", db.articles().buildCandidates().any { it.guid == "a1" })
    }

    /** An article that went out again in a newer edition was delivered: marking the old one as not sent mustn't send it a third time. */
    @Test
    fun anArticleDeliveredAgainInANewerEditionStaysDeliveredWhenTheOldOneIsMarkedAsNotSent() = runTest {
        source("a", "a1")
        editions.setStarred(idOf("a1"), true)
        val first = builder.build(EditionSettings()) as BuildResult.Built
        editions.markDelivered(first.editionId)
        editions.setStarred(idOf("a1"), true)
        val later = EditionRepository(db, tmp.root, Clock.offset(clock, Duration.ofHours(1)))
        val second = builder.build(EditionSettings()) as BuildResult.Built
        later.markDelivered(second.editionId)

        assertTrue(editions.markNotSent(first.editionId))

        assertEquals(ArticleState.DELIVERED, stateOf("a1"))
        assertNull("its star isn't brought back either", starredAt("a1"))
    }

    /** Sending again after marking as not sent is the same delivery: what follows it runs once. */
    @Test
    fun sendingAgainAfterMarkingAsNotSentDoesntRepeatTheWorkOfDelivery() = runTest {
        val followUps = mutableListOf<Long>()
        val delivering = EditionRepository(db, tmp.root, clock, onDelivered = { followUps += it })
        source("a", "a1")
        val built = builder.build(EditionSettings()) as BuildResult.Built
        delivering.markSent(built.editionId)
        delivering.markNotSent(built.editionId)
        delivering.markSent(built.editionId)

        assertEquals(EditionStatus.DELIVERED, db.editions().byId(built.editionId)!!.status)
        assertEquals(listOf(built.editionId), followUps)
    }

    /** What follows delivery is extra: if it throws, the edition is still delivered and tt-rss still told. */
    @Test
    fun aFailingStepAfterDeliveryStillLeavesTheEditionDelivered() = runTest {
        val asked = mutableListOf<Long>()
        val delivering = EditionRepository(db, tmp.root, clock, onDelivered = { error("notifier gone") }, onTtrssChanged = { asked += it })
        ttrss("n1" to ("1" to "Example News"))
        val built = builder.build(EditionSettings()) as BuildResult.Built
        delivering.markSent(built.editionId)

        assertEquals(EditionStatus.DELIVERED, db.editions().byId(built.editionId)!!.status)
        assertEquals(listOf(built.editionId), asked)
    }

    @Test
    fun markingAsNotSentAsksForItsTtrssArticlesToBeMarkedUnread() = runTest {
        val asked = mutableListOf<Long>()
        val marking = EditionRepository(db, tmp.root, clock, onTtrssChanged = { asked += it })
        source("a", "a1")
        val feedOnly = builder.build(EditionSettings()) as BuildResult.Built
        marking.markDelivered(feedOnly.editionId)
        marking.markNotSent(feedOnly.editionId)
        assertTrue(asked.isEmpty())
        marking.delete(feedOnly.editionId)

        ttrss("n1" to ("1" to "Example News"))
        val withTtrss = builder.build(EditionSettings()) as BuildResult.Built
        marking.markDelivered(withTtrss.editionId)
        assertTrue(marking.markNotSent(withTtrss.editionId))
        assertEquals(listOf(withTtrss.editionId, withTtrss.editionId), asked)
    }

    @Test
    fun aFailureToScheduleMarkUnreadDoesntStopMarkingAsNotSent() = runTest {
        var failing = false
        val marking = EditionRepository(db, tmp.root, clock, onTtrssChanged = { if (failing) throw IllegalStateException("WorkManager isn't initialised") })
        ttrss("n1" to ("1" to "Example News"))
        val built = builder.build(EditionSettings()) as BuildResult.Built
        marking.markDelivered(built.editionId)
        failing = true
        assertTrue(marking.markNotSent(built.editionId))
        assertEquals(EditionStatus.READY, db.editions().byId(built.editionId)!!.status)
    }

    @Test
    fun oneMorningOfBotChecksDoesntSettleASite() = runTest {
        val http = FakeHttp()
        val provider = ExtractorContentProvider(ArticleExtractor(http), http, AndroidImageEncoder()) { sourceId, originId, e, text ->
            sources.recordFullText(sourceId, originId, e, text.check)
        }
        val tuned = EditionBuilder(db, provider, tmp.root, clock, { ZoneOffset.UTC })
        val id = sources.addFeed("https://blocked.example/feed", "Blocked")
        db.articles().insertNew(
            listOf("1", "2", "3").map { g ->
                http.page("https://blocked.example/$g", "<html>Forbidden</html>", code = 403)
                ArticleEntity(sourceId = id, guid = g, url = "https://blocked.example/$g", title = "Story $g", feedHtml = "<p>The first lines of story $g.</p>")
            },
        )

        tuned.build(EditionSettings(minutes = 600, maxPerSource = 10)) as BuildResult.Built

        assertEquals(ContentMode.AUTO, db.sources().publication(id, PublicationEntity.OWN)?.contentMode ?: ContentMode.AUTO)
    }

    @Test
    fun aSiteSettledOnItsSummariesIsRecheckedAndCanMoveToFullPages() = runTest {
        val http = FakeHttp()
        var day = 20_000L
        val provider = ExtractorContentProvider(ArticleExtractor(http), http, AndroidImageEncoder()) { sourceId, originId, e, text ->
            sources.recordFullText(sourceId, originId, e, text.check, day)
        }
        val id = sources.addFeed("https://unblocked.example/feed", "Unblocked")
        db.sources().savePublication(PublicationEntity(id, PublicationEntity.OWN, ContentMode.FEED, com.app.newspaperss.core.extract.FullTextEvidence.BLOCKED, 3, day))
        val words = (1..800).joinToString(" ") { "word$it" }
        repeat(3) { i ->
            day++
            http.page("https://unblocked.example/$i", "<html><body><article><h1>Story</h1><p>$words</p></article></body></html>")
            val article = ArticleEntity(id = 100L + i, sourceId = id, guid = "$i", url = "https://unblocked.example/$i", title = "Story $i", feedHtml = "<p>A teaser.</p>")
            val learned = db.sources().publication(id, PublicationEntity.OWN)?.contentMode
            provider.contentFor(article, db.sources().byId(id)!!, com.app.newspaperss.core.images.ImageAllowance(), TextChoice(learned))
        }

        assertEquals(ContentMode.PAGE, db.sources().publication(id, PublicationEntity.OWN)!!.contentMode)
    }

    private fun longArticle(sourceId: Long, guid: String, host: String, http: FakeHttp, originId: String? = null): ArticleEntity {
        val text = (1..600).joinToString(" ") { "word$it" }
        http.page("https://$host/$guid", "<html><body><article><p>$text</p></article></body></html>")
        return ArticleEntity(sourceId = sourceId, guid = guid, url = "https://$host/$guid", title = "Story $guid", feedHtml = "<p>$text</p>", originId = originId)
    }

    /** Checking costs page fetches, so an edition checks a few publications, each once. */
    @Test
    fun anEditionChecksAtMostFiveLongItemsOnePerPublication() = runTest {
        val http = FakeHttp()
        val checked = mutableListOf<Pair<Long, String?>>()
        val provider = ExtractorContentProvider(ArticleExtractor(http), http, AndroidImageEncoder()) { sourceId, originId, e, text ->
            if (text.check) checked += sourceId to originId
            sources.recordFullText(sourceId, originId, e, text.check, text.day!!)
        }
        val feeds = (1..6).map { sources.addFeed("https://site$it.example/feed", "Site $it") }
        val ttrss = sources.addTtrss("https://rss.example/api/")
        db.articles().insertNew(
            feeds.flatMap { id -> listOf(longArticle(id, "a$id", "site$id.example", http), longArticle(id, "b$id", "site$id.example", http)) } +
                listOf(longArticle(ttrss, "t1", "news.example", http, originId = "7"), longArticle(ttrss, "t2", "news.example", http, originId = "8")),
        )

        EditionBuilder(db, provider, tmp.root, clock, { ZoneOffset.UTC }).build(EditionSettings(minutes = 600, maxPerSource = 10)) as BuildResult.Built

        assertEquals(FullTextCheck.CHECKS_PER_EDITION, checked.size)
        assertEquals("one item per publication", checked.size, checked.distinct().size)
        assertEquals(FullTextCheck.CHECKS_PER_EDITION, db.sources().allPublications().count { it.checkedDay != null })
    }

    @Test
    fun eachTtrssFeedIsCheckedOnItsOwn() = runTest {
        val http = FakeHttp()
        val checked = mutableListOf<String>()
        val provider = ExtractorContentProvider(ArticleExtractor(http), http, AndroidImageEncoder()) { sourceId, originId, e, text ->
            if (text.check) checked += originId.orEmpty()
            sources.recordFullText(sourceId, originId, e, text.check, text.day!!)
        }
        val ttrss = sources.addTtrss("https://rss.example/api/")
        db.articles().insertNew((1..3).map { longArticle(ttrss, "t$it", "news.example", http, originId = if (it == 3) "8" else "7") })

        EditionBuilder(db, provider, tmp.root, clock, { ZoneOffset.UTC }).build(EditionSettings(minutes = 600, maxPerSource = 10)) as BuildResult.Built

        assertEquals(listOf("7", "8"), checked.sorted())
        assertEquals(setOf("7", "8"), db.sources().allPublications().map { it.key }.toSet())
    }

    /** A long item ending in "Read more" has its page read anyway, so it doesn't take a feed's check. */
    @Test
    fun aReadMoreTeaserIsntUsedAsACheck() = runTest {
        val http = FakeHttp()
        val checked = mutableListOf<String>()
        val provider = ExtractorContentProvider(ArticleExtractor(http), http, AndroidImageEncoder()) { _, originId, e, text ->
            if (text.check) checked += originId.orEmpty()
        }
        val ttrss = sources.addTtrss("https://rss.example/api/")
        val teaser = longArticle(ttrss, "t1", "news.example", http, originId = "7")
        db.articles().insertNew(
            listOf(
                teaser.copy(feedHtml = teaser.feedHtml + "<p><a href=\"${teaser.url}\">Read more</a></p>"),
                longArticle(ttrss, "t2", "news.example", http, originId = "8"),
            ),
        )

        EditionBuilder(db, provider, tmp.root, clock, { ZoneOffset.UTC }).build(EditionSettings(minutes = 600, maxPerSource = 10)) as BuildResult.Built

        assertEquals(listOf("8"), checked)
    }

    /** A feed wrongly settled on its own text needs three teasers in a row to switch: daily checks, not one a fortnight. */
    @Test
    fun aFeedWhoseLastCheckFoundATeaserIsCheckedTheNextDay() = runTest {
        val http = FakeHttp()
        val checked = mutableListOf<Long>()
        val provider = ExtractorContentProvider(ArticleExtractor(http), http, AndroidImageEncoder()) { sourceId, originId, e, text ->
            if (text.check) checked += sourceId
            sources.recordFullText(sourceId, originId, e, text.check, text.day!!)
        }
        val today = clock.instant().atZone(ZoneOffset.UTC).toLocalDate().toEpochDay()
        val teaser = sources.addFeed("https://teaser.example/feed", "Teaser")
        val full = sources.addFeed("https://full.example/feed", "Full")
        db.sources().savePublication(PublicationEntity(teaser, PublicationEntity.OWN, ContentMode.FEED, FullTextEvidence.PAGE_LONGER, 1, today - 1, checkedDay = today - 1))
        db.sources().savePublication(PublicationEntity(full, PublicationEntity.OWN, ContentMode.FEED, FullTextEvidence.FEED_FULL, 3, today - 1, checkedDay = today - 1))
        db.articles().insertNew(listOf(longArticle(teaser, "a", "teaser.example", http), longArticle(full, "b", "full.example", http)))

        EditionBuilder(db, provider, tmp.root, clock, { ZoneOffset.UTC }).build(EditionSettings(minutes = 600, maxPerSource = 10)) as BuildResult.Built

        assertEquals("the settled one waits its 14 days", listOf(teaser), checked)
    }

    /**
     * A paid post that's only a title and a picture doesn't take a place once its source skips
     * them, and isn't fetched again; one the reader starred still goes in. With skipping off it
     * goes in, noted, and the source page learns the source has them.
     */
    @Test
    fun paidPostsWithNothingFreeAreSkippedWhereTheSourceSaysSo() = runTest {
        val http = FakeHttp()
        val provider = ExtractorContentProvider(ArticleExtractor(http), http, AndroidImageEncoder(), onPaidOnly = sources::markPaidOnly, onEvidence = { sourceId, originId, e, text -> sources.recordFullText(sourceId, originId, e, text.check) })
        val tuned = EditionBuilder(db, provider, tmp.root, clock, { ZoneOffset.UTC })
        val id = sources.addFeed("https://paid.example/feed", "Paid")
        val words = (1..400).joinToString(" ") { "word$it" }
        val paywall = """<div data-testid="paywall"><h2>Keep reading with a 7-day free trial</h2></div>"""
        fun post(g: String, paid: Boolean) = ArticleEntity(sourceId = id, guid = g, url = "https://paid.example/$g", title = "Post $g", feedHtml = "<p>A line.</p>").also {
            http.page(it.url, if (paid) "<html><body><article><h1>Post $g</h1><p>A line.</p></article>$paywall</body></html>" else "<html><body><article><h1>Post $g</h1><p>$words</p></article></body></html>")
        }
        db.articles().insertNew(listOf(post("paid", true), post("starred", true), post("free", false)))
        sources.setStarred(idOf("starred"), true)
        sources.setSkipPaidPosts(id, PublicationEntity.OWN, true)

        val built = tuned.build(EditionSettings(minutes = 600, maxPerSource = 10)) as BuildResult.Built

        assertEquals(setOf("Post starred", "Post free"), editions.observeArticles(built.editionId).first().map { it.title }.toSet())
        val skipped = db.articles().byId(idOf("paid"))!!
        assertEquals(ArticleState.EXPIRED, skipped.state)
        assertTrue(skipped.paidOnly)
        assertEquals(PaidOnlyCount(found = 2, skipped = 1), sources.observePaidOnly(id, PublicationEntity.OWN).first())

        editions.markDelivered(built.editionId)
        sources.setSkipPaidPosts(id, PublicationEntity.OWN, false)
        db.articles().insertNew(listOf(post("kept", true)))
        val next = tuned.build(EditionSettings(minutes = 600, maxPerSource = 10)) as BuildResult.Built
        assertEquals(listOf("Post kept"), editions.observeArticles(next.editionId).first().map { it.title })
        assertTrue(db.articles().byId(idOf("kept"))!!.paidOnly)
        db.articles().setState(listOf(idOf("kept")), ArticleState.EXPIRED)
        assertEquals("one let in that then got old wasn't skipped", 1, sources.observePaidOnly(id, PublicationEntity.OWN).first().skipped)
    }

    /** Marking a skipped paid post unread is asking for it: the next edition takes it. */
    @Test
    fun aSkippedPaidPostMarkedUnreadIsntSkippedAgain() = runTest {
        val (tuned, id, post) = paidSource()
        db.articles().insertNew(listOf(post("paid", true), post("free", false)))
        val first = tuned.build(EditionSettings(minutes = 600, maxPerSource = 10)) as BuildResult.Built
        editions.markDelivered(first.editionId)
        assertEquals(ArticleState.EXPIRED, db.articles().byId(idOf("paid"))!!.state)

        db.articles().markNotDone(idOf("paid"), clock.instant())
        assertEquals(0, sources.observePaidOnly(id, PublicationEntity.OWN).first().skipped)
        val next = tuned.build(EditionSettings(minutes = 600, maxPerSource = 10)) as BuildResult.Built
        assertEquals(listOf("Post paid"), editions.observeArticles(next.editionId).first().map { it.title })
    }

    /** All that's new being skipped paid posts is nothing new, not a failed edition. */
    @Test
    fun anEditionOfOnlySkippedPaidPostsIsNothingNew() = runTest {
        val (tuned, _, post) = paidSource()
        db.articles().insertNew(listOf(post("a", true), post("b", true)))

        assertEquals(BuildResult.NothingNew, tuned.build(EditionSettings(minutes = 600, maxPerSource = 10)))
        assertEquals("no failed edition left behind", 0, EditionStatus.entries.sumOf { db.editions().withStatus(it).size })
    }

    /** A post for subscribers who sign up for free is skipped as a paid one is: only when next to nothing is open. */
    @Test
    fun signUpPostsWithNothingFreeAreSkippedToo() = runTest {
        val http = FakeHttp()
        val provider = ExtractorContentProvider(ArticleExtractor(http), http, AndroidImageEncoder(), onPaidOnly = sources::markPaidOnly, onEvidence = { sourceId, originId, e, text -> sources.recordFullText(sourceId, originId, e, text.check) })
        val id = sources.addFeed("https://letter.example/feed", "Letter")
        sources.setSkipPaidPosts(id, PublicationEntity.OWN, true)
        val freewall = """<div data-testid="freewall"><h2>Subscribe for free to continue reading</h2></div>"""
        val opening = (1..80).joinToString(" ") { "word$it" }
        fun post(g: String, text: String) = ArticleEntity(sourceId = id, guid = g, url = "https://letter.example/$g", title = "Post $g", feedHtml = "<p>A line.</p>").also {
            http.page(it.url, "<html><body><article><h1>Post $g</h1><p>$text</p>$freewall</article></body></html>")
        }
        db.articles().insertNew(listOf(post("bare", "A line."), post("open", opening)))

        val built = EditionBuilder(db, provider, tmp.root, clock, { ZoneOffset.UTC }).build(EditionSettings(minutes = 600, maxPerSource = 10)) as BuildResult.Built

        assertEquals(listOf("Post open"), editions.observeArticles(built.editionId).first().map { it.title })
        val skipped = db.articles().byId(idOf("bare"))!!
        assertEquals(ArticleState.EXPIRED, skipped.state)
        assertTrue(skipped.paidSkipped)
    }

    private suspend fun paidSource(): Triple<EditionBuilder, Long, (String, Boolean) -> ArticleEntity> {
        val http = FakeHttp()
        val provider = ExtractorContentProvider(ArticleExtractor(http), http, AndroidImageEncoder(), onPaidOnly = sources::markPaidOnly, onEvidence = { sourceId, originId, e, text -> sources.recordFullText(sourceId, originId, e, text.check) })
        val id = sources.addFeed("https://paid.example/feed", "Paid")
        sources.setSkipPaidPosts(id, PublicationEntity.OWN, true)
        val words = (1..400).joinToString(" ") { "word$it" }
        val paywall = """<div data-testid="paywall"><h2>Keep reading with a 7-day free trial</h2></div>"""
        val post = { g: String, paid: Boolean ->
            ArticleEntity(sourceId = id, guid = g, url = "https://paid.example/$g", title = "Post $g", feedHtml = "<p>A line.</p>").also {
                http.page(it.url, if (paid) "<html><body><article><h1>Post $g</h1><p>A line.</p></article>$paywall</body></html>" else "<html><body><article><h1>Post $g</h1><p>$words</p></article></body></html>")
            }
        }
        return Triple(EditionBuilder(db, provider, tmp.root, clock, { ZoneOffset.UTC }), id, post)
    }
}

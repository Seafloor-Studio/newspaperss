package com.app.newspaperss.data

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.app.newspaperss.core.extract.ContentMode
import com.app.newspaperss.core.extract.FullTextEvidence
import com.app.newspaperss.testutil.DbRule
import com.app.newspaperss.testutil.TestApp
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(application = TestApp::class)
class SourceRepositoryTest {
    @get:Rule val dbRule = DbRule()
    private val db = dbRule.db
    private val repo = SourceRepository(db)

    @Test
    fun addingTheSameFeedTwiceKeepsOne() = runTest {
        val first = repo.addFeed("https://a.example/feed", "A")
        val second = repo.addFeed("https://a.example/feed", "A again")
        assertEquals(first, second)
        assertEquals(listOf("A"), db.sources().all().map { it.title })
    }

    @Test
    fun aFeedTitledAMegabyteLongStillLetsTheSourcesBeRead() = runTest {
        // A hostile feed's own <title>, as Share, Add and onboarding pass it on: one row too big to
        // read back broke every read of the sources, so every sync and edition.
        repo.addFeed("https://a.example/feed", "x".repeat(1_000_000))
        assertEquals(RowLimits.MAX_TITLE, db.sources().all().single().title.length)
    }

    @Test
    fun aFeedAddressTooLongToKeepIsRefused() = runTest {
        val thrown = runCatching { repo.addFeed("https://a.example/" + "x".repeat(RowLimits.MAX_LINK), null) }.exceptionOrNull()
        assertTrue("$thrown", thrown is IllegalArgumentException)
        assertTrue(db.sources().all().isEmpty())
    }

    @Test
    fun anOpmlFileWithOneAddressTooLongToKeepImportsTheRest() = runTest {
        val opml = "<opml version=\"2.0\"><body>" +
            "<outline type=\"rss\" text=\"Long\" xmlUrl=\"https://a.example/${"x".repeat(RowLimits.MAX_LINK)}\"/>" +
            "<outline type=\"rss\" text=\"Fine\" xmlUrl=\"https://b.example/feed\"/></body></opml>"
        repo.importOpml(opml)
        assertEquals(listOf("https://b.example/feed"), db.sources().all().map { it.url })
    }

    @Test
    fun newSourcesGoToTheEnd() = runTest {
        repo.addFeed("https://a.example/feed", "A")
        repo.addFeed("https://b.example/feed", "B")
        assertEquals(listOf(0, 1), db.sources().all().map { it.position })
    }

    @Test
    fun opmlImportSkipsKnownFeedsAndExportRoundTrips() = runTest {
        repo.addFeed("https://a.example/feed", "A")
        val opml = """
            <opml version="2.0"><body>
              <outline text="A" xmlUrl="https://a.example/feed"/>
              <outline text="Science"><outline text="B" xmlUrl="https://b.example/rss"/></outline>
            </body></opml>
        """.trimIndent()
        assertEquals(SourceRepository.OpmlImport(inFile = 2, added = 1), repo.importOpml(opml))

        val other = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
        assertEquals(2, SourceRepository(other).importOpml(repo.exportOpml()).added)
        other.close()
    }

    @Test
    fun exportIncludesATtrssAccountsFeedsInTheirCategoriesButNotOnesUnsubscribedThere() = runTest {
        repo.addFeed("https://a.example/feed", "A")
        val account = db.sources().insert(SourceEntity(url = "https://rss.example/api/", title = "Tiny Tiny RSS", kind = SourceKind.TTRSS))
        db.sources().savePublication(PublicationEntity(account, "1", title = "Science Weekly", feedUrl = "https://science.example/feed", category = "Science", listed = true))
        db.sources().savePublication(PublicationEntity(account, "2", title = "Elsewhere", feedUrl = "https://else.example/feed", category = "Other", outsideCategory = true))
        db.sources().savePublication(PublicationEntity(account, "3", title = "Gone", feedUrl = "https://gone.example/feed", category = "Science"))
        // Moved to tt-rss, still on the phone too: once, in its folder.
        repo.addFeed("https://science.example/feed", "Science Weekly")

        val feeds = com.app.newspaperss.core.feed.Opml.parse(repo.exportOpml())

        assertEquals(
            setOf(
                com.app.newspaperss.core.feed.OpmlFeed("https://a.example/feed", "A", null),
                com.app.newspaperss.core.feed.OpmlFeed("https://science.example/feed", "Science Weekly", "Science"),
                com.app.newspaperss.core.feed.OpmlFeed("https://else.example/feed", "Elsewhere", "Other"),
            ),
            feeds.toSet(),
        )
    }

    private var day = 20_000L

    /** [times] pieces of evidence, one a day. */
    private suspend fun record(id: Long, evidence: FullTextEvidence, times: Int, originId: String? = null) =
        repeat(times) { repo.recordFullText(id, originId, evidence, day = day++) }

    private suspend fun source(id: Long) = db.sources().byId(id)!!

    private suspend fun learned(id: Long, key: String = PublicationEntity.OWN) = db.sources().publication(id, key)?.contentMode ?: ContentMode.AUTO

    @Test
    fun threeTeasersInARowSwitchAFeedToFetchingPages() = runTest {
        val id = repo.addFeed("https://a.example/feed", "A")
        record(id, FullTextEvidence.PAGE_LONGER, 2)
        assertEquals(ContentMode.AUTO, learned(id))
        record(id, FullTextEvidence.PAGE_LONGER, 1)
        assertEquals(ContentMode.PAGE, learned(id))
    }

    @Test
    fun aModeTheReaderChoseIsNeverChangedByTheCheck() = runTest {
        val id = repo.addFeed("https://a.example/feed", "A")
        repo.chooseContentMode(id, PublicationEntity.OWN, ContentMode.FEED)
        record(id, FullTextEvidence.PAGE_LONGER, 5)
        val publication = db.sources().publication(id, PublicationEntity.OWN)!!
        assertEquals(ContentMode.FEED, publication.chosenMode)
        assertEquals("nothing learned against the reader's choice", null, publication.fullTextEvidence)
    }

    @Test
    fun choosingAutomaticAgainStartsTheCheckOver() = runTest {
        val id = repo.addFeed("https://a.example/feed", "A")
        record(id, FullTextEvidence.BLOCKED, 3)
        assertEquals(ContentMode.FEED, learned(id))

        repo.chooseContentMode(id, PublicationEntity.OWN, ContentMode.AUTO)

        assertEquals(ContentMode.AUTO, learned(id))
        assertEquals(null, db.sources().publication(id, PublicationEntity.OWN)?.chosenMode)
        record(id, FullTextEvidence.PAGE_LONGER, 2)
        assertEquals("earlier evidence doesn't count towards the new run", ContentMode.AUTO, learned(id))
    }

    @Test
    fun eachTtrssFeedLearnsOnItsOwn() = runTest {
        val ttrss = repo.addTtrss("https://rss.example/api/")
        record(ttrss, FullTextEvidence.PAGE_LONGER, 3, originId = "7")
        record(ttrss, FullTextEvidence.FEED_FULL, 3, originId = "8")
        record(ttrss, FullTextEvidence.PAGE_LONGER, 3, originId = null)

        assertEquals(ContentMode.PAGE, learned(ttrss, "7"))
        assertEquals(ContentMode.FEED, learned(ttrss, "8"))
        assertEquals("an article not from any one feed says nothing", ContentMode.AUTO, learned(ttrss))
        assertEquals(ContentMode.AUTO, source(ttrss).contentMode)
    }

    @Test
    fun theReadingListIsLeftAlone() = runTest {
        val list = db.sources().all().firstOrNull { it.kind == SourceKind.READING_LIST }?.id
            ?: db.sources().insert(SourceEntity(kind = SourceKind.READING_LIST, url = "newspaperss:reading-list", title = "Saved", contentMode = ContentMode.PAGE))
        record(list, FullTextEvidence.FEED_FULL, 3)
        assertTrue(db.sources().allPublications().isEmpty())
    }

    /** A check whose page couldn't be read still counts as the day's check; otherwise it would come back every edition. */
    @Test
    fun aCheckThatShowedNothingIsStillRememberedAndChangesNothingElse() = runTest {
        val id = repo.addFeed("https://a.example/feed", "A")
        record(id, FullTextEvidence.PAGE_LONGER, 2)
        repo.recordFullText(id, null, null, checked = true, day = 20_200)
        val publication = db.sources().publication(id, PublicationEntity.OWN)!!
        assertEquals(20_200L, publication.checkedDay)
        assertEquals(FullTextEvidence.PAGE_LONGER, publication.fullTextEvidence)
        assertEquals(2, publication.fullTextStreak)
    }

    @Test
    fun aCheckIsRememberedAsTheDayOfTheLastCheck() = runTest {
        val id = repo.addFeed("https://a.example/feed", "A")
        repo.recordFullText(id, null, FullTextEvidence.FEED_FULL, checked = true, day = 20_100)
        repo.recordFullText(id, null, FullTextEvidence.FEED_FULL, day = 20_101)
        assertEquals(20_100L, db.sources().publication(id, PublicationEntity.OWN)!!.checkedDay)
    }

    /** One row holds both, so neither a check nor taking a feed back may write over the other. */
    @Test
    fun leavingAFeedOutAndWhatTheCheckLearnedKeepEachOther() = runTest {
        val ttrss = repo.addTtrss("https://rss.example/api/")
        val feed = FeedChoice("7", "Teasers", inPaper = true)
        record(ttrss, FullTextEvidence.PAGE_LONGER, 3, originId = "7")
        repo.setFeedInPaper(ttrss, feed, inPaper = false)
        assertEquals(ContentMode.PAGE, learned(ttrss, "7"))

        record(ttrss, FullTextEvidence.PAGE_LONGER, 1, originId = "7")
        assertEquals(listOf("7"), leftOutKeys())

        repo.setFeedInPaper(ttrss, feed, inPaper = true)
        assertTrue(leftOutKeys().isEmpty())
        assertEquals(ContentMode.PAGE, learned(ttrss, "7"))
    }

    /** A tt-rss feed's cap is its own: another feed in the account keeps the edition's. */
    @Test
    fun aTtrssFeedsCapIsItsOwnAndKeepsItLeftOut() = runTest {
        val ttrss = repo.addTtrss("https://rss.example/api/")
        repo.setFeedInPaper(ttrss, FeedChoice("7", "Teasers", inPaper = true), inPaper = false)

        repo.stepMaxArticles(ttrss, "7", delta = 1, default = 1, limit = 3)
        repo.stepMaxArticles(ttrss, "7", delta = 5, default = 1, limit = 3)

        val seven = db.sources().publication(ttrss, "7")!!
        assertEquals(3, seven.maxArticles)
        assertTrue("still left out", seven.leftOut)
        assertEquals(null, db.sources().publication(ttrss, "8")?.maxArticles)

        repo.setMaxArticles(ttrss, "7", null)
        assertEquals(null, db.sources().publication(ttrss, "7")!!.maxArticles)
    }

    /** The account page's checklist falls back to a feed's id for a name; that isn't saved as one. */
    @Test
    fun leavingOutAFeedKnownOnlyByItsIdSavesNoName() = runTest {
        val ttrss = repo.addTtrss("https://rss.example/api/")
        repo.setFeedInPaper(ttrss, FeedChoice("7", "7", inPaper = true), inPaper = false)
        assertEquals(null, db.sources().publication(ttrss, "7")!!.title)
        db.sources().savePublication(db.sources().publication(ttrss, "7")!!.copy(title = "Quarterly Review"))
        repo.setFeedInPaper(ttrss, FeedChoice("7", "A feed", inPaper = false), inPaper = true)
        assertEquals("the listed name stays", "Quarterly Review", db.sources().publication(ttrss, "7")!!.title)
    }

    /** Articles by guid, each inserted in [states]' state, with the star given. */
    private suspend fun articles(vararg states: Pair<String, ArticleState>, starred: Map<String, java.time.Instant> = emptyMap()): Map<String, Long> {
        val id = repo.addFeed("https://a.example/feed", "A")
        db.articles().insertNew(states.map { (guid, state) -> ArticleEntity(sourceId = id, guid = guid, url = "https://a.example/$guid", title = guid, state = state, starredAt = starred[guid]) })
        return db.articles().allForSource(id).associate { it.guid to it.id }
    }

    private suspend fun article(id: Long) = db.articles().byId(id)!!

    @Test
    fun anArticleInAnUnsentEditionSkippedStaysSkippedWhenTheEditionIsntSent() = runTest {
        val ids = articles("going" to ArticleState.IN_EDITION)
        val going = ids.getValue("going")
        val edition = db.editions().insert(com.app.newspaperss.data.EditionEntity(title = "Thursday", status = com.app.newspaperss.data.EditionStatus.READY))
        db.editions().insertArticles(listOf(com.app.newspaperss.data.EditionArticleEntity(editionId = edition, articleId = going, position = 0, title = "going", sourceTitle = "A", minutes = 1.0)))

        suspend fun ended() = article(going).let { it.state to it.ending }
        assertEquals(SourceRepository.Toggled.CHANGED, repo.toggleDone(going))
        assertEquals(ArticleState.DELIVERED to ArticleEnd.READ_HERE, ended())
        assertEquals(SourceRepository.Toggled.CHANGED, repo.toggleDone(going))
        assertEquals(ArticleState.SKIPPED to ArticleEnd.SKIPPED, ended())
        // Marked not done again, it's back in the edition, not waiting for another.
        assertEquals(SourceRepository.Toggled.CHANGED, repo.toggleDone(going))
        assertEquals(ArticleState.IN_EDITION to null, ended())

        // Read on tt-rss, then unread there: back in the edition too.
        repo.skip(listOf(going))
        db.openHelper.writableDatabase.execSQL("UPDATE articles SET reportedRead = 1 WHERE id = $going")
        db.articles().unreadOnServer(article(going).sourceId, listOf("going"), java.time.Instant.now())
        assertEquals(ArticleState.IN_EDITION, article(going).state)

        repo.skip(listOf(going))
        db.articles().release(edition)
        assertEquals("not sent, it doesn't come back for the next edition", ArticleState.SKIPPED to ArticleEnd.SKIPPED, ended())
    }

    /**
     * Not done brings back a done article that can't be skipped by a tap, sent or expired, and
     * forgets how it ended. One read in tt-rss was only read there: a tap skips it first.
     */
    @Test
    fun notDoneBringsBackASentOrExpiredArticleAndForgetsHowItEnded() = runTest {
        val ids = articles("sent" to ArticleState.DELIVERED, "expired" to ArticleState.EXPIRED, "read there" to ArticleState.SKIPPED)
        db.articles().setDelivered(listOf(ids.getValue("sent")), ArticleEnd.SENT)
        db.openHelper.writableDatabase.execSQL("UPDATE articles SET ending = 'EXPIRED' WHERE guid = 'expired'")
        db.openHelper.writableDatabase.execSQL("UPDATE articles SET ending = 'READ_ELSEWHERE' WHERE guid = 'read there'")
        suspend fun ended(guid: String) = article(ids.getValue(guid)).let { it.state to it.ending }

        ids.values.forEach { assertEquals(SourceRepository.Toggled.CHANGED, repo.toggleDone(it)) }

        assertEquals(ArticleState.NEW to null, ended("sent"))
        assertEquals(ArticleState.NEW to null, ended("expired"))
        assertEquals(ArticleState.SKIPPED to ArticleEnd.SKIPPED, ended("read there"))
        repo.toggleDone(ids.getValue("read there"))
        assertEquals(ArticleState.NEW to null, ended("read there"))
    }

    /** A build may be taking a waiting article, or a done one that's starred: their marks wait. One it can't be taking doesn't. */
    @Test
    fun whileAnEditionIsBeingMadeAMarkWaitsOnlyForAnArticleTheBuildMayBeTaking() = runTest {
        val ids = articles("waiting" to ArticleState.NEW, "read, starred" to ArticleState.DELIVERED, "read" to ArticleState.DELIVERED, "sent" to ArticleState.DELIVERED)
        db.articles().setDelivered(listOf(ids.getValue("read, starred"), ids.getValue("read")), ArticleEnd.READ_HERE)
        db.articles().setDelivered(listOf(ids.getValue("sent")), ArticleEnd.SENT)
        repo.setStarred(ids.getValue("read, starred"), true)
        db.editions().insert(com.app.newspaperss.data.EditionEntity(title = "Being made", status = com.app.newspaperss.data.EditionStatus.BUILDING))

        assertEquals(SourceRepository.Toggled.HELD, repo.toggleDone(ids.getValue("waiting")))
        assertEquals(SourceRepository.Toggled.HELD, repo.toggleDone(ids.getValue("read, starred")))
        assertEquals(ArticleState.NEW, article(ids.getValue("waiting")).state)
        assertEquals(ArticleState.DELIVERED, article(ids.getValue("read, starred")).state)
        assertEquals(SourceRepository.Toggled.CHANGED, repo.toggleDone(ids.getValue("read")))
        assertEquals(ArticleState.SKIPPED, article(ids.getValue("read")).state)
        assertEquals(SourceRepository.Toggled.CHANGED, repo.toggleDone(ids.getValue("sent")))
        assertEquals(ArticleState.NEW, article(ids.getValue("sent")).state)
    }

    @Test
    fun markingSeveralReadTakesWaitingAndUnsentOnesAndOneUndoPutsThemAllBackWithTheirStars() = runTest {
        val starredAt = java.time.Instant.parse("2026-09-01T08:00:00Z")
        val ids = articles("a" to ArticleState.NEW, "b" to ArticleState.NEW, "sent" to ArticleState.DELIVERED, "going" to ArticleState.IN_EDITION, starred = mapOf("b" to starredAt))

        val batch = repo.skip(ids.values)

        assertEquals(setOf(ids["a"], ids["b"], ids["going"]), batch.marked.map { it.articleId }.toSet())
        assertEquals(0, batch.heldBack)
        assertEquals(ArticleState.SKIPPED to ArticleEnd.SKIPPED, article(ids.getValue("b")).let { it.state to it.ending })
        assertEquals("skipping takes the star with it", null, article(ids.getValue("b")).starredAt)
        assertEquals(ArticleState.DELIVERED, article(ids.getValue("sent")).state)
        assertEquals(ArticleState.SKIPPED, article(ids.getValue("going")).state)

        assertEquals(3, repo.undoSkip(batch.marked))
        assertEquals(ArticleState.NEW to null, article(ids.getValue("a")).let { it.state to it.ending })
        // In no edition any more (none was made here), it waits like the others.
        assertEquals(ArticleState.NEW, article(ids.getValue("going")).state)
        assertEquals(starredAt, article(ids.getValue("b")).starredAt)
    }

    /** A build takes the waiting articles as candidates, so a batch is held whole, never half-applied. */
    @Test
    fun whileAnEditionIsBeingMadeBatchesOfMarkingAndUnstarringAreHeldButStarringIsNot() = runTest {
        val ids = articles("a" to ArticleState.NEW, "b" to ArticleState.DELIVERED, starred = mapOf("b" to java.time.Instant.now()))
        db.editions().insert(EditionEntity(title = "Being made", createdAt = java.time.Instant.now()))

        val read = repo.skip(ids.values)
        assertEquals(emptyList<MarkedRead>(), read.marked)
        assertEquals(1, read.heldBack)
        assertEquals(ArticleState.NEW, article(ids.getValue("a")).state)

        val unstar = repo.setStarred(ids.values, starred = false)
        assertEquals(1, unstar.heldBack)
        assertTrue(article(ids.getValue("b")).starredAt != null)

        val star = repo.setStarred(ids.values, starred = true)
        assertEquals(listOf(ids["a"]), star.changed.map { it.articleId })
        assertEquals("undoing a star is unstarring, which waits too", 1, repo.undoStars(star))
        assertTrue(article(ids.getValue("a")).starredAt != null)
    }

    @Test
    fun undoingABatchUnstarPutsBackEachStarsOwnTimeSoTheyKeepTheirPlaceInLine() = runTest {
        val first = java.time.Instant.parse("2026-09-01T08:00:00Z")
        val second = java.time.Instant.parse("2026-09-02T08:00:00Z")
        val ids = articles("a" to ArticleState.NEW, "b" to ArticleState.DELIVERED, "c" to ArticleState.NEW, starred = mapOf("a" to first, "b" to second))

        val batch = repo.setStarred(ids.values, starred = false)
        assertEquals("c wasn't starred, so there's nothing to undo for it", setOf(ids["a"], ids["b"]), batch.changed.map { it.articleId }.toSet())
        assertEquals(null, article(ids.getValue("a")).starredAt)

        assertEquals(0, repo.undoStars(batch))
        assertEquals(first, article(ids.getValue("a")).starredAt)
        assertEquals(second, article(ids.getValue("b")).starredAt)
        assertEquals(null, article(ids.getValue("c")).starredAt)
    }

    /** Every source's feeds left out of the paper, by key, whichever source holds them now. */
    private suspend fun leftOutKeys() = db.sources().all().flatMap { db.sources().leftOut(it.id) }.map { it.key }
}

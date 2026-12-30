package com.app.newspaperss.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.app.newspaperss.edition.EditionBuilder
import com.app.newspaperss.testutil.DbRule
import com.app.newspaperss.testutil.TestApp
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * What the marks tapped in an unsent edition's contents mean for the edition afterwards: taking
 * the finishing tap back, and sending an edition some of which was already read on the phone.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = TestApp::class)
class EditionMarksTest {
    @get:Rule val tmp = TemporaryFolder()
    @get:Rule val dbRule = DbRule()
    private val db = dbRule.db

    private var now = Instant.parse("2026-12-01T08:00:00Z")
    private val clock = object : Clock() {
        override fun instant() = now
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId) = this
    }
    private val repo by lazy { EditionRepository(db, tmp.root, clock) }
    private val found = Instant.parse("2026-11-28T08:00:00Z")

    /**
     * A ready edition of one article per guid, all waiting in it; [starred] went in starred and
     * still are. From a feed, or with [ttrss] from a tt-rss account that syncs read status.
     */
    private fun edition(vararg guids: String, starred: Set<String> = emptySet(), ttrss: Boolean = false): Long = runBlocking {
        val source = db.sources().insert(SourceEntity(url = "https://example.com/feed", title = "Example News", kind = if (ttrss) SourceKind.TTRSS else SourceKind.FEED))
        val ids = guids.map { guid ->
            db.articles().insertIgnoring(
                ArticleEntity(
                    sourceId = source, guid = guid, url = "https://example.com/$guid", title = guid, state = ArticleState.IN_EDITION,
                    discoveredAt = found, starredAt = found.takeIf { guid in starred }, originId = "7".takeIf { ttrss },
                ),
            )
        }
        tmp.root.resolve("e.epub").writeText("epub")
        val id = db.editions().insert(EditionEntity(title = "Tuesday Morning Edition", status = EditionStatus.READY, fileName = "e.epub", articleCount = guids.size, minutes = 8.0))
        db.editions().insertArticles(
            guids.mapIndexed { i, guid ->
                EditionArticleEntity(editionId = id, articleId = ids[i], position = i, title = guid, sourceTitle = "Example News", minutes = 4.0, starred = guid in starred, stateBefore = ArticleState.NEW)
            },
        )
        id
    }

    private fun article(guid: String) = runBlocking { db.articles().byGuid(1, guid)!! }

    private fun idOf(guid: String) = article(guid).id

    private fun remembered(guid: String) = runBlocking { db.articles().deliveredAmong(listOf("https://example.com/$guid")).isNotEmpty() }

    private fun tap(edition: Long, guid: String): MarkTap = runBlocking {
        val (toggled, tap) = repo.tapMark(edition, idOf(guid))
        assertEquals(SourceRepository.Toggled.CHANGED, toggled)
        tap!!
    }

    /**
     * The finishing tap, then the edition marked sent: the Undo that was showing must not take an
     * article out of an edition that went, to go out again in the next.
     */
    @Test
    fun aTapIsNotUndoneOnceItsEditionWasSent() = runBlocking {
        val id = edition("only")
        val tap = tap(id, "only")
        repo.markSent(id)

        assertEquals(SourceRepository.Toggled.UNCHANGED, repo.undoMark(id, tap))

        assertEquals(EditionStatus.DELIVERED, db.editions().byId(id)!!.status)
        assertEquals(ArticleState.DELIVERED, article("only").state)
    }

    /**
     * Read before its edition went, an article keeps saying so, but it went to the e-reader with
     * the rest: its mark goes back to waiting, never to skipped, and its link stays remembered.
     */
    @Test
    fun anArticleReadBeforeItsEditionWentIsNotSkippedByATap() = runBlocking {
        val id = edition("read", "sent")
        tap(id, "read")
        repo.markSent(id)
        assertEquals(ArticleEnd.READ_HERE, article("read").ending)

        tap(id, "read")

        assertEquals("waiting again, not skipped", ArticleState.NEW to null, article("read").let { it.state to it.ending })
        assertTrue("still one that was sent", remembered("read"))
    }

    /** An Undo waits like a tap while an edition is being made, which may be taking the article. */
    @Test
    fun anUndoWaitsWhileAnEditionIsBeingMade() = runBlocking {
        val id = edition("only")
        val tap = tap(id, "only")
        val left = article("only")
        db.editions().insert(EditionEntity(title = "Being made", status = EditionStatus.BUILDING, createdAt = clock.instant()))

        assertEquals(SourceRepository.Toggled.HELD, repo.undoMark(id, tap))

        assertEquals(left, article("only"))
    }

    /** Nor once a newer edition has let it go: its articles are no longer its own. */
    @Test
    fun aTapIsNotUndoneOnceItsEditionWasLetGo() = runBlocking {
        val id = edition("only")
        val tap = tap(id, "only")
        db.editions().update(db.editions().byId(id)!!.copy(status = EditionStatus.FAILED, error = EditionBuilder.READ_NOTE, released = com.app.newspaperss.data.releasedBy(EditionBuilder.READ_NOTE)))
        val left = article("only")

        assertEquals(SourceRepository.Toggled.UNCHANGED, repo.undoMark(id, tap))

        assertEquals(left, article("only"))
    }

    /** Marked again since (here, skipped), the tap is no longer the last word on the article. */
    @Test
    fun aTapIsNotUndoneOnceTheArticleWasMarkedAgain() = runBlocking {
        val id = edition("only")
        val tap = tap(id, "only")
        repo.toggleDone(id, idOf("only"))
        assertEquals(ArticleEnd.SKIPPED, article("only").ending)

        assertEquals(SourceRepository.Toggled.UNCHANGED, repo.undoMark(id, tap))

        assertEquals(ArticleState.SKIPPED, article("only").state)
        assertTrue(repo.observeUndoable(id, tap).first().not())
    }

    /**
     * Undone, the article is as it was, to the field: its star, when it was found (so it doesn't
     * get a new week of waiting), and nothing left of the mark. The waiting copy of its link the
     * tap used up waits again, and the link is no longer remembered as gone out.
     */
    @Test
    fun undoingTheTapThatMarkedItReadPutsTheArticleBackAsItWas() = runBlocking {
        val id = edition("starred", starred = setOf("starred"))
        val other = db.sources().insert(SourceEntity(url = "https://other.example/feed", title = "Other"))
        val copy = db.articles().insertIgnoring(ArticleEntity(sourceId = other, guid = "copy", url = "https://example.com/starred", title = "copy", discoveredAt = found))
        val before = article("starred")

        val tap = tap(id, "starred")
        assertNull("the tap takes its star", article("starred").starredAt)
        assertEquals(ArticleState.DELIVERED, db.articles().byId(copy)!!.state)
        assertTrue(remembered("starred"))
        assertTrue(repo.observeUndoable(id, tap).first())

        now = now.plus(Duration.ofSeconds(5))
        assertEquals(SourceRepository.Toggled.CHANGED, repo.undoMark(id, tap))

        assertEquals(before, article("starred"))
        assertEquals(ArticleState.NEW, db.articles().byId(copy)!!.state)
        assertTrue("its link may come in again", !remembered("starred"))
    }

    /** The tap that skipped a read article, undone: read again as it was, its link remembered again from the same time. */
    @Test
    fun undoingTheTapThatSkippedItPutsTheReadArticleBackAsItWas() = runBlocking {
        val id = edition("only")
        tap(id, "only")
        val read = article("only")
        assertEquals(ArticleEnd.READ_HERE, read.ending)

        now = now.plus(Duration.ofSeconds(5))
        val tap = tap(id, "only")
        assertEquals(ArticleEnd.SKIPPED, article("only").ending)
        assertTrue("skipped, its link may come in again", !remembered("only"))

        now = now.plus(Duration.ofSeconds(5))
        assertEquals(SourceRepository.Toggled.CHANGED, repo.undoMark(id, tap))

        assertEquals(read, article("only"))
        assertTrue(remembered("only"))
        assertEquals(EditionFinish.READ, repo.finished(id))
    }

    /**
     * Sent, then "Didn't arrive? Mark as not sent": what was read, heard or skipped on the phone
     * before it went is as it was, and only what was still waiting comes back to wait. The clock
     * stands still, as a send within the same millisecond as a mark would have it.
     */
    @Test
    fun markedAsNotSentAnEditionKeepsWhatWasReadOrSkippedBeforeItWent() = runBlocking {
        val id = edition("waiting", "read", "heard", "skipped", starred = setOf("read", "waiting"))
        repo.toggleDone(id, idOf("read"))
        repo.markFinished(id, 2, heard = true)
        repeat(2) { repo.toggleDone(id, idOf("skipped")) }
        val before = listOf("read", "heard", "skipped").associateWith { article(it) }

        repo.markSent(id)

        assertEquals(EditionStatus.DELIVERED, db.editions().byId(id)!!.status)
        assertEquals("only the one still waiting was sent", ArticleEnd.SENT, article("waiting").ending)
        assertEquals("the rest keep how they ended", before, before.keys.associateWith { article(it) })

        assertTrue(repo.markNotSent(id))

        assertEquals(ArticleState.IN_EDITION, article("waiting").state)
        assertTrue("back with the star it went in with", article("waiting").starredAt != null)
        assertEquals(before, before.keys.associateWith { article(it) })
        assertNull("read on the phone, its star isn't given back to send it again", article("read").starredAt)
        assertTrue("what was read stays remembered", remembered("read") && remembered("heard"))
        assertTrue("what the send remembered is forgotten", !remembered("waiting"))
        assertNull("one article waits, so it's ready to send", repo.finished(id))
    }

    /**
     * What tt-rss hears of such an edition: read, for what was sent and what was read on the
     * phone, never for the skipped one; and marked as not sent, unread again only for the one the
     * send had marked, not for the one read on the phone.
     */
    @Test
    fun ttrssHearsUnreadOnlyOfWhatMarkAsNotSentTookBack() = runBlocking {
        val id = edition("waiting", "read", "skipped", ttrss = true)
        repo.toggleDone(id, idOf("read"))
        repeat(2) { repo.toggleDone(id, idOf("skipped")) }

        repo.markSent(id)
        assertEquals(setOf("waiting", "read"), db.articles().ttrssInEdition(id).map { it.guid }.toSet())

        repo.markNotSent(id)
        assertEquals(listOf("waiting"), db.articles().ttrssUnsentInEdition(id).map { it.guid })
    }

    /** An edition finished on the phone, sent and marked as not sent, is finished again: not ready to send, its articles not due for another edition. */
    @Test
    fun anEditionReadOnThePhoneIsReadAgainAfterMarkAsNotSent() = runBlocking {
        val id = edition("first", "second")
        repo.toggleDone(id, idOf("first"))
        repo.toggleDone(id, idOf("second"))
        assertEquals(EditionFinish.READ, repo.finished(id))

        repo.markSent(id)
        assertTrue(repo.markNotSent(id))

        assertEquals(EditionFinish.READ, repo.finished(id))
        assertEquals(listOf(ArticleEnd.READ_HERE, ArticleEnd.READ_HERE), listOf("first", "second").map { article(it).ending })
        assertTrue(db.articles().buildCandidates().isEmpty())
    }

    /** The list of editions comes with how its ready ones finished, in one reading: sent, an edition is no longer in both. */
    @Test
    fun theEditionsComeWithHowTheReadyOnesFinished() = runBlocking {
        val id = edition("only")
        assertEquals(emptyMap<Long, EditionFinish>(), repo.observeAllWithFinished().first().finished)

        repo.toggleDone(id, idOf("only"))
        val finished = repo.observeAllWithFinished().first()
        assertEquals(listOf(EditionStatus.READY), finished.editions.map { it.status })
        assertEquals(mapOf(id to EditionFinish.READ), finished.finished)

        repo.markSent(id)
        val sent = repo.observeAllWithFinished().first()
        assertEquals(listOf(EditionStatus.DELIVERED), sent.editions.map { it.status })
        assertEquals(emptyMap<Long, EditionFinish>(), sent.finished)
    }
}

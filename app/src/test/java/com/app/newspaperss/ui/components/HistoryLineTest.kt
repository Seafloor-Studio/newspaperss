package com.app.newspaperss.ui.components

import com.app.newspaperss.data.ArticleEnd
import com.app.newspaperss.data.ArticleEntity
import com.app.newspaperss.data.ArticleHistory
import com.app.newspaperss.data.ArticleState
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.Locale

class HistoryLineTest {
    // A Thursday.
    private val now = Instant.parse("2026-10-01T12:00:00Z")

    private fun article(state: ArticleState, foundAgo: Duration = Duration.ofDays(1), starred: Boolean = false) = ArticleEntity(
        id = 1, sourceId = 1, guid = "g", url = "https://example.com/a", title = "A", state = state,
        discoveredAt = now.minus(foundAgo), starredAt = if (starred) now else null,
    )

    private fun line(article: ArticleEntity, history: ArticleHistory? = null, expires: Boolean = true) =
        historyLine(article, history, expires, now = now, zone = ZoneOffset.UTC, locale = Locale.ENGLISH)

    /** Days left count down the week a waiting article has, so the reader can star it before it goes. */
    @Test
    fun aWaitingArticleSaysHowLongItHasLeft() {
        assertEquals("Waiting, 6 days left", line(article(ArticleState.NEW, foundAgo = Duration.ofDays(1))))
        assertEquals("Waiting, 2 days left", line(article(ArticleState.NEW, foundAgo = Duration.ofDays(5).plusHours(1))))
        assertEquals("Waiting, last day", line(article(ArticleState.NEW, foundAgo = Duration.ofDays(6).plusHours(3))))
        assertEquals("overdue until the next sync expires it", "Waiting, last day", line(article(ArticleState.NEW, foundAgo = Duration.ofDays(8))))
        assertEquals("a saved link never expires", "Waiting", line(article(ArticleState.NEW), expires = false))
    }

    @Test
    fun aStarIsTheNextEditionWhateverElseHappened() {
        assertEquals("In your next edition", line(article(ArticleState.DELIVERED, starred = true)))
        assertEquals("In your next edition", line(article(ArticleState.NEW, starred = true)))
    }

    /** Editions leave paused sources out, so a star there mustn't promise the next one. */
    @Test
    fun aStarOnAPausedSourceWaits() {
        assertEquals("Starred, source paused", historyLine(article(ArticleState.NEW, starred = true), null, expires = true, paused = true, now = now))
    }

    @Test
    fun anArticleInAnUnsentEditionNamesItsDay() {
        val inEdition = article(ArticleState.IN_EDITION, starred = true)
        assertEquals("In Thursday's edition", line(inEdition, ArticleHistory(1, null, "Thursday Morning Edition, Oct 1")))
        assertEquals("In Friday's edition", line(inEdition, ArticleHistory(1, null, "Friday Morning Edition, Oct 2 (2)")))
        assertEquals("In an unsent edition", line(inEdition, ArticleHistory(1, null, "Special issue")))
        assertEquals("In an unsent edition", line(inEdition))
    }

    @Test
    fun aSentArticleSaysWhen() {
        fun sent(at: String) = line(article(ArticleState.DELIVERED), ArticleHistory(1, Instant.parse(at), null))
        assertEquals("Sent today", sent("2026-10-01T06:00:00Z"))
        assertEquals("Sent yesterday", sent("2026-09-30T20:00:00Z"))
        assertEquals("Sent Saturday", sent("2026-09-26T08:00:00Z"))
        assertEquals("Sent Sep 24", sent("2026-09-24T08:00:00Z"))
        assertEquals("when it went out is forgotten after a while", "Sent", line(article(ArticleState.DELIVERED)))
    }

    /**
     * One finished on the phone has its link remembered as sent, so its copies don't come again,
     * but it never left the phone: it mustn't say "Sent".
     */
    @Test
    fun oneFinishedOnThePhoneSaysSoThoughItsLinkIsRememberedAsSent() {
        val remembered = ArticleHistory(1, Instant.parse("2026-09-29T08:00:00Z"), null)
        assertEquals("Read", line(article(ArticleState.DELIVERED).copy(ending = ArticleEnd.READ_HERE), remembered))
        assertEquals("Read", line(article(ArticleState.DELIVERED).copy(ending = ArticleEnd.HEARD_HERE), remembered))
        assertEquals("Sent Tuesday", line(article(ArticleState.DELIVERED).copy(ending = ArticleEnd.SENT), remembered))
    }

    /** "Read" is said only of what was read: a skipped or expired article never is, whatever state holds it. */
    @Test
    fun oneThatNeverReachedTheReaderSaysWhyAndIsNeverCalledRead() {
        assertEquals("Skipped", line(article(ArticleState.SKIPPED).copy(ending = ArticleEnd.SKIPPED)))
        assertEquals("expired for an account that marks those read", "Expired", line(article(ArticleState.SKIPPED).copy(ending = ArticleEnd.EXPIRED)))
        assertEquals("Expired", line(article(ArticleState.EXPIRED).copy(ending = ArticleEnd.EXPIRED)))
        assertEquals("a paid post that let in, then got old", "Expired", line(article(ArticleState.EXPIRED).copy(paidOnly = true)))
        assertEquals("Expired", standingWord(ArticleState.EXPIRED, ArticleEnd.EXPIRED, paidSkipped = false))
        assertEquals("the word its row starts with", "Skipped", standingWord(ArticleState.EXPIRED, ArticleEnd.EXPIRED, paidSkipped = true))
    }

    /** Read where it came from is "Read" or "Skipped" as its account counts it, with the mark to match. */
    @Test
    fun oneReadWhereItCameFromSaysReadOrSkippedAsItsMarkDoes() {
        val readThere = article(ArticleState.SKIPPED).copy(ending = ArticleEnd.READ_ELSEWHERE)
        val ticked = article(ArticleState.DELIVERED).copy(ending = ArticleEnd.READ_ELSEWHERE)
        assertEquals("Read", line(readThere))
        assertEquals("Read", line(ticked, expires = false))
        assertEquals("✓", statusMark(ticked.state, ticked.ending))
        val skippedThere = article(ArticleState.SKIPPED).copy(ending = ArticleEnd.SKIPPED_ELSEWHERE)
        assertEquals("Skipped", line(skippedThere))
        assertEquals("○", statusMark(skippedThere.state, skippedThere.ending))
    }

    /** Done before endings were recorded: a skipped one says what its mark (○) says. */
    @Test
    fun oneFromBeforeEndingsWereRecordedSaysWhatCanBeTold() {
        assertEquals("Skipped", line(article(ArticleState.SKIPPED)))
        assertEquals("Expired", line(article(ArticleState.EXPIRED)))
        assertEquals("Sent", line(article(ArticleState.DELIVERED)))
    }

    /** ✓ only for what reached the reader; a done article that didn't has ○, whichever state holds it. */
    @Test
    fun theMarkSaysWhetherItReachedTheReader() {
        fun mark(state: ArticleState, ending: ArticleEnd? = null) = statusMark(state, ending)
        assertEquals("●", mark(ArticleState.NEW))
        assertEquals("●", mark(ArticleState.IN_EDITION))
        assertEquals("an ending left from before it was brought back doesn't count", "●", mark(ArticleState.IN_EDITION, ArticleEnd.SENT))
        assertEquals(
            listOf("✓", "✓", "✓", "✓"),
            listOf(ArticleEnd.SENT, ArticleEnd.READ_HERE, ArticleEnd.HEARD_HERE).map { mark(ArticleState.DELIVERED, it) } + mark(ArticleState.SKIPPED, ArticleEnd.READ_ELSEWHERE),
        )
        assertEquals(listOf("○", "○", "○"), listOf(mark(ArticleState.SKIPPED, ArticleEnd.SKIPPED), mark(ArticleState.SKIPPED, ArticleEnd.EXPIRED), mark(ArticleState.EXPIRED, ArticleEnd.EXPIRED)))
        assertEquals("from before endings were recorded", listOf("✓", "○", "○"), listOf(ArticleState.DELIVERED, ArticleState.SKIPPED, ArticleState.EXPIRED).map { mark(it) })
    }

    /** A paid post its source skipped didn't wait too long; it says why it never went in. */
    @Test
    fun aSkippedPaidPostSaysSo() {
        assertEquals("Skipped: nothing free", line(article(ArticleState.EXPIRED).copy(paidOnly = true, paidSkipped = true)))
        assertEquals("Skipped: nothing free", line(article(ArticleState.EXPIRED).copy(paidOnly = true, paidSkipped = true, ending = ArticleEnd.EXPIRED)))
    }
}

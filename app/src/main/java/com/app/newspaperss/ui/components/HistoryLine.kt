package com.app.newspaperss.ui.components

import com.app.newspaperss.data.ArticleEnd
import com.app.newspaperss.data.ArticleEntity
import com.app.newspaperss.data.ArticleHistory
import com.app.newspaperss.data.ArticleState
import com.app.newspaperss.data.FeedSync
import com.app.newspaperss.data.reachedReader
import com.app.newspaperss.data.sentInEdition
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale

/**
 * The few words under an article's title saying what has happened to it: waiting (and for how
 * long more, if it [expires]), in the next edition, in an unsent edition, or how it ended
 * ([endingLine]). [history] names the day it went out or the edition holding it, where known. A
 * star on a [paused] source's article waits, since editions leave paused sources out.
 * [fromTtrss] says where one read elsewhere was read.
 */
fun historyLine(
    article: ArticleEntity,
    history: ArticleHistory?,
    expires: Boolean,
    paused: Boolean = false,
    fromTtrss: Boolean = false,
    now: Instant = Instant.now(),
    zone: ZoneId = ZoneId.systemDefault(),
    locale: Locale = Locale.getDefault(),
): String {
    if (article.starredAt != null && article.state != ArticleState.IN_EDITION) {
        return if (paused) "Starred, source paused" else "In your next edition"
    }
    return when (article.state) {
        ArticleState.NEW -> if (expires) "Waiting, ${timeLeft(article.discoveredAt, now)}" else "Waiting"
        ArticleState.IN_EDITION -> editionDay(history?.editionTitle)?.let { "In $it's edition" } ?: "In an unsent edition"
        ArticleState.DELIVERED, ArticleState.SKIPPED, ArticleState.EXPIRED ->
            endingLine(article.state, article.ending, article.paidSkipped, history?.sentAt?.let { dayOf(it, now, zone, locale) }, fromTtrss)
    }
}

/** A row's mark: ● still to reach the reader, ✓ it did, ○ done without reaching her. */
internal fun statusMark(state: ArticleState, ending: ArticleEnd?): String = when {
    state == ArticleState.NEW || state == ArticleState.IN_EDITION -> "●"
    reachedReader(state, ending) -> "✓"
    else -> "○"
}

/**
 * How a done article ended, in a few words; [sentDay] is the day its link went out, where known.
 * "Read" is said only of one the reader did read, so one from before endings were recorded that
 * was skipped, read in tt-rss or expired for an account that marks those read says it can't tell.
 * Read elsewhere is in tt-rss only for an article [fromTtrss]: an imported link was ticked or
 * archived wherever it was saved.
 */
internal fun endingLine(state: ArticleState, ending: ArticleEnd?, paidSkipped: Boolean, sentDay: String?, fromTtrss: Boolean): String = when {
    state == ArticleState.EXPIRED && paidSkipped -> "Skipped: nothing free"
    sentInEdition(state, ending) -> sentDay?.let { "Sent $it" } ?: "Sent"
    ending == ArticleEnd.READ_HERE -> "Read on phone"
    ending == ArticleEnd.HEARD_HERE -> "Heard on phone"
    ending == ArticleEnd.READ_ELSEWHERE -> if (fromTtrss) "Read in tt-rss" else "Read elsewhere"
    ending == ArticleEnd.SKIPPED || ending == ArticleEnd.SKIPPED_ELSEWHERE -> "Skipped"
    ending == null && state == ArticleState.SKIPPED -> "Skipped or read elsewhere"
    // Not "too old": a list's newest-only cap and leaving a feed out expire articles too.
    else -> "Expired"
}

/** Counted in whole days, rounding up, so the last day reads as such until the next sync expires it. */
private fun timeLeft(discoveredAt: Instant, now: Instant): String {
    val left = Duration.between(now, discoveredAt.plus(FeedSync.KEEP_WAITING))
    val days = (left.toHours() + 23) / 24
    return if (days <= 1) "last day" else "$days days left"
}

/** An edition's day, from its title ("Thursday Morning Edition, Oct 2"); titles are always English. */
internal fun editionDay(title: String?): String? =
    title?.substringBefore(' ')?.takeIf { word -> DayOfWeek.entries.any { it.getDisplayName(TextStyle.FULL, Locale.ENGLISH) == word } }

/** "today", "yesterday", a weekday within the last week, else a short date. The weekday is English, like the rest of the line. */
internal fun dayOf(at: Instant, now: Instant, zone: ZoneId, locale: Locale): String {
    val date = at.atZone(zone).toLocalDate()
    val today = now.atZone(zone).toLocalDate()
    return when {
        date == today -> "today"
        date == today.minusDays(1) -> "yesterday"
        date.isAfter(today.minusDays(7)) -> date.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.ENGLISH)
        else -> DateTimeFormatter.ofPattern("MMM d", locale).format(date)
    }
}

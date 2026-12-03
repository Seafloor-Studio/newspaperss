package com.app.newspaperss.data

import androidx.room.withTransaction
import java.time.Instant

/**
 * An edition's articles sent with it: used up, their links remembered as gone out [now], and other
 * waiting copies of those links used up with them, so a link goes out once. One the reader had
 * skipped stays skipped, and takes the waiting copies of its link with it. One that had reached
 * her already (read or heard on the phone) is left as it is, link, copies and all: its own mark
 * saw to those, and its link keeps the time that mark remembered it, which is what lets "Mark as
 * not sent" take back the send and nothing else.
 */
internal suspend fun AppDatabase.sendOut(articleIds: List<Long>, now: Instant) {
    val skipped = articles().skippedAmong(articleIds).toSet()
    val read = articles().usedUpAmong(articleIds).toSet()
    articles().setSent(articleIds)
    articles().rememberDelivered(articleIds - read, now)
    articles().deliverCopies(articleIds - skipped - read)
    articles().skipCopies(skipped.toList())
    articles().unstarCopies(articleIds)
}

/**
 * Marks one article done on its own, as [ending] says: read or heard on the phone. One that has
 * been out in a sent edition is sent again instead, so that marking it not done and done again
 * can't turn it into one that can be skipped. Its link is remembered as gone out, unless it
 * already is, which keeps the day it went; and the link's other waiting copies are used up.
 */
internal suspend fun AppDatabase.markDone(article: ArticleEntity, now: Instant, ending: ArticleEnd) {
    val sent = articles().inSentEdition(article.id)
    val ended = if (sent) ArticleEnd.SENT else ending
    val remembered = article.url.isEmpty() || articles().deliveredAmong(listOf(article.url)).isNotEmpty()
    articles().setDelivered(listOf(article.id), ended)
    if (!remembered) {
        articles().rememberDelivered(listOf(article.id), articles().sentAt(article.id)?.takeIf { sent } ?: now)
        // Only a memory this mark made is one that taking the mark back may forget.
        if (!sent) articles().setRememberedAt(article.id, now)
    }
    articles().useUpCopies(article.id, ended)
    articles().unstarCopies(listOf(article.id))
}

/**
 * The mark a tap would leave on an article with this one, as [stepMark] steps it: for a screen to
 * tell, before the tap is done, what it will make of the edition. Which ✓ it is doesn't matter there.
 */
internal fun steppedMark(state: ArticleState, ending: ArticleEnd?): Pair<ArticleState, ArticleEnd?> = when {
    state == ArticleState.NEW || state == ArticleState.IN_EDITION -> ArticleState.DELIVERED to ArticleEnd.READ_HERE
    reachedReader(state, ending) && !sentInEdition(state, ending) -> ArticleState.SKIPPED to ArticleEnd.SKIPPED
    else -> ArticleState.IN_EDITION to null
}

/**
 * A tap on an article's mark, the same on a source's page and in an edition's contents. It steps
 * round: not done (●), read on the phone (✓), skipped (○), not done again. One that went out in a
 * sent edition, read before it went or not, only goes between ✓ and ●: what went to the e-reader
 * was never skipped.
 *
 * Every skip by tap passes through ✓, so ✓ to ○ takes back what ● to ✓ did, leaving the article
 * as [ArticleDao.skipAll] would have: the copies it used up come back, and its link is forgotten
 * if that mark is what remembered it. A copy another article's mark used up is skipped alone.
 * The stars [markDone] cleared on copies stay cleared: nothing remembers them.
 *
 * Held while an edition is being made for an article it may be taking: a waiting one, or a
 * starred done one.
 */
internal suspend fun AppDatabase.stepMark(articleId: Long, now: Instant): SourceRepository.Toggled = withTransaction {
    val article = articles().byId(articleId) ?: return@withTransaction SourceRepository.Toggled.UNCHANGED
    val notDone = article.state == ArticleState.NEW || article.state == ArticleState.IN_EDITION
    // One read before its edition went keeps that ending, and went to the e-reader all the same.
    val toSkip = !notDone && reachedReader(article.state, article.ending) && !sentInEdition(article.state, article.ending) &&
        !articles().inSentEdition(articleId)
    val candidate = article.state == ArticleState.NEW || (toSkip && article.starredAt != null)
    when {
        (notDone || toSkip) && candidate && editions().buildingSince(now.minus(BUILD_HOLD)) -> SourceRepository.Toggled.HELD
        notDone -> {
            markDone(article, now, ArticleEnd.READ_HERE)
            SourceRepository.Toggled.CHANGED
        }
        toSkip -> {
            // Read or heard here and reported so: for an account that leaves skips unread in
            // tt-rss, this skip is unread there too. Not one she read there herself.
            val reportedHere = article.reportedRead && (article.ending == ArticleEnd.READ_HERE || article.ending == ArticleEnd.HEARD_HERE)
            val unreadThere = reportedHere && sources().byId(article.sourceId)?.let { it.kind == SourceKind.TTRSS && it.markReadOnServer && !it.markExpiredRead } == true
            articles().skipDone(articleId)
            if (unreadThere) articles().setTellUnread(articleId)
            // One read in tt-rss used nothing up.
            if (article.state == ArticleState.DELIVERED) {
                if (article.usedUpBy == null) articles().bringBackCopies(articleId, now)
                article.rememberedAt?.let { articles().forgetRemembered(articleId, it) }
            }
            SourceRepository.Toggled.CHANGED
        }
        else -> if (articles().markNotDone(articleId, now) > 0) SourceRepository.Toggled.CHANGED else SourceRepository.Toggled.UNCHANGED
    }
}

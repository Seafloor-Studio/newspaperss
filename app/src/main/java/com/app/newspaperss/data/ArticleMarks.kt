package com.app.newspaperss.data

import androidx.room.withTransaction
import java.time.Instant

/**
 * Uses articles up, as [ending] says: sent, or finished on the phone. Their links are remembered
 * as sent, and other waiting copies of them used up with them, so a link goes out once.
 */
internal suspend fun AppDatabase.useUp(articleIds: List<Long>, now: Instant, ending: ArticleEnd) {
    articles().setDelivered(articleIds, ending)
    articles().rememberDelivered(articleIds, now)
    articles().deliverCopies(articleIds, ending)
    articles().unstarCopies(articleIds)
}

/**
 * A tap on an article's mark, the same on a source's page and in an edition's contents. It steps
 * round: not done (●), read on the phone (✓), skipped (○), not done again. One sent in an edition
 * only goes between ✓ and ●: what went to the e-reader was never skipped.
 *
 * Every skip by tap passes through ✓, so ✓ to ○ takes back what ● to ✓ did, leaving the article
 * as [ArticleDao.skipAll] would have: its link is forgotten and the copies it used up wait again.
 * Not the stars [useUp] cleared on those copies, which nothing remembers.
 *
 * Held while an edition is being made for an article it may be taking: a waiting one, or a
 * starred done one.
 */
internal suspend fun AppDatabase.stepMark(articleId: Long, now: Instant): SourceRepository.Toggled = withTransaction {
    val article = articles().byId(articleId) ?: return@withTransaction SourceRepository.Toggled.UNCHANGED
    val notDone = article.state == ArticleState.NEW || article.state == ArticleState.IN_EDITION
    val toSkip = !notDone && reachedReader(article.state, article.ending) && !sentInEdition(article.state, article.ending)
    val candidate = article.state == ArticleState.NEW || (toSkip && article.starredAt != null)
    when {
        (notDone || toSkip) && candidate && editions().buildingSince(now.minus(BUILD_HOLD)) -> SourceRepository.Toggled.HELD
        notDone -> {
            useUp(listOf(articleId), now, ArticleEnd.READ_HERE)
            SourceRepository.Toggled.CHANGED
        }
        toSkip -> {
            articles().skipDone(articleId)
            // One read in tt-rss used nothing up.
            if (article.state == ArticleState.DELIVERED) {
                article.ending?.let { articles().bringBackCopies(articleId, it) }
                articles().forgetUnlessSent(articleId)
            }
            SourceRepository.Toggled.CHANGED
        }
        else -> if (articles().markNotDone(articleId, now) > 0) SourceRepository.Toggled.CHANGED else SourceRepository.Toggled.UNCHANGED
    }
}

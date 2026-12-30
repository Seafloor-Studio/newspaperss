package com.app.newspaperss.data

import android.util.Log
import androidx.room.withTransaction
import com.app.newspaperss.delivery.KindleSend
import com.app.newspaperss.delivery.KindleSends
import com.app.newspaperss.delivery.EditionEmail
import com.app.newspaperss.edition.EditionBuilder
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import java.io.File
import java.time.Clock

/**
 * The editions, newest first, and how those among them have finished whose articles say so now
 * ([EditionRepository.observeAllWithFinished]): the ready ones, and those let go as not sent
 * whose articles are all done since ([finishedSince]).
 */
data class EditionsNow(val editions: List<EditionEntity>, val finished: Map<Long, EditionFinish>)

/**
 * A tap on an article's mark in an edition's contents: the article [before] it and as it left it
 * ([after]), which is what [EditionRepository.undoMark] puts back and checks.
 */
data class MarkTap(val before: ArticleEntity, val after: ArticleEntity)

/**
 * @param onDelivered called with an edition's id the first time it's delivered, for work that
 *   follows delivery (taking its notification down), not again if it's sent again after being marked
 *   as not sent. Like [onTtrssChanged], it must return quickly.
 * @param onTtrssChanged called with an edition's id once it's delivered, or marked as not sent,
 *   with tt-rss articles in it, to mark them read or unread on the server to match. It must
 *   return quickly and leave the work to run elsewhere: delivery doesn't wait for tt-rss.
 * @param onTtrssArticleChanged like [onTtrssChanged], for one tt-rss article marked sent on its
 *   own or brought back (see [toggleDone]).
 * @param kindleSends told how each edition was delivered, for the note after a send to a Kindle.
 */
class EditionRepository(
    private val db: AppDatabase,
    val editionsDir: File,
    private val clock: Clock = Clock.systemUTC(),
    private val kindleSends: KindleSends = KindleSends(),
    private val onDelivered: (editionId: Long) -> Unit = {},
    private val onTtrssChanged: (editionId: Long) -> Unit = {},
    private val onTtrssArticleChanged: (articleId: Long) -> Unit = {},
    /** An edition's book was deleted (the edition, or only its file when old): Listen lets it go. */
    private val onFileGone: (editionId: Long) -> Unit = {},
    /** Phone feeds moved to tt-rss: paused, but still in the paper (see [FeedMoves]). */
    private val retiring: suspend () -> Set<Long> = { emptySet() },
) {
    fun observeAll(): Flow<List<EditionEntity>> = db.editions().observeAll()

    fun observe(id: Long): Flow<EditionEntity?> = db.editions().observe(id)

    fun observeArticles(id: Long): Flow<List<EditionArticleEntity>> = db.editions().observeArticles(id)

    fun observeContents(id: Long): Flow<List<EditionContent>> = db.editions().observeContents(id)

    suspend fun byId(id: Long): EditionEntity? = db.editions().byId(id)

    /**
     * [observeAll] with [observeFinished], from one reading of the database: each list comes with
     * how its own ready editions have finished, never with the answer for the list before or
     * after it. It reads articles, as [observeFinished] does, and speaks only on a change.
     */
    fun observeAllWithFinished(): Flow<EditionsNow> = db.editions().observeAllWithMarks(EditionBuilder.NOT_SENT_NOTES).map { rows ->
        val byEdition = rows.groupBy { it.edition }
        EditionsNow(
            editions = byEdition.keys.toList(),
            finished = byEdition.mapNotNull { (edition, marks) ->
                val now = marks.filter { it.markId != null }.map { EditionMark(edition.id, it.state, it.ending) }
                (if (edition.status == EditionStatus.READY) finishOf(now) else finishedSince(now, starred = marks.any { it.starred }))?.let { edition.id to it }
            }.toMap(),
        )
    }.distinctUntilChanged()

    /**
     * The ready editions that have finished by themselves (see [finishOf]), and how. It reads
     * articles, which a sync writes often, so it only says anything when the answer changes.
     */
    fun observeFinished(): Flow<Map<Long, EditionFinish>> = db.editions().observeReadyMarks().map { rows ->
        rows.groupBy { it.editionId }.mapNotNull { (id, marks) -> finishOf(marks)?.let { id to it } }.toMap()
    }.distinctUntilChanged()

    /** How edition [id] has finished, or null while it's ready to send, or isn't a ready edition at all. */
    suspend fun finished(id: Long): EditionFinish? = finishOf(db.editions().readyMarks(id))

    /** The [EditionEmail] body for an edition, or null once it's been deleted. */
    fun observeEmailBody(id: Long): Flow<String?> = combine(observe(id), observeArticles(id)) { edition, articles ->
        edition?.takeIf { it.status != EditionStatus.DELETED }?.let { EditionEmail.body(it.title, articles) }
    }

    suspend fun emailBody(id: Long): String? = observeEmailBody(id).first()

    fun fileOf(edition: EditionEntity): File? = edition.fileName?.let { File(editionsDir, it) }?.takeIf { it.exists() }

    /**
     * The reader handed an edition to an app: a ready one, or one released as not sent whose
     * Send was still to hand (a share sheet left open, a notification, Today), as
     * [markSentByHand] says.
     *
     * @param sentWith the package of the app picked in the share sheet, if it said.
     */
    suspend fun markSent(id: Long, sentWith: String? = null) {
        markDelivered(id, onlyIfReady = true, orNotSent = true)
        // After markDelivered, which clears the note: a Send again with Kindle is noted too. Not
        // for a send it didn't record (a released one, while a build runs), with nothing sent to wait for.
        if (sentWith != null && delivered(id)) kindleSends.record(id, sentWith)
    }

    /**
     * The reader says they sent an edition: a ready one, or one released as not sent because a
     * newer one was made first (see [notSent]). The released one's articles are marked delivered
     * too, even any taken into a newer edition since: they went out in this one. A released one
     * waits while an edition is being made, which may be taking its articles: the build would
     * put them back in an edition after this marked them delivered.
     */
    suspend fun markSentByHand(id: Long) = markDelivered(id, onlyIfReady = true, orNotSent = true)

    /** Released as not sent when a newer edition was made, and still here to have been sent another way. */
    fun notSent(edition: EditionEntity): Boolean =
        EditionBuilder.released(edition) && fileOf(edition) != null

    /**
     * The reader's mail app was opened, or picked, to email an edition to their Kindle's own
     * address. Like picking an app in the share sheet, that's as close as the app gets to knowing
     * it was sent; see [markSent].
     */
    suspend fun markEmailedToKindle(id: Long) {
        markDelivered(id, onlyIfReady = true, orNotSent = true)
        if (delivered(id)) kindleSends.record(id, KindleSend.EMAIL)
    }

    /**
     * The mark of one article of edition [editionId] tapped (see [stepMark]). Done on its own, it
     * reached the reader in this edition, so it won't come back for another, whether or not the
     * edition is ever sent; not done again, it's back in this one while it's unsent, else waiting
     * for the next. A waiting one (its edition let go unsent) isn't marked while an edition is
     * being made, which may be taking it.
     *
     * @param onlyMark marks one that hasn't reached the reader (not done, skipped or expired)
     *   done, as [ending] says, and changes nothing else.
     * @return what the tap did; HELD when an edition being made holds the article.
     */
    suspend fun toggleDone(editionId: Long, articleId: Long, onlyMark: Boolean = false, ending: ArticleEnd = ArticleEnd.READ_HERE): SourceRepository.Toggled =
        toggle(editionId, articleId, onlyMark, ending).first

    /**
     * [toggleDone] for a tap on a mark in the contents, with what [undoMark] needs to take it back
     * if it changed the article.
     */
    suspend fun tapMark(editionId: Long, articleId: Long): Pair<SourceRepository.Toggled, MarkTap?> =
        toggle(editionId, articleId, onlyMark = false, ending = ArticleEnd.READ_HERE)

    private suspend fun toggle(editionId: Long, articleId: Long, onlyMark: Boolean, ending: ArticleEnd): Pair<SourceRepository.Toggled, MarkTap?> {
        val (toggled, tap) = db.withTransaction {
            if (articleId !in db.editions().articleIds(editionId)) return@withTransaction SourceRepository.Toggled.UNCHANGED to null
            val article = db.articles().byId(articleId) ?: return@withTransaction SourceRepository.Toggled.UNCHANGED to null
            val toggled = if (!onlyMark) db.stepMark(articleId, clock.instant()) else {
                val notDone = article.state.waiting
                // What a build may be taking: a waiting one, or a skipped or expired one starred since.
                val candidate = article.state == ArticleState.NEW || (!notDone && article.starredAt != null)
                when {
                    !notDone && reachedReader(article.state, article.ending) -> SourceRepository.Toggled.UNCHANGED
                    candidate && db.editions().buildingSince(clock.instant().minus(BUILD_HOLD)) -> SourceRepository.Toggled.HELD
                    else -> {
                        db.markDone(article, clock.instant(), ending)
                        SourceRepository.Toggled.CHANGED
                    }
                }
            }
            // Without the feed's text, which nothing here reads and an Undo would hold on to.
            val after = db.articles().byId(articleId)?.takeIf { toggled == SourceRepository.Toggled.CHANGED }
            toggled to after?.let { MarkTap(article.copy(feedHtml = null), it.copy(feedHtml = null)) }
        }
        if (toggled == SourceRepository.Toggled.CHANGED) tellTtrss(articleId)
        return toggled to tap
    }

    /** One article's mark changed: tt-rss hears of it, and of the copies of its link that went with it. */
    private suspend fun tellTtrss(articleId: Long) {
        // A plain feed's article too: sending it may have used up a tt-rss copy of its link.
        if (db.articles().ttrssArticle(articleId) == null && db.articles().ttrssSentWithLink(articleId).isEmpty()) return
        try {
            onTtrssArticleChanged(articleId)
        } catch (e: Exception) {
            // Changed either way; tt-rss catches up at its next sync.
            Log.w(TAG, "Couldn't schedule marking a tt-rss article: ${e.javaClass.name}")
        }
    }

    /**
     * The article at [position] read to its end on the phone ("Next" followed), or with [heard]
     * heard through in Listen: done on its own, as [toggleDone] does, unless it reached the reader
     * already. A skipped or expired one did after all. Never the other way: reading it again
     * doesn't bring it back.
     */
    suspend fun markFinished(editionId: Long, position: Int, heard: Boolean = false): Boolean {
        val articleId = db.editions().articleIdAt(editionId, position) ?: return false
        // Decided in toggleDone's transaction: Listen and a "Next" tap can finish the same article at once.
        return toggleDone(editionId, articleId, onlyMark = true, ending = if (heard) ArticleEnd.HEARD_HERE else ArticleEnd.READ_HERE) == SourceRepository.Toggled.CHANGED
    }

    /**
     * Undoes a tap on a mark in an edition's contents ([tapMark]): the article as it was, star
     * and all, and what the tap used up or gave back with it (the waiting copies of its link, the
     * memory of the link going out). Only while the edition is still ready and the article still
     * stands as the tap left it: sent or let go since, or marked again, the tap is no longer the
     * last word and undoing it would take an article out of an edition that went, or over a newer
     * mark. The stars a ● to ✓ tap cleared on copies of the link stay cleared: nothing remembers them.
     *
     * @return CHANGED if it was undone, UNCHANGED if it no longer can be, HELD while an edition is
     *   being made, which may be taking the article: the same hold a tap has.
     */
    suspend fun undoMark(editionId: Long, tap: MarkTap): SourceRepository.Toggled {
        val before = tap.before
        val id = before.id
        val now = clock.instant()
        if (db.editions().buildingSince(now.minus(BUILD_HOLD))) return SourceRepository.Toggled.HELD
        val undone = db.withTransaction {
            if (db.editions().byId(editionId)?.status != EditionStatus.READY || id !in db.editions().articleIds(editionId)) return@withTransaction false
            val article = db.articles().byId(id) ?: return@withTransaction false
            if (article.state != tap.after.state || article.ending != tap.after.ending) return@withTransaction false
            val toNotDone = before.state.waiting
            // What tt-rss has and is to be told: as before the tap if nothing was told since, else
            // as marking it not done ([ArticleDao.markNotDone]) or done again leaves them.
            val (reportedRead, tellUnread) = when {
                article.reportedRead == tap.after.reportedRead && article.tellUnread == tap.after.tellUnread -> before.reportedRead to before.tellUnread
                toNotDone -> article.reportedRead to (db.articles().ttrssArticle(id) != null)
                else -> (article.reportedRead && !article.tellUnread) to false
            }
            // Copies the tap used up come back before the article does, and the link is forgotten
            // after: forgetting looks for a copy still used up.
            if (toNotDone) db.articles().bringBackCopies(id, now)
            db.articles().restoreMark(
                id, before.state, before.ending, before.starredAt, before.discoveredAt, before.paidSkipped,
                before.usedUpBy, before.rememberedAt, reportedRead, tellUnread,
            )
            if (toNotDone) {
                article.rememberedAt?.let { db.articles().forgetRemembered(id, it) }
            } else if (before.state == ArticleState.DELIVERED) {
                // A ✓ to ○ tap gave back what the ✓ had used up ([stepMark]): used up again.
                if (before.usedUpBy == null) before.ending?.let { db.articles().useUpCopies(id, it) }
                before.rememberedAt?.takeIf { before.url.isNotEmpty() && db.articles().deliveredAmong(listOf(before.url)).isEmpty() }
                    ?.let { db.articles().rememberDelivered(listOf(id), it) }
            }
            true
        }
        if (!undone) return SourceRepository.Toggled.UNCHANGED
        tellTtrss(id)
        return SourceRepository.Toggled.CHANGED
    }

    /** Whether [tap] can still be undone ([undoMark]), as it changes. */
    fun observeUndoable(editionId: Long, tap: MarkTap): Flow<Boolean> =
        db.articles().observeMarkStands(editionId, tap.before.id, tap.after.state, tap.after.ending).distinctUntilChanged()

    private suspend fun delivered(id: Long) = db.editions().byId(id)?.status == EditionStatus.DELIVERED

    /** The copy to the reader's folder failed: the edition stays ready, and says why until it's sent. */
    suspend fun folderSaveFailed(id: Long, error: String) = db.editions().setFolderError(id, error)

    /** Delivery succeeded: only now are the edition's articles used up. */
    suspend fun markDelivered(id: Long, onlyIfReady: Boolean = false, orNotSent: Boolean = false) {
        kindleSends.clear(id)
        val firstTime = db.withTransaction {
            val edition = db.editions().byId(id) ?: return@withTransaction null
            // Checked inside the transaction: a build may be releasing unsent editions at the same
            // time, and the reader may have deleted this one while a folder copy was finishing.
            // Already delivered (the reader tapped Sent while a folder copy was finishing): the
            // work that follows delivery mustn't run twice.
            if (edition.status == EditionStatus.DELIVERED) return@withTransaction null
            if (edition.status == EditionStatus.DELETED) {
                // Deleted while it was going out: it went anyway, so its title stays taken.
                if (edition.deliveredAt == null) db.editions().update(edition.copy(deliveredAt = clock.instant()))
                return@withTransaction null
            }
            if (onlyIfReady && edition.status != EditionStatus.READY &&
                !(orNotSent && notSent(edition) && !db.editions().buildingSince(clock.instant().minus(BUILD_HOLD)))
            ) {
                return@withTransaction null
            }
            val articleIds = db.editions().articleIds(id)
            // One instant for both: marking it as not sent finds the links it remembered by it.
            val now = clock.instant()
            db.sendOut(articleIds, now)
            db.editions().update(edition.copy(status = EditionStatus.DELIVERED, deliveredAt = now, error = null, folderError = null))
            edition.deliveredAt == null
        } ?: return
        if (firstTime) {
            try {
                onDelivered(id)
            } catch (e: Exception) {
                // The edition is delivered either way.
                Log.w(TAG, "Work after delivery failed: ${e.javaClass.name}")
            }
        }
        if (db.articles().ttrssInEdition(id).isEmpty()) return
        try {
            onTtrssChanged(id)
        } catch (e: Exception) {
            // The edition is delivered either way; its tt-rss articles just stay unread there.
            Log.w(TAG, "Couldn't schedule marking tt-rss articles read: ${e.javaClass.name}")
        }
    }

    /**
     * The reader says a delivered edition never arrived. It's ready to send again, the articles
     * that went with it back in it with the stars they went in with, so sending it again or
     * letting the next edition release it works as if it was never marked. One she had read,
     * heard or skipped on the phone before it went was never the send's ([sendOut]) and stays as
     * it is, so an edition she had finished there is finished again, not ready to send. Copies of
     * its links that delivery used up stay used: they may have gone out elsewhere, and nothing
     * records which. So do articles delivered again since in a newer edition.
     *
     * @return false if it isn't delivered, or its EPUB is gone so it couldn't be sent again.
     */
    suspend fun markNotSent(id: Long): Boolean {
        kindleSends.clear(id)
        val undone = db.withTransaction {
            val edition = db.editions().byId(id)?.takeIf { it.status == EditionStatus.DELIVERED && fileOf(it) != null }
                ?: return@withTransaction false
            // Stars first: restoring them looks for articles still delivered.
            db.articles().restoreStars(id, clock.instant())
            db.articles().undeliver(id)
            edition.deliveredAt?.let { db.articles().forgetDelivered(id, it) }
            db.editions().update(edition.copy(status = EditionStatus.READY, error = null))
            true
        }
        if (!undone) return false
        if (db.articles().ttrssUnsentInEdition(id).isNotEmpty()) {
            try {
                onTtrssChanged(id)
            } catch (e: Exception) {
                // It's ready to send either way; its tt-rss articles just stay read there.
                Log.w(TAG, "Couldn't schedule marking tt-rss articles unread: ${e.javaClass.name}")
            }
        }
        return true
    }

    /**
     * Stars an article for the next edition, or unstars it. Starring a delivered article is how
     * it's brought back. Returns false if it's in an unsent edition, which can't change, or if
     * unstarring while an edition is being made (see [observeBuilding]).
     */
    suspend fun setStarred(articleId: Long, starred: Boolean): Boolean = db.articles().setStarred(articleId, starred, clock.instant())

    /** While an edition is being made, articles can be starred but not unstarred or marked read. */
    fun observeBuilding(): Flow<Boolean> = db.editions().observeBuilding(clock)

    /** Starred articles waiting for an edition, whatever their source. */
    fun observeStarredWaiting(): Flow<Int> = db.articles().observeStarredWaiting()

    /**
     * Deletes an edition's contents and EPUB. One that was never sent gives its articles back to
     * the pool, keeping their stars; a delivered one's stay used. An edition still being made is left
     * alone. The row stays as [EditionStatus.DELETED], keeping its title taken if it was ever
     * delivered or released as not sent.
     *
     * @return false if there was nothing to delete.
     */
    suspend fun delete(id: Long): Boolean {
        val moving = retiring()
        var untold = emptyList<Long>()
        val deleted = db.withTransaction {
            val edition = db.editions().byId(id)
                ?.takeIf { it.status != EditionStatus.BUILDING && it.status != EditionStatus.DELETED } ?: return@withTransaction null
            if (edition.status == EditionStatus.READY) {
                db.articles().release(id)
                db.articles().expireReleasedFromLeftOut(id, moving)
            }
            // Sent, and tt-rss not yet told its articles are read: the edition's own marking and a
            // sync's catch-up both go by its rows, which go now. Each is told on its own instead.
            // Only a recent one, as the sync has it: an old one may predate read sync being on.
            if (edition.status == EditionStatus.DELIVERED && edition.deliveredAt?.isAfter(clock.instant().minus(FeedSync.SENT_REPORTED_FOR)) == true) {
                untold = db.articles().ttrssInEdition(id).filter { !it.reportedRead }.map { it.id }
            }
            db.editions().deleteArticles(id)
            // A released one keeps its note, which keeps its title taken: it could be sent while
            // its file was here and the app might not record it (a share while a build runs).
            val released = EditionBuilder.released(edition)
            db.editions().update(
                edition.copy(
                    status = EditionStatus.DELETED, fileName = null, articleCount = 0, minutes = 0.0,
                    error = edition.error.takeIf { released },
                ),
            )
            edition
        } ?: return false
        deleted.fileName?.let { File(editionsDir, it) }?.delete()
        onFileGone(id)
        try {
            untold.forEach(onTtrssArticleChanged)
        } catch (e: Exception) {
            // Deleted either way.
            Log.w(TAG, "Couldn't schedule marking a deleted edition's tt-rss articles: ${e.javaClass.name}")
        }
        return true
    }

    /**
     * The editions whose files go when only the newest [keep] keep theirs. Ready editions keep
     * theirs whatever their age, one finished on the phone too: it can still be sent, and one tap
     * on a mark makes it ready to send again. One being made is left alone.
     */
    suspend fun beyond(keep: Int): List<EditionEntity> = db.editions().withFiles().drop(keep)
        .filter { it.status != EditionStatus.READY && it.status != EditionStatus.BUILDING }

    /**
     * Deletes the EPUBs of all but the newest [keep] editions ([beyond]), the reader's choice in
     * Settings: a daily paper with images is 5-12 MB, gigabytes a year. Whatever else is stored
     * for an edition goes with its book, through `onFileGone`.
     */
    suspend fun pruneFiles(keep: Int) {
        for (edition in beyond(keep)) {
            // The row first: once it has no book, nothing can make the edition ready to send again
            // on the strength of a file that is about to go.
            if (db.editions().clearFile(edition.id) == 0) continue
            edition.fileName?.let { File(editionsDir, it).delete() }
            onFileGone(edition.id)
        }
    }

    private companion object {
        const val TAG = "EditionRepository"
    }
}

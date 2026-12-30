package com.app.newspaperss.edition

import android.util.Log
import androidx.room.withTransaction
import com.app.newspaperss.core.ReadingTime
import com.app.newspaperss.core.edition.Candidate
import com.app.newspaperss.core.edition.EditionPlanner
import com.app.newspaperss.core.edition.EditionTitles
import com.app.newspaperss.core.epub.EditionArticle
import com.app.newspaperss.core.epub.EditionDoc
import com.app.newspaperss.core.epub.EpubImage
import com.app.newspaperss.core.epub.EpubWriter
import com.app.newspaperss.core.extract.ArticleExtractor
import com.app.newspaperss.core.extract.ContentMode
import com.app.newspaperss.core.extract.FullTextCheck
import com.app.newspaperss.core.extract.HtmlCleaner
import com.app.newspaperss.core.images.ImageAllowance
import com.app.newspaperss.core.images.ImageBudget
import com.app.newspaperss.core.images.ImageRules
import com.app.newspaperss.core.net.hostOf
import com.app.newspaperss.core.edition.Reflection
import com.app.newspaperss.core.plural
import com.app.newspaperss.data.AppDatabase
import com.app.newspaperss.data.ArticleEntity
import com.app.newspaperss.data.ArticleState
import com.app.newspaperss.data.RowLimits
import com.app.newspaperss.data.EditionArticleEntity
import com.app.newspaperss.data.EditionEntity
import com.app.newspaperss.data.EditionFinish
import com.app.newspaperss.data.EditionStatus
import com.app.newspaperss.data.finishOf
import com.app.newspaperss.data.PublicationEntity
import com.app.newspaperss.data.SourceEntity
import com.app.newspaperss.data.SourceKind
import com.app.newspaperss.data.FeedSync
import com.app.newspaperss.delivery.FolderDelivery
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.random.Random
import java.util.UUID

sealed interface BuildResult {
    data class Built(val editionId: Long) : BuildResult
    /** Nothing new to read; no edition was made. */
    data object NothingNew : BuildResult
    data class Failed(val editionId: Long, val reason: String) : BuildResult
    /** Nothing to make it from because none of the [sources] could be read; no edition was made. */
    data class Unreachable(val sources: Int) : BuildResult {
        // Not "check your connection": a timed run only starts once there is one, so the usual
        // causes are a tt-rss sign-in, a feed that moved, a list whose page changed.
        val reason get() = "None of your ${plural(sources, "source")} could be read. Sources shows what went wrong with each."
    }
}

/**
 * Picks, fetches and writes the next edition.
 *
 * @param cover draws the edition's cover image, or returns null for a text-only cover page.
 */
class EditionBuilder(
    private val db: AppDatabase,
    private val content: ArticleContentProvider,
    private val editionsDir: File,
    private val clock: Clock = Clock.systemDefaultZone(),
    /** Read for each build: the phone may have changed time zone since the app started. */
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    private val imageBudgetBytes: Long = ImageRules.MAX_EDITION_BYTES,
    /**
     * Phone feeds moved to tt-rss: they fetch nothing, as one left out, but what they still hold
     * goes in as if they weren't (see [com.app.newspaperss.data.FeedMoves]).
     */
    private val retiring: suspend () -> Set<Long> = { emptySet() },
    /** An unsent edition was released for this one: its Ready notification would offer it still. */
    private val onReleased: (editionId: Long) -> Unit = {},
    /** Moves sources' turns by a few editions, so the sources of one edition don't come back as a group. */
    private val random: Random = Random.Default,
    private val cover: (CoverInfo) -> EpubImage? = { null },
) {
    /**
     * @param deadline past it (the clock includes the sync before the build), no more articles are
     *   fetched once there's at least one: the edition
     *   goes out with what it has rather than WorkManager stopping the build at its time limit, to
     *   start it again from the top and run into the limit again.
     */
    suspend fun build(settings: EditionSettings, dueAt: Instant? = null, deadline: Instant? = null, nextEdition: Instant? = null, onProgress: (done: Int) -> Unit = {}): BuildResult {
        failInterrupted()
        releaseUnsent()
        // tt-rss last, after what's on the phone, as Sources lists them.
        val moved = retiring()
        val sources = db.sources().all().sortedBy { it.kind == SourceKind.TTRSS }
        // Left out of the paper (a moved feed isn't: it only stopped fetching): only its stars go in.
        val sourcesLeftOut = sources.filter { it.paused && it.id !in moved }.map { it.id }.toSet()
        val sourcesById = sources.associateBy { it.id }

        // A timed edition is built ahead of its time; it's titled and dated for when it's due.
        val zone = zone()
        val now = LocalDateTime.ofInstant(dueAt ?: clock.instant(), zone)
        // From the day before: an edition due just after midnight was made just before it.
        // Titles carry their date, so yesterday's can't clash.
        val since = now.toLocalDate().minusDays(1).atStartOfDay(zone).toInstant()
        val title = EditionTitles.title(now, db.editions().titlesSince(since))
        val editionId = db.editions().insert(EditionEntity(title = title, createdAt = clock.instant()))
        // Whatever goes wrong from here, the edition must not stay BUILDING: the Today screen
        // would show it as being made forever. Its articles only change state in the final
        // transaction, so a failed edition leaves them all for the next one, except paid posts
        // with nothing free that their source skips: those stay skipped.
        return try {
            // Read only once the edition is BUILDING, which holds off skipping, marking and unstarring
            // (see ArticleDao.skipAll): the articles picked here are written into the book, so a
            // change made afterwards would be silently undone when they're marked IN_EDITION.
            // The same link from two sources goes in once, and a starred copy is the one kept, else
            // a saved one: both are the reader asking for that article, even from a feed left out.
            val readingList = sources.filter { it.kind == SourceKind.READING_LIST }.map { it.id }.toSet()
            val publications = db.sources().allPublications()
            val leftOut = publications.filter { it.leftOut }.map { publicationOf(it.sourceId, it.key) }.toSet()
            val articles = db.articles().buildCandidates()
                .filter { it.sourceId in sourcesById && (it.starredAt != null || (it.sourceId !in sourcesLeftOut && publicationOf(it) !in leftOut)) }
                .sortedBy { if (it.starredAt != null) 0 else if (it.sourceId in readingList) 1 else 2 }
                .distinctBy { it.url.ifBlank { "#${it.id}" } }
            if (articles.isEmpty()) {
                db.editions().deleteEmpty(editionId)
                BuildResult.NothingNew
            } else {
                fill(editionId, title, now, zone, sources, publications, articles, settings, onProgress, deadline, nextEdition)
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable) { fail(editionId, STOPPED) }
            throw e
        } catch (e: Exception) {
            fail(editionId, UNEXPECTED)
        } catch (e: OutOfMemoryError) {
            // Plausible on low-memory e-readers with image-heavy articles; the next build may fit.
            fail(editionId, UNEXPECTED)
        }
    }

    private suspend fun fill(
        editionId: Long,
        title: String,
        now: LocalDateTime,
        zone: ZoneId,
        sources: List<SourceEntity>,
        publications: List<PublicationEntity>,
        articles: List<ArticleEntity>,
        settings: EditionSettings,
        onProgress: (done: Int) -> Unit,
        deadline: Instant?,
        nextEdition: Instant?,
    ): BuildResult {
        val sourcesById = sources.associateBy { it.id }
        val byId = articles.associateBy { it.id }
        // An aggregator's publications take turns and are capped one by one, like feeds of their
        // own, and together they take the aggregator's place in the reader's source order.
        val publicationOrder = sources.flatMap { s ->
            if (s.kind == SourceKind.TTRSS) articles.filter { it.sourceId == s.id }.map(::publicationOf).distinct().sorted()
            else listOf(s.id.toString())
        }
        // A saved link was picked on purpose, like a star: it goes first, oldest saved first, and
        // not after every feed has had its turn (it's featured nearly every edition, so its turn
        // would come last). Its source's cap still holds, the reader's to set like any other.
        fun pickedAt(a: ArticleEntity) = a.starredAt ?: a.discoveredAt.takeIf { sourcesById[a.sourceId]?.kind == SourceKind.READING_LIST }
        val ordered = EditionPlanner.order(
            candidates = articles.map { Candidate(it.id.toString(), publicationOf(it), it.published ?: it.discoveredAt, pickedAt(it), lastChance = expiresBefore(it, sourcesById[it.sourceId], nextEdition)) },
            sourceOrder = publicationOrder,
            ordering = settings.ordering,
            lastFeatured = db.editions().lastFeatured().associate { publicationOf(it.sourceId, it.originId ?: PublicationEntity.OWN) to it.createdAt },
            // Only editions that used their articles up, sent or finished on the phone: one let
            // go with articles still waiting gives them back, and mustn't move its sources' turns
            // along either.
            rotation = db.editions().countUsedUp(listOf(READ_NOTE, SKIPPED_NOTE)) +
                db.editions().withStatus(EditionStatus.READY).count { finishOf(db.editions().readyMarks(it.id)) != null },
            random = random,
        )
        var fetched = 0
        var kept = 0
        val tried = mutableListOf<Long>()
        val allowance = ImageAllowance(imageBudgetBytes)
        fun minutesOf(c: ArticleContent) = ReadingTime.minutes(c.wordCount, settings.wordsPerMinute)
        val caps = publications.mapNotNull { p -> p.maxArticles?.let { publicationOf(p.sourceId, p.key) to it } }.toMap()
        val rules = settings.rules.copy(sourceCaps = caps)
        val texts = TextChoices(publications, clock.instant().atZone(zone).toLocalDate().toEpochDay())
        val picked = EditionPlanner.fill<Pair<ArticleEntity, ArticleContent>>(ordered, rules, { minutesOf(it.second) }) { c ->
            if (deadline != null && kept > 0 && !clock.instant().isBefore(deadline)) return@fill null
            val listed = byId.getValue(c.id.toLong())
            val source = sourcesById.getValue(listed.sourceId)
            tried += listed.id
            val result = try {
                // Its feed text, read now and let go once its content is made: see buildCandidates.
                val article = listed.copy(feedHtml = db.articles().feedHtml(listed.id))
                content.contentFor(article, source, allowance, texts.choose(article, source))?.let { listed to it }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // One broken page shouldn't cost the reader the whole edition. Only the exception
                // type is logged: messages can carry the article's URL.
                Log.w(TAG, "Skipped an article: ${e.javaClass.name}")
                null
            }
            onProgress(++fetched)
            if (result != null) kept++
            result
        }
        if (picked.isEmpty()) {
            // Nothing new worth reading isn't a failure: every one was a paid post its source skips.
            if (db.articles().countPaidSkipped(tried) == tried.size) {
                db.editions().deleteEmpty(editionId)
                return BuildResult.NothingNew
            }
            return fail(editionId, "None of the articles could be read.")
        }

        // Which articles made it is the planner's call; reading order is the reader's own:
        // sources in list order, a tt-rss account's feeds in the order they were picked.
        val sourceIndex = sources.withIndex().associate { (i, s) -> s.id to i }
        val pickedPublications = picked.map { publicationOf(it.first) }.distinct()
        val arranged = picked.sortedWith(
            compareBy<Pair<ArticleEntity, ArticleContent>>(
                { (a, _) -> sourceIndex.getValue(a.sourceId) },
                { (a, _) -> pickedPublications.indexOf(publicationOf(a)) },
            ),
        )

        val totalMinutes = arranged.sumOf { minutesOf(it.second) }
        val coverImage = coverFor(
            CoverInfo(
                date = now.toLocalDate(),
                headlines = arranged.map { (a, c) -> CoverHeadline(c.title, bylineOf(a, c, sourcesById.getValue(a.sourceId))) },
                articleCount = arranged.size,
                minutes = totalMinutes,
            ),
        )

        // Budgeted again in reading order (fetch order differs), so the first articles keep their
        // pictures. EpubWriter drops an img whose image isn't in the book, and an emptied figure.
        val articleImageBudget = (imageBudgetBytes - (coverImage?.bytes?.size ?: 0)).coerceAtLeast(0)
        val fitted = ImageBudget.fit(arranged.map { it.second.images }, articleImageBudget)
        val withImages = arranged.zip(fitted) { (a, c), images -> a to c.copy(images = images) }

        val fileName = fileNameOf(title)
        val doc = EditionDoc(
            title = title,
            date = now.toLocalDate(),
            identifier = "urn:uuid:${UUID.randomUUID()}",
            articles = withImages.map { (a, c) -> toEpub(a, c, minutesOf(c), sourcesById.getValue(a.sourceId), zone) },
            modified = clock.instant(),
            cover = coverImage,
            reflection = Reflection.forEdition(editionId),
        )
        // The try is inside withContext so a cancellation surfacing from it isn't reported as
        // a write error.
        val writeError = withContext(Dispatchers.IO) {
            try {
                editionsDir.mkdirs()
                File(editionsDir, fileName).outputStream().use { EpubWriter.write(doc, it) }
                null
            } catch (e: Exception) {
                e
            }
        }
        if (writeError != null) return fail(editionId, UNEXPECTED)

        val moving = retiring()
        val letGo = db.withTransaction {
            // Only now is there a newer edition to take a finished one's place. Before this one's
            // articles are marked as in it: a starred article of the finished one may be among
            // them, and would make that one look as if it still had something to send.
            val letGo = db.editions().withStatus(EditionStatus.READY).map { it.id }.filter { release(it, keepFinished = false, moving) }
            // The articles were read at the start, minutes ago: one removed since (its source, a
            // saved link, the tt-rss account) is in the book all the same, and listed as a removed
            // source's past articles are, by title, with no link to an article that's gone.
            val here = db.articles().stillHere(arranged.map { it.first.id }).toSet()
            db.editions().insertArticles(
                arranged.mapIndexed { i, (a, c) ->
                    EditionArticleEntity(editionId = editionId, articleId = a.id.takeIf { it in here }, position = i,
                        // Both can be the page's own words, which a hostile page makes as long as it likes.
                        title = RowLimits.cut(c.title, RowLimits.MAX_TITLE), sourceTitle = RowLimits.cut(bylineOf(a, c, sourcesById.getValue(a.sourceId)), RowLimits.MAX_TITLE), minutes = minutesOf(c), starred = a.starredAt != null, stateBefore = a.state, endingBefore = a.ending)
                },
            )
            db.articles().setState(arranged.map { it.first.id }, ArticleState.IN_EDITION)
            db.articles().unlinkFromStory(arranged.filter { it.second.notTheStory }.map { it.first.id })
            db.editions().update(
                db.editions().byId(editionId)!!.copy(
                    status = EditionStatus.READY, fileName = fileName,
                    articleCount = arranged.size, minutes = totalMinutes,
                ),
            )
            letGo
        }
        // The edition is made: taking a notification down mustn't fail it.
        try {
            letGo.forEach(onReleased)
        } catch (e: Exception) {
            Log.w(TAG, "After letting an edition go: ${e.javaClass.name}")
        }
        return BuildResult.Built(editionId)
    }

    /**
     * An edition still READY when the next one is built was never confirmed as delivered, so its
     * articles go back in the pool, keeping their stars, for this build to pick from. Not one
     * that has finished on the phone ([finishOf]): it has nothing to give back, and stays as it
     * is, saying "Read" or "Skipped", unless this build makes an edition to take its place (see
     * [fill]). A build that finds nothing new, or fails, leaves it alone.
     */
    private suspend fun releaseUnsent() {
        val moving = retiring()
        for (listed in db.editions().withStatus(EditionStatus.READY)) {
            if (db.withTransaction { release(listed.id, keepFinished = true, moving) }) onReleased(listed.id)
        }
    }

    /**
     * Lets a ready edition go, inside a transaction: its articles still waiting go back, and its
     * note says whether any did. One with no article left not done gives nothing back, and its
     * note says that instead: from here on its articles are no longer its own, so how it
     * finished can't be worked out later.
     *
     * @return false if it isn't ready any more (sent since it was listed), or is finished and to be kept.
     */
    private suspend fun release(id: Long, keepFinished: Boolean, moving: Set<Long>): Boolean {
        val editions = db.editions()
        val edition = editions.byId(id)?.takeIf { it.status == EditionStatus.READY } ?: return false
        val marks = editions.readyMarks(id)
        if (keepFinished && finishOf(marks) != null) return false
        // Before its articles go back. Rows whose article is gone can't go back either.
        val finish = finishOf(marks, goneCounts = false)
        db.articles().release(id)
        db.articles().expireReleasedFromLeftOut(id, moving)
        editions.update(edition.copy(status = EditionStatus.FAILED, error = releaseNote(finish)))
        return true
    }

    // The cover is decoration: an edition without one is still worth delivering. Drawing and
    // JPEG-encoding it is CPU work, so it goes to Default, whose threads match the cores, not IO.
    private suspend fun coverFor(info: CoverInfo): EpubImage? = withContext(Dispatchers.Default) {
        try {
            cover(info)
        } catch (e: Exception) {
            null
        } catch (e: OutOfMemoryError) {
            null
        }
    }

    /**
     * A BUILDING edition at the start of a build was cut off by the process dying (a stopped
     * worker is marked FAILED on its way out). Builds share one unique work name, so it can't be
     * one still running.
     */
    private suspend fun failInterrupted() {
        for (listed in db.editions().withStatus(EditionStatus.BUILDING)) {
            // Read again inside the transaction: a stopped worker's build may only just have finished.
            val edition = db.withTransaction {
                db.editions().byId(listed.id)?.takeIf { it.status == EditionStatus.BUILDING }
                    ?.also { db.editions().update(it.copy(status = EditionStatus.FAILED, error = INTERRUPTED)) }
            } ?: continue
            // It may have written its book before dying: found by its title, as [fail] finds it,
            // since the edition only gets its fileName once finished.
            File(editionsDir, fileNameOf(edition.title)).delete()
        }
    }

    private suspend fun fail(editionId: Long, reason: String): BuildResult {
        // A file written before the failure would otherwise sit in editions/ with nothing pointing at it.
        val edition = db.editions().byId(editionId)!!
        File(editionsDir, fileNameOf(edition.title)).delete()
        db.editions().update(edition.copy(status = EditionStatus.FAILED, error = reason))
        return BuildResult.Failed(editionId, reason)
    }

    private fun toEpub(a: ArticleEntity, c: ArticleContent, minutes: Double, source: SourceEntity, zone: ZoneId) = EditionArticle(
        title = c.title,
        sourceTitle = bylineOf(a, c, source),
        url = a.viaUrl?.takeIf { c.notTheStory } ?: a.url,
        bodyHtml = c.bodyHtml,
        minutes = minutes,
        author = c.author,
        published = a.published?.atZone(zone)?.toLocalDate(),
        note = c.note,
        images = c.images,
        language = c.language,
    )

    /** The planner's source for [a]: the publication it came from. */
    /**
     * Its wait ([FeedSync.KEEP_WAITING]) is over before [nextEdition], or a day from now when no
     * edition is scheduled: not picked now, it expires unpicked. A reading-list link waits for good.
     */
    private fun expiresBefore(a: ArticleEntity, source: SourceEntity?, nextEdition: Instant?) =
        a.state == ArticleState.NEW && source != null && source.kind != SourceKind.READING_LIST &&
            a.discoveredAt.plus(FeedSync.KEEP_WAITING).isBefore(nextEdition ?: clock.instant().plus(Duration.ofDays(1)))

    private fun publicationOf(a: ArticleEntity) = publicationOf(a.sourceId, PublicationEntity.keyOf(a))

    private fun publicationOf(sourceId: Long, key: String) = if (key == PublicationEntity.OWN) sourceId.toString() else "$sourceId/$key"

    /** Where [a] came from: its source, or for a link post "Equator via Longreads". */
    private fun bylineOf(a: ArticleEntity, c: ArticleContent, source: SourceEntity): String {
        val from = a.originTitle ?: source.title
        return if (a.viaUrl == null || c.notTheStory) from else "${c.siteName ?: hostOf(a.url)} via $from"
    }

    companion object {
        /**
         * The book's file name, from the edition's title: Send to Kindle takes the shared file's name as the book's title, and
         * the Kindle library would list "edition-3". Titles are unique among recent editions,
         * and a dated title ("Wednesday … Sep 30") only comes round again years later.
         */
        private fun fileNameOf(title: String) = FolderDelivery.fileName(title)
        private const val TAG = "EditionBuilder"
        // From the app's side: a reader who sent it some other way and didn't say so gets this too.
        const val NOT_SENT = "This one wasn't marked as sent, so its articles went back for your next edition."
        /** NOT_SENT as editions released before its wording changed still have it. */
        const val OLD_NOT_SENT = "Not sent; its articles went back for the next edition."

        /** In NOT_SENT's place for one that had finished on the phone: nothing was left to go back. */
        const val READ_NOTE = "Everything in this one was read or skipped, so nothing went back for your next edition."
        /** And for one none of whose articles reached the reader. */
        const val SKIPPED_NOTE = "Everything in this one was skipped, so nothing went back for your next edition."

        /** NOT_SENT in either wording: the note of one let go with articles to give back. */
        val NOT_SENT_NOTES = listOf(NOT_SENT, OLD_NOT_SENT)

        /** Shown in NOT_SENT's place, never stored, once the articles that went back have all been read or skipped. */
        const val DONE_SINCE_NOTE = "Its articles went back for a later edition, and have all been read or skipped since."

        private fun releaseNote(finish: EditionFinish?) = when (finish) {
            EditionFinish.READ -> READ_NOTE
            EditionFinish.SKIPPED -> SKIPPED_NOTE
            null -> NOT_SENT
        }

        /** How an edition let go for a newer one had finished, as its note says; null for one let go with articles to give back. */
        fun finishedWhenReleased(edition: EditionEntity): EditionFinish? = when (edition.error.takeIf { edition.status == EditionStatus.FAILED }) {
            READ_NOTE -> EditionFinish.READ
            SKIPPED_NOTE -> EditionFinish.SKIPPED
            else -> null
        }

        /** The note of an edition let go unsent when a newer one was made, in any wording. */
        fun releasedNote(error: String?) = error == NOT_SENT || error == OLD_NOT_SENT || error == READ_NOTE || error == SKIPPED_NOTE

        /**
         * Released as not sent when a newer edition was made: its articles went back, but its
         * book stays while it's among the newest, to listen to, keep or say it went out another way.
         */
        fun released(edition: EditionEntity) = edition.status == EditionStatus.FAILED && releasedNote(edition.error)
        const val INTERRUPTED = "Interrupted; its articles will be in the next edition."
        const val STOPPED = "Stopped before it was finished; its articles will be in the next edition."
        const val UNEXPECTED = "Something went wrong making this edition. Your articles are safe and will be in the next one."
    }
}

/**
 * Each article's [TextChoice]: what its publication has learned, and whether it's one of the
 * edition's [FullTextCheck.CHECKS_PER_EDITION] checks. Articles are fetched in plan order, so the
 * checks go to the first long items from publications that are due, one per publication.
 */
private class TextChoices(publications: List<PublicationEntity>, private val today: Long) {
    private val byKey = publications.associateBy { it.sourceId to it.key }
    private val checked = mutableSetOf<Pair<Long, String>>()

    fun choose(article: ArticleEntity, source: SourceEntity): TextChoice {
        val key = source.id to PublicationEntity.keyOf(article)
        val publication = byKey[key]
        val skipPaid = publication?.skipPaidPosts == true
        if (source.kind != SourceKind.FEED && source.kind != SourceKind.TTRSS) return TextChoice(skipPaid = skipPaid)
        publication?.chosenMode?.let { return TextChoice(chosen = it, skipPaid = skipPaid) }
        val mode = publication?.contentMode ?: ContentMode.AUTO
        val check = checked.size < FullTextCheck.CHECKS_PER_EDITION && key !in checked && article.viaUrl == null &&
            FullTextCheck.dueForCheck(mode, publication?.fullTextEvidence, publication?.checkedDay, today) && isLong(article)
        if (check) checked += key
        return TextChoice(publication?.contentMode, check, today, skipPaid = skipPaid)
    }

    // A short item, or one ending in "Read more", has its page fetched anyway; only a long one
    // needs a check to find a teaser. Cleaned as the extractor cleans, so the two agree.
    private fun isLong(article: ArticleEntity) =
        article.feedHtml?.let { HtmlCleaner.clean(it, article.url, article.title) }?.let { it.wordCount >= ArticleExtractor.FULL_TEXT_WORDS && !it.teaser } == true
}

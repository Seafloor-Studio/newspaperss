package com.app.newspaperss.data

import com.app.newspaperss.core.episodes.EpisodeKind
import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Embedded
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import com.app.newspaperss.core.extract.ContentMode
import com.app.newspaperss.core.extract.FullTextEvidence
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.transformLatest
import java.time.Duration
import java.time.Instant

@Dao
interface SourceDao {
    @Query("SELECT * FROM publications WHERE sourceId = :sourceId AND leftOut = 1")
    suspend fun leftOut(sourceId: Long): List<PublicationEntity>

    /**
     * The feeds an aggregator's articles came from since [since], each with the name it was last
     * seen under (SQLite takes a bare column from the row that gave the MAX).
     */
    @Query(
        "SELECT originId, originTitle AS title, MAX(discoveredAt) AS lastSeen FROM articles " +
            "WHERE sourceId = :sourceId AND originId IS NOT NULL AND discoveredAt >= :since GROUP BY originId",
    )
    fun observeFeeds(sourceId: Long, since: Instant): Flow<List<FeedName>>

    @Query("SELECT * FROM sources ORDER BY position, id")
    fun observeAll(): Flow<List<SourceEntity>>

    @Query("SELECT * FROM sources ORDER BY position, id")
    suspend fun all(): List<SourceEntity>

    @Query("SELECT * FROM sources WHERE id = :id")
    suspend fun byId(id: Long): SourceEntity?

    @Query("SELECT * FROM sources WHERE id = :id")
    fun observe(id: Long): Flow<SourceEntity?>

    @Query("SELECT * FROM sources WHERE url = :url")
    suspend fun byUrl(url: String): SourceEntity?

    @Query("SELECT COALESCE(MAX(position), -1) + 1 FROM sources")
    suspend fun nextPosition(): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(source: SourceEntity): Long

    // Targeted updates: a sync holds a source row for up to a minute, and
    // writing the whole row back would undo a pause or rename made meanwhile.
    // A pause ends a run of failures: time spent paused isn't time spent failing.
    @Query("UPDATE sources SET paused = :paused, failingSince = NULL WHERE id = :id")
    suspend fun setPaused(id: Long, paused: Boolean)

    @Query(
        """UPDATE sources SET lastFetchedAt = :at, lastError = NULL, failingSince = NULL,
           siteUrl = COALESCE(siteUrl, :siteUrl),
           title = CASE WHEN title = :placeholderTitle AND :feedTitle IS NOT NULL THEN :feedTitle ELSE title END
           WHERE id = :id""",
    )
    suspend fun recordSuccess(id: Long, at: Instant, feedTitle: String?, siteUrl: String?, placeholderTitle: String)

    @Query("UPDATE sources SET lastFetchedAt = :at, lastError = :error, failingSince = COALESCE(failingSince, :at) WHERE id = :id")
    suspend fun recordFailure(id: Long, at: Instant, error: String)

    @Query("UPDATE sources SET serverNote = :note WHERE id = :id")
    suspend fun setServerNote(id: Long, note: String?)

    /** Clears [note] if it is still the source's: one written since stays. */
    @Query("UPDATE sources SET serverNote = NULL WHERE id = :id AND serverNote = :note")
    suspend fun clearServerNote(id: Long, note: String)

    @Query("SELECT * FROM publications WHERE sourceId = :sourceId AND `key` = :key")
    suspend fun publication(sourceId: Long, key: String): PublicationEntity?

    @Query("SELECT * FROM publications")
    suspend fun allPublications(): List<PublicationEntity>

    @Query("SELECT * FROM publications")
    fun observePublications(): Flow<List<PublicationEntity>>

    @Query("SELECT * FROM publications WHERE sourceId = :sourceId AND `key` = :key")
    fun observePublication(sourceId: Long, key: String): Flow<PublicationEntity?>

    @Query("SELECT * FROM publications WHERE sourceId = :sourceId")
    fun observePublicationsOf(sourceId: Long): Flow<List<PublicationEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun savePublication(publication: PublicationEntity)

    /** A tt-rss feed's site; a feed not listed yet gets it at a later sync. Unchanged, it's left alone, so nothing watching redraws. */
    @Query("UPDATE publications SET siteUrl = :siteUrl WHERE sourceId = :sourceId AND `key` = :key AND siteUrl IS NOT :siteUrl")
    suspend fun setSiteUrl(sourceId: Long, key: String, siteUrl: String)

    @Query("DELETE FROM publications WHERE sourceId = :sourceId")
    suspend fun clearPublications(sourceId: Long)

    /** A new category, or a sign-in, lists the account's feeds again at the next sync. */
    @Query("UPDATE sources SET ttrssCategoryId = :categoryId, ttrssCategoryTitle = :title, feedsListedAt = NULL WHERE id = :id")
    suspend fun setTtrssCategory(id: Long, categoryId: Int?, title: String?)

    @Query("UPDATE sources SET feedsListedAt = :at WHERE id = :id")
    suspend fun setFeedsListed(id: Long, at: Instant)

    // The error goes too: a feed no longer in the list isn't tt-rss's to fetch.
    @Query("UPDATE publications SET listed = 0, outsideCategory = 0, serverError = NULL WHERE sourceId = :sourceId")
    suspend fun unlistPublications(sourceId: Long)

    /** What tt-rss said about fetching a feed the last time it was asked; unchanged, nothing is written, so screens don't redraw. */
    @Query("UPDATE publications SET serverError = :error WHERE sourceId = :sourceId AND `key` = :key AND serverError IS NOT :error")
    suspend fun setServerError(sourceId: Long, key: String, error: String?)

    /** [key] posted at [at]: kept if it's newer than what's known. */
    @Query(
        """UPDATE publications SET newestPostAt = :at WHERE sourceId = :sourceId AND `key` = :key
           AND (newestPostAt IS NULL OR newestPostAt < :at)""",
    )
    suspend fun posted(sourceId: Long, key: String, at: Instant)

    /** Feeds not watched for posts yet are from [now]. */
    @Query("UPDATE publications SET watchedSince = :now WHERE sourceId = :sourceId AND watchedSince IS NULL")
    suspend fun watching(sourceId: Long, now: Instant)

    @Query("UPDATE sources SET ttrssSeenId = :id WHERE id = :sourceId")
    suspend fun setTtrssSeenId(sourceId: Long, id: Long)

    /** The account's feeds as tt-rss last listed them (see [listTtrssFeeds]). */
    @Query("SELECT `key` FROM publications WHERE sourceId = :sourceId AND listed = 1")
    suspend fun listedKeys(sourceId: Long): List<String>

    /** tt-rss has fetched these feeds: they have unread articles there. */
    @Query("UPDATE publications SET awaitingFirstFetch = 0 WHERE sourceId = :sourceId AND `key` IN (:keys) AND awaitingFirstFetch = 1")
    suspend fun fetchedByServer(sourceId: Long, keys: List<String>)

    @Query("UPDATE sources SET markReadOnServer = :markRead WHERE id = :id")
    suspend fun setMarkReadOnServer(id: Long, markRead: Boolean)

    @Query("UPDATE sources SET markExpiredRead = :markRead WHERE id = :id")
    suspend fun setMarkExpiredRead(id: Long, markRead: Boolean)

    @Query("UPDATE sources SET readThereIsSkipped = :skipped WHERE id = :id")
    suspend fun setReadThereIsSkipped(id: Long, skipped: Boolean)

    /** Turned on again, the stars there by then are noted afresh. */
    @Transaction
    suspend fun setTakeTtrssStars(id: Long, take: Boolean) {
        takeTtrssStars(id, take)
        forgetTtrssStars(id)
    }

    @Query("UPDATE sources SET takeTtrssStars = :take, ttrssStarsNoted = 0 WHERE id = :id")
    suspend fun takeTtrssStars(id: Long, take: Boolean)

    @Query("UPDATE sources SET ttrssStarsNoted = 1 WHERE id = :id")
    suspend fun notedTtrssStars(id: Long)

    @Query("SELECT articleId FROM ttrss_stars WHERE sourceId = :sourceId")
    suspend fun ttrssStars(sourceId: Long): List<Long>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun addTtrssStars(stars: List<TtrssStarEntity>)

    @Query("DELETE FROM ttrss_stars WHERE sourceId = :sourceId AND articleId IN (:ids)")
    suspend fun dropTtrssStars(sourceId: Long, ids: List<Long>)

    @Query("DELETE FROM ttrss_stars WHERE sourceId = :sourceId")
    suspend fun forgetTtrssStars(sourceId: Long)

    @Query("SELECT * FROM sources WHERE kind = :kind")
    suspend fun ofKind(kind: SourceKind): List<SourceEntity>

    @Delete
    suspend fun delete(source: SourceEntity)

    /**
     * Deletes the phone feeds among [ids], moved to tt-rss and paused, that have nothing left to
     * give: no starred article, none waiting, none in an unsent edition, and none in an edition
     * delivered since [deliveredSince], which "Mark as not sent" could still give back, stars and
     * all. Deleting a source deletes its articles, so the check and the delete are one statement:
     * an article starred or picked for an edition in between keeps its source.
     */
    @Query(
        """DELETE FROM sources WHERE id IN (:ids) AND paused = 1 AND kind = 'FEED' AND NOT EXISTS (
               SELECT 1 FROM articles WHERE articles.sourceId = sources.id
               AND (articles.starredAt IS NOT NULL OR articles.state IN ('NEW', 'IN_EDITION')))
           AND NOT EXISTS (
               SELECT 1 FROM articles a JOIN edition_articles ea ON ea.articleId = a.id JOIN editions e ON e.id = ea.editionId
               WHERE a.sourceId = sources.id AND e.status = 'DELIVERED' AND e.deliveredAt >= :deliveredSince)""",
    )
    suspend fun deleteSpent(ids: Collection<Long>, deliveredSince: Instant): Int
}

/**
 * How long a BUILDING edition holds off skipping, marking and unstarring. A build takes minutes;
 * one older than this was cut off by the process dying and is only marked failed by the next
 * build, which mustn't lock the buttons until then.
 */
internal val BUILD_HOLD: Duration = Duration.ofHours(2)

data class Featured(val sourceId: Long, val originId: String?, val createdAt: Instant)

/**
 * Whether an edition is being made, counting one started more than [BUILD_HOLD] ago as a crashed
 * build. It turns false by itself when the hold runs out, since nothing in the database changes
 * then.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal fun EditionDao.observeBuilding(clock: java.time.Clock): Flow<Boolean> =
    observeBuildingSince().transformLatest { started ->
        val left = started?.let { Duration.between(clock.instant(), it.plus(BUILD_HOLD)) }
        if (left != null && !left.isNegative && !left.isZero) {
            emit(true)
            kotlinx.coroutines.delay(left.toMillis())
        }
        emit(false)
    }.distinctUntilChanged()

data class SourceActivity(val sourceId: Long, val lastNew: Instant?)

@Dao
interface ArticleDao {
    /**
     * Inserts articles not already known for their source; returns how many were new. One whose
     * link was already delivered (see [DeliveredUrlEntity]) is left out: stored, it would count as
     * new activity on the Sources screen. Each is cut to [RowLimits] first, or left out if it can't be.
     * Each comes with the link it was fetched with. That link, and a link post's own
     * page, count as delivered too: stored links have tracking removed and link posts point to
     * their story, while delivered_urls may hold the link as it went out before, or as a page
     * saved to the reading list.
     */
    @Transaction
    suspend fun insertFetched(articles: List<Pair<ArticleEntity, String>>): Int {
        fun linksOf(fetched: Pair<ArticleEntity, String>) = listOfNotNull(fetched.first.url, fetched.first.viaUrl, fetched.second).filter { it.isNotBlank() }
        // Chunked: SQLite before 3.32 (Android before 11) allows at most 999 query parameters.
        val delivered = articles.flatMap(::linksOf).distinct().chunked(500).flatMap { deliveredAmong(it) }.toSet()
        return articles.filter { fetched -> linksOf(fetched).none { it in delivered } }
            .mapNotNull { RowLimits.storable(it.first) }
            .count { insertIgnoring(it) != -1L }
    }

    @Query("SELECT url FROM delivered_urls WHERE url IN (:urls)")
    suspend fun deliveredAmong(urls: List<String>): List<String>

    /**
     * Remembers the articles' links as gone out [at], over any earlier time: an edition's
     * links are found again by the time it was sent ([forgetDelivered]).
     */
    @Query("INSERT OR REPLACE INTO delivered_urls (url, deliveredAt) SELECT url, :at FROM articles WHERE id IN (:ids) AND url != ''")
    suspend fun rememberDelivered(ids: List<Long>, at: Instant)

    @Query("UPDATE articles SET rememberedAt = :at WHERE id = :id")
    suspend fun setRememberedAt(id: Long, at: Instant)

    /**
     * Forgets that an article's link went out, when the mark being taken back is what remembered
     * it, [at]: a link remembered before (sent in an edition since deleted, read in a feed moved
     * to tt-rss) or again since has another time and stays. Nor while another copy of it is
     * still used up.
     */
    @Query(
        """DELETE FROM delivered_urls WHERE url = (SELECT url FROM articles WHERE id = :id) AND deliveredAt = :at
           AND NOT EXISTS (SELECT 1 FROM articles a WHERE a.url = delivered_urls.url AND a.state = 'DELIVERED')""",
    )
    suspend fun forgetRemembered(id: Long, at: Instant)

    /** Whether the article was in an edition that was sent, and is still marked so. */
    @Query(
        """SELECT EXISTS(SELECT 1 FROM edition_articles ea JOIN editions e ON e.id = ea.editionId
           WHERE ea.articleId = :id AND e.status = 'DELIVERED')""",
    )
    suspend fun inSentEdition(id: Long): Boolean

    /** When the newest sent edition holding the article went out, where that was recorded. */
    @Query(
        """SELECT MAX(e.deliveredAt) FROM edition_articles ea JOIN editions e ON e.id = ea.editionId
           WHERE ea.articleId = :id AND e.status = 'DELIVERED'""",
    )
    suspend fun sentAt(id: Long): Instant?

    /**
     * A source's links the reader marked read, remembered as delivered: moved to tt-rss, the
     * feed's posts arrive again unread there, and those would otherwise go in the paper. One
     * already remembered keeps the time it went out.
     */
    @Query("INSERT OR IGNORE INTO delivered_urls (url, deliveredAt) SELECT url, :at FROM articles WHERE sourceId = :sourceId AND state = 'SKIPPED' AND url != ''")
    suspend fun rememberRead(sourceId: Long, at: Instant)

    /**
     * Uses up other waiting copies of a sent edition's links, from a second feed, tt-rss or the
     * reading list, so they aren't delivered again. A tt-rss copy is marked read on the server
     * with the edition's own articles (see [ttrssInEdition]).
     */
    @Query(
        """UPDATE articles SET state = 'DELIVERED', ending = 'SENT', usedUpBy = NULL, rememberedAt = NULL, $NOT_TOLD_UNREAD WHERE state = 'NEW'
           AND url IN (SELECT url FROM articles WHERE id IN (:ids) AND url != '')""",
    )
    suspend fun deliverCopies(ids: List<Long>)

    /**
     * [deliverCopies] for articles the reader had skipped when their edition went out: a waiting
     * copy of one's link is skipped with it, not sent.
     */
    @Query(
        """UPDATE articles SET state = 'SKIPPED', ending = 'SKIPPED', $SKIPPED_BEFORE_TOLD_UNREAD WHERE state = 'NEW'
           AND url IN (SELECT url FROM articles WHERE id IN (:ids) AND url != '')""",
    )
    suspend fun skipCopies(ids: List<Long>)

    /**
     * [deliverCopies] for one article marked done on its own: its link's waiting copies end as it
     * did, by [ending], and are noted as used up by it, for [bringBackCopies].
     */
    @Query(
        """UPDATE articles SET state = 'DELIVERED', ending = :ending, usedUpBy = :id, rememberedAt = NULL, $NOT_TOLD_UNREAD WHERE state = 'NEW'
           AND url != '' AND url = (SELECT url FROM articles WHERE id = :id)""",
    )
    suspend fun useUpCopies(id: Long, ending: ArticleEnd)

    /**
     * Clears the stars of other copies of the articles' links, in any source: the link has just
     * gone out, which is what the star asked for, and a star left on a copy would send it again.
     */
    @Query(
        """UPDATE articles SET starredAt = NULL WHERE starredAt IS NOT NULL AND state != 'IN_EDITION'
           AND url IN (SELECT url FROM articles WHERE id IN (:ids) AND url != '')""",
    )
    suspend fun unstarCopies(ids: List<Long>)

    /** Feeds drop items long before this, so a link this old won't be offered again. */
    @Query("DELETE FROM delivered_urls WHERE deliveredAt < :before")
    suspend fun forgetDeliveredBefore(before: Instant)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnoring(article: ArticleEntity): Long

    /**
     * Marks a saved link as one that can never be read, and why (see [ArticleEntity.unreadable]);
     * null clears it. Not one in an edition, which was read after all.
     */
    @Query("UPDATE articles SET unreadable = :why WHERE id = :id AND state != 'IN_EDITION'")
    suspend fun setUnreadable(id: Long, why: String?)

    /**
     * Waiting articles, and starred ones in any state but already in an unsent edition, not the
     * saved links that can never be read ([ArticleEntity.unreadable]). Without their feed text,
     * which a build reads one article at a time with [feedHtml]: up to 500,000 characters each,
     * for every waiting article, is more than a small e-reader has to spare.
     */
    @Query(
        """SELECT id, sourceId, guid, url, title, author, published, NULL AS feedHtml, discoveredAt, state, starredAt,
           originId, originTitle, pageWords, reportedRead, tellUnread, ending, usedUpBy, rememberedAt, viaUrl, paidOnly, paidSkipped, unreadable,
           audioUrl, audioType, audioBytes, audioSeconds, episodeKind, episodePair
           FROM articles WHERE $WAITS_FOR_BUILD AND unreadable IS NULL""",
    )
    suspend fun buildCandidates(): List<ArticleEntity>

    @Query("SELECT feedHtml FROM articles WHERE id = :id")
    suspend fun feedHtml(id: Long): String?

    /** Starred links not yet in an edition, whatever their source, left out or not; a link starred in two sources counts once. */
    @Query(
        """SELECT COUNT(DISTINCT CASE WHEN url != '' THEN url ELSE '#' || id END)
           FROM articles WHERE $STAR_WAITS AND unreadable IS NULL""",
    )
    fun observeStarredWaiting(): Flow<Int>

    @Query("SELECT * FROM articles WHERE id = :id")
    suspend fun byId(id: Long): ArticleEntity?

    @Query("SELECT * FROM articles WHERE id IN (:ids)")
    suspend fun byIds(ids: Collection<Long>): List<ArticleEntity>

    /** Which of [ids] are still here: without their rows, which carry the feed's text. */
    @Query("SELECT id FROM articles WHERE id IN (:ids)")
    suspend fun stillHere(ids: Collection<Long>): List<Long>

    @Query("SELECT * FROM articles WHERE sourceId = :sourceId ORDER BY discoveredAt DESC, id DESC")
    fun observeAllForSource(sourceId: Long): Flow<List<ArticleEntity>>

    /**
     * What a source's page says happened to its articles: when a delivered one's link went out,
     * and which unsent edition holds one that's in an edition. An article can sit in two unsent
     * editions (see [release]); the newest is named.
     */
    @Query(
        """SELECT a.id AS articleId, d.deliveredAt AS sentAt, NULL AS editionTitle
           FROM articles a JOIN delivered_urls d ON d.url = a.url
           WHERE a.sourceId = :sourceId AND a.state = 'DELIVERED' AND a.url != ''
           UNION ALL
           SELECT ea.articleId AS articleId, NULL AS sentAt, e.title AS editionTitle
           FROM edition_articles ea JOIN editions e ON e.id = ea.editionId JOIN articles a ON a.id = ea.articleId
           WHERE a.sourceId = :sourceId AND a.state = 'IN_EDITION' AND e.status IN ('READY', 'BUILDING')
             AND e.id = (SELECT e2.id FROM edition_articles ea2 JOIN editions e2 ON e2.id = ea2.editionId
                         WHERE ea2.articleId = ea.articleId AND e2.status IN ('READY', 'BUILDING')
                         ORDER BY e2.createdAt DESC, e2.id DESC LIMIT 1)""",
    )
    fun observeHistory(sourceId: Long): Flow<List<ArticleHistory>>

    /**
     * A source's (or with [key], one tt-rss feed's) most recent delivered editions, newest first:
     * when each went out and how many of its articles were in it. From the editions' contents,
     * not the articles' states, which other sources' deliveries and the reader's marks change
     * afterwards; and not the listed articles, which stop at the newest few: on a busy feed held
     * to one an edition, yesterday's can be older than all of them. An article marked sent by hand
     * was in no edition, so it isn't counted. CROSS JOIN keeps SQLite's order: the few editions
     * first, then their contents by index and articles by key, not every article of a busy source.
     */
    @Query(
        """SELECT e.deliveredAt AS sentAt, COUNT(*) AS count
           FROM editions e CROSS JOIN edition_articles ea ON ea.editionId = e.id CROSS JOIN articles a ON a.id = ea.articleId
           WHERE e.status = 'DELIVERED' AND e.deliveredAt IS NOT NULL
             AND a.sourceId = :sourceId AND (:key = '' OR a.originId = :key)
           GROUP BY e.id ORDER BY e.deliveredAt DESC LIMIT 20""",
    )
    fun observeSent(sourceId: Long, key: String): Flow<List<SentBatch>>

    /** The newest unsent edition with any of the source's (or feed's) articles in it, and how many, as [observeSent]. */
    @Query(
        """SELECT e.title AS title, COUNT(*) AS count
           FROM editions e CROSS JOIN edition_articles ea ON ea.editionId = e.id CROSS JOIN articles a ON a.id = ea.articleId
           WHERE e.status IN ('READY', 'BUILDING') AND a.sourceId = :sourceId AND (:key = '' OR a.originId = :key)
           GROUP BY e.id ORDER BY e.createdAt DESC, e.id DESC LIMIT 1""",
    )
    fun observeUnsent(sourceId: Long, key: String): Flow<UnsentCount?>

    /** Whether any of the source's (or feed's) articles waits for an edition, starred ones included. */
    @Query(
        """SELECT EXISTS(SELECT 1 FROM articles WHERE sourceId = :sourceId AND (:key = '' OR originId = :key)
           AND $WAITS_FOR_BUILD)""",
    )
    fun observeWaiting(sourceId: Long, key: String): Flow<Boolean>

    /**
     * A paid post an edition found next to nothing free in; [skip] leaves it out for good, as
     * [ArticleEntity.paidSkipped]. Not a starred one, nor one that's already left the waiting articles:
     * a star given while the edition was being made wins.
     */
    @Query(
        """UPDATE articles SET paidOnly = 1,
               paidSkipped = CASE WHEN :skip AND state = 'NEW' AND starredAt IS NULL THEN 1 ELSE paidSkipped END,
               ending = CASE WHEN :skip AND state = 'NEW' AND starredAt IS NULL THEN 'EXPIRED' ELSE ending END,
               state = CASE WHEN :skip AND state = 'NEW' AND starredAt IS NULL THEN 'EXPIRED' ELSE state END
           WHERE id = :id""",
    )
    suspend fun markPaidOnly(id: Long, skip: Boolean)

    /**
     * How many of a publication's articles were paid posts with nothing free, and how many of them
     * are left out. [key] as [PublicationEntity.key].
     */
    @Query(
        """SELECT COUNT(*) AS found, COALESCE(SUM(CASE WHEN paidSkipped = 1 AND state = 'EXPIRED' THEN 1 ELSE 0 END), 0) AS skipped
           FROM articles WHERE sourceId = :sourceId AND COALESCE(originId, '') = :key AND paidOnly = 1""",
    )
    fun observePaidOnly(sourceId: Long, key: String): Flow<PaidOnlyCount>

    @Query("SELECT COUNT(*) FROM articles WHERE id IN (:ids) AND paidSkipped = 1 AND state = 'EXPIRED'")
    suspend fun countPaidSkipped(ids: Collection<Long>): Int

    /** Newest first by the date a source's page shows ([ArticleEntity.shownDate]). */
    @Query(
        """SELECT * FROM articles WHERE sourceId = :sourceId
           ORDER BY CASE WHEN published IS NULL OR published > discoveredAt + 86400000 THEN discoveredAt ELSE published END DESC, id DESC
           LIMIT :limit""",
    )
    fun observeRecentForSource(sourceId: Long, limit: Int): Flow<List<ArticleEntity>>

    /** [observeRecentForSource] for one of an aggregator's feeds. */
    @Query(
        """SELECT * FROM articles WHERE sourceId = :sourceId AND originId = :originId
           ORDER BY CASE WHEN published IS NULL OR published > discoveredAt + 86400000 THEN discoveredAt ELSE published END DESC, id DESC
           LIMIT :limit""",
    )
    fun observeRecentForFeed(sourceId: Long, originId: String, limit: Int): Flow<List<ArticleEntity>>

    /** The posts a source's articles are paired with ([ArticleEntity.episodePair]). */
    @Query(
        """SELECT guid, title, episodeKind FROM articles WHERE sourceId = :sourceId
           AND guid IN (SELECT episodePair FROM articles WHERE sourceId = :sourceId AND episodePair IS NOT NULL)""",
    )
    fun observeEpisodePairs(sourceId: Long): Flow<List<EpisodePair>>

    @Query("SELECT * FROM articles WHERE sourceId = :sourceId ORDER BY discoveredAt, id")
    suspend fun allForSource(sourceId: Long): List<ArticleEntity>

    @Query("DELETE FROM articles WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("SELECT id FROM articles WHERE sourceId = :sourceId AND state = 'NEW' AND title = '' AND discoveredAt >= :since")
    suspend fun untitledWaiting(sourceId: Long, since: Instant): List<Long>

    /** Only while the article is untitled and waiting: never over a title the reader gave, or one in an edition. */
    @Query("UPDATE articles SET title = :title WHERE id = :id AND title = '' AND state = 'NEW'")
    suspend fun setTitleIfUntitled(id: Long, title: String): Int

    @Query("UPDATE articles SET pageWords = :words WHERE id = :id")
    suspend fun setPageWords(id: Long, words: Int)

    /** Waiting links of [sourceId] never measured for a reading time, after [afterId], oldest first. */
    @Query(
        """SELECT id FROM articles WHERE sourceId = :sourceId AND id > :afterId AND state = 'NEW'
           AND pageWords IS NULL AND unreadable IS NULL ORDER BY id LIMIT :limit""",
    )
    suspend fun unmeasured(sourceId: Long, afterId: Long, limit: Int): List<Long>

    @Query("SELECT sourceId, MAX(discoveredAt) AS lastNew FROM articles GROUP BY sourceId")
    fun observeActivity(): Flow<List<SourceActivity>>

    @Query("UPDATE articles SET state = :state WHERE id IN (:ids)")
    suspend fun setState(ids: List<Long>, state: ArticleState)

    /** Imported links ticked or archived wherever they came from: read, but not here. */
    @Query("UPDATE articles SET state = 'DELIVERED', ending = 'READ_ELSEWHERE', usedUpBy = NULL, rememberedAt = NULL WHERE id IN (:ids)")
    suspend fun readElsewhere(ids: List<Long>)

    /**
     * Link posts whose page turned out not to be their story become the post itself, at its own
     * page: delivering one must remember and use up that page, not the one it linked to, which the
     * edition didn't carry.
     */
    @Query("UPDATE articles SET url = viaUrl, viaUrl = NULL WHERE id IN (:ids) AND viaUrl IS NOT NULL")
    suspend fun unlinkFromStory(ids: List<Long>)

    /**
     * Used up, as [ending] says: sent, or finished on the phone. One marked done again as sent
     * keeps what tt-rss was last known to have: nothing tells tt-rss of a sent article but its
     * edition, so counting it as unread there would leave it never told, and a later unread made
     * in tt-rss would go unseen.
     */
    @Query(
        """UPDATE articles SET state = 'DELIVERED', ending = :ending, starredAt = NULL, usedUpBy = NULL, rememberedAt = NULL,
           reportedRead = CASE WHEN tellUnread = 1 AND :ending != 'SENT' THEN 0 ELSE reportedRead END, tellUnread = 0
           WHERE id IN (:ids)""",
    )
    suspend fun setDelivered(ids: List<Long>, ending: ArticleEnd = ArticleEnd.SENT)

    /**
     * An edition's articles, sent with it: those the reader hadn't dealt with herself. Not one she
     * skipped, however that was recorded, which stays skipped though its edition goes out: it was
     * in the book, but she had said she didn't want it. Nor one that had reached her already
     * (read or heard on the phone), which keeps how it ended: marking the edition as not sent
     * then takes back only what the send did ([undeliver]).
     */
    @Query(
        """UPDATE articles SET state = 'DELIVERED', ending = 'SENT', starredAt = NULL, usedUpBy = NULL, rememberedAt = NULL, $NOT_TOLD_UNREAD
           WHERE id IN (:ids) AND state NOT IN ('SKIPPED', 'DELIVERED')""",
    )
    suspend fun setSent(ids: List<Long>)

    @Query("SELECT id FROM articles WHERE id IN (:ids) AND state = 'SKIPPED'")
    suspend fun skippedAmong(ids: List<Long>): List<Long>

    /** Of [ids], those used up already: they reached the reader before their edition went out. */
    @Query("SELECT id FROM articles WHERE id IN (:ids) AND state = 'DELIVERED'")
    suspend fun usedUpAmong(ids: List<Long>): List<Long>

    /**
     * Gives back the articles of an edition that won't be sent, in the state each had before it
     * went in (waiting, unless it was starred from sent, skipped or expired), and a done one with
     * how it had ended then ([EditionArticleEntity.endingBefore]), whatever was done to it in the
     * edition since. They keep their stars. Not one also in another unsent edition: after a
     * delivered edition is marked as not sent, an article starred from it may be in a newer one too.
     */
    @Query(
        """UPDATE articles SET state = COALESCE(
               (SELECT stateBefore FROM edition_articles WHERE editionId = :editionId AND articleId = articles.id), 'NEW'),
               ending = (SELECT endingBefore FROM edition_articles WHERE editionId = :editionId AND articleId = articles.id
                         AND stateBefore IN ('DELIVERED', 'SKIPPED', 'EXPIRED')),
               usedUpBy = NULL, rememberedAt = NULL, tellUnread = 0
           WHERE state = 'IN_EDITION' AND id IN (SELECT articleId FROM edition_articles WHERE editionId = :editionId)
           AND id NOT IN (SELECT ea.articleId FROM edition_articles ea JOIN editions e ON e.id = ea.editionId
                          WHERE ea.editionId != :editionId AND ea.articleId IS NOT NULL AND e.status IN ('READY', 'BUILDING'))""",
    )
    suspend fun release(editionId: Long)

    /**
     * Puts a delivered edition's articles back in it, with the stars they went in with: delivery
     * cleared them. Only those that were sent ([SENT_NOT_READ]): one read or heard on the phone
     * stays read, and the star its mark cleared stays cleared, or it would go out again. Not ones
     * taken into a newer edition since: still unsent they aren't delivered, and delivered they
     * went out with it.
     */
    @Query(
        """UPDATE articles SET starredAt = COALESCE(starredAt, :at) WHERE state = 'DELIVERED' AND $SENT_NOT_READ
           AND id IN (SELECT articleId FROM edition_articles WHERE editionId = :editionId AND starred = 1)
           AND id NOT IN ($DELIVERED_SINCE)""",
    )
    suspend fun restoreStars(editionId: Long, at: Instant)

    @Query(
        """UPDATE articles SET state = 'IN_EDITION', usedUpBy = NULL, rememberedAt = NULL WHERE state = 'DELIVERED' AND $SENT_NOT_READ
           AND id IN (SELECT articleId FROM edition_articles WHERE editionId = :editionId)
           AND id NOT IN ($DELIVERED_SINCE)""",
    )
    suspend fun undeliver(editionId: Long)

    /**
     * Forgets that the edition's links went out, matched on the time it was delivered: a link
     * remembered later went out again in another edition, and still counts. After [undeliver]:
     * the link of an article still used up (read on the phone, sent again since) stays.
     */
    @Query(
        """DELETE FROM delivered_urls WHERE deliveredAt = :deliveredAt AND url IN (
               SELECT url FROM articles WHERE state != 'DELIVERED'
               AND id IN (SELECT articleId FROM edition_articles WHERE editionId = :editionId))""",
    )
    suspend fun forgetDelivered(editionId: Long, deliveredAt: Instant)

    /**
     * Stars a source's articles by guid, for stars taken from tt-rss. Not one already delivered:
     * starred there after it went out, it's being kept, not asked for again.
     */
    @Query(
        """UPDATE articles SET starredAt = COALESCE(starredAt, :at) WHERE sourceId = :sourceId AND guid IN (:guids)
           AND state NOT IN ('IN_EDITION', 'DELIVERED')""",
    )
    suspend fun starGuids(sourceId: Long, guids: List<String>, at: Instant)

    @Query("SELECT guid FROM articles WHERE sourceId = :sourceId AND guid IN (:guids) AND state = 'IN_EDITION'")
    suspend fun inEditionAmong(sourceId: Long, guids: List<String>): List<String>

    /** Keeps each first star's time, so repeated taps don't move it back in line. Not while it's in an unsent edition. */
    @Query("UPDATE articles SET starredAt = COALESCE(starredAt, :at) WHERE id IN (:ids) AND state != 'IN_EDITION'")
    suspend fun starAll(ids: Collection<Long>, at: Instant): Int

    /**
     * Refused while an edition started after [buildingSince] is being made: it has taken the
     * articles as candidates and may already have written them into the book.
     */
    @Query(
        """UPDATE articles SET starredAt = NULL WHERE id IN (:ids) AND state != 'IN_EDITION'
           AND NOT EXISTS (SELECT 1 FROM editions WHERE status = 'BUILDING' AND createdAt > :buildingSince)""",
    )
    suspend fun unstarAll(ids: Collection<Long>, buildingSince: Instant): Int

    suspend fun setStarred(id: Long, starred: Boolean, now: Instant): Boolean =
        (if (starred) starAll(listOf(id), now) else unstarAll(listOf(id), now.minus(BUILD_HOLD))) > 0

    /**
     * Skips waiting articles, and ones in an unsent edition: its book can't change, but the article
     * won't come back for another if it's never sent. Their stars go with them. Refused during a
     * build, as for [unstarAll].
     */
    @Query(
        """UPDATE articles SET state = 'SKIPPED', ending = 'SKIPPED', starredAt = NULL, $SKIPPED_BEFORE_TOLD_UNREAD WHERE id IN (:ids) AND state IN ('NEW', 'IN_EDITION')
           AND NOT EXISTS (SELECT 1 FROM editions WHERE status = 'BUILDING' AND createdAt > :buildingSince)""",
    )
    suspend fun skipAll(ids: Collection<Long>, buildingSince: Instant): Int

    /**
     * A done article skipped after all, by a further tap on its mark (see [stepMark]): as
     * [skipAll] leaves a waiting one.
     */
    @Query(
        """UPDATE articles SET state = 'SKIPPED', ending = 'SKIPPED', starredAt = NULL, usedUpBy = NULL, rememberedAt = NULL
           WHERE id = :id AND state IN ('DELIVERED', 'SKIPPED')""",
    )
    suspend fun skipDone(id: Long): Int

    /** See [ArticleEntity.tellUnread]. */
    @Query("UPDATE articles SET tellUnread = 1 WHERE id = :id AND state = 'SKIPPED'")
    suspend fun setTellUnread(id: Long)

    /** Everything a tap on a mark changes on the article itself, put back as it was ([EditionRepository.undoMark]). */
    @Query(
        """UPDATE articles SET state = :state, ending = :ending, starredAt = :starredAt, discoveredAt = :discoveredAt, paidSkipped = :paidSkipped,
               usedUpBy = :usedUpBy, rememberedAt = :rememberedAt, reportedRead = :reportedRead, tellUnread = :tellUnread
           WHERE id = :id""",
    )
    suspend fun restoreMark(
        id: Long, state: ArticleState, ending: ArticleEnd?, starredAt: Instant?, discoveredAt: Instant, paidSkipped: Boolean,
        usedUpBy: Long?, rememberedAt: Instant?, reportedRead: Boolean, tellUnread: Boolean,
    )

    /** Whether an article of a ready edition still stands as a tap on its mark left it: while it does, the tap can be undone. */
    @Query(
        """SELECT EXISTS(SELECT 1 FROM articles a JOIN edition_articles ea ON ea.articleId = a.id JOIN editions e ON e.id = ea.editionId
           WHERE e.id = :editionId AND e.status = 'READY' AND a.id = :id AND a.state = :state AND a.ending IS :ending)""",
    )
    fun observeMarkStands(editionId: Long, id: Long, state: ArticleState, ending: ArticleEnd?): Flow<Boolean>

    /**
     * The copies of an article's link that marking it done used up ([useUpCopies]) and that are
     * still as it left them come back, as [markNotDone] brings one back. Never a copy marked
     * itself, whose [ArticleEntity.usedUpBy] is null: that one the reader did read.
     */
    @Query(
        """UPDATE articles SET state = CASE WHEN id IN ($IN_UNSENT) THEN 'IN_EDITION' ELSE 'NEW' END, ending = NULL, usedUpBy = NULL,
               discoveredAt = :now
           WHERE usedUpBy = :id AND state = 'DELIVERED' AND url = (SELECT url FROM articles WHERE id = :id)""",
    )
    suspend fun bringBackCopies(id: Long, now: Instant)

    /** Keeps a star given since it was skipped. Back in its unsent edition, if it's in one. */
    @Query(
        """UPDATE articles SET state = CASE WHEN id IN ($IN_UNSENT) THEN 'IN_EDITION' ELSE 'NEW' END, ending = NULL, tellUnread = 0,
               starredAt = COALESCE(starredAt, :starredAt) WHERE id = :id AND state = 'SKIPPED'""",
    )
    suspend fun undoSkip(id: Long, starredAt: Instant?): Int

    /**
     * A done article, however it ended, back to waiting, keeping any star, or back in its unsent
     * edition if it's in one. Found again [now], so it gets a week like a new article rather than
     * expiring at the next sync. tt-rss is to be told it's unread ([ArticleEntity.tellUnread]),
     * whatever it was last told: it may have been read there since a skip that was never
     * reported, and a sync that found that out would take it straight back out of the paper.
     * Only with read sync on: off, nothing is told, and a note kept for later would be stale by
     * the time it's on.
     */
    @Query(
        """UPDATE articles SET state = CASE WHEN id IN ($IN_UNSENT) THEN 'IN_EDITION' ELSE 'NEW' END,
               discoveredAt = :now, paidSkipped = 0, ending = NULL, usedUpBy = NULL, rememberedAt = NULL,
               tellUnread = CASE WHEN sourceId IN (SELECT id FROM sources WHERE kind = 'TTRSS' AND markReadOnServer = 1) THEN 1 ELSE 0 END
           WHERE id = :id AND state IN ('SKIPPED', 'EXPIRED', 'DELIVERED')""",
    )
    suspend fun markNotDone(id: Long, now: Instant): Int

    /**
     * A source's done articles (not starred since) to tell the server are read, which it hasn't
     * confirmed: those read or heard on the phone, which no worker reports as one does a sent
     * edition's, and with [skippedToo] the skipped and expired-as-read ones as well. A skipped
     * one from before endings were recorded counts: it was skipped when every such article was
     * reported. A sent one is its edition's worker's to report, once "Mark as not sent" has had
     * its chance, so it's left to that while its edition was delivered after [settled]. After
     * that the worker has reported it or given up, and it's told here, but only from editions
     * delivered since [since]: without that, turning read sync on would mark everything sent
     * while it was off read in tt-rss. Not delivered ones from before endings were recorded,
     * which were reported then or never meant to be. Only those tt-rss can be asked about ([ASKABLE]): the
     * rest it would never confirm, and they would be told again at every sync, ahead of new marks.
     */
    @Query(
        """SELECT guid, originId FROM articles WHERE sourceId = :sourceId AND starredAt IS NULL AND reportedRead = 0
           AND ((state = 'DELIVERED' AND ending IN ('READ_HERE', 'HEARD_HERE'))
                OR (state = 'DELIVERED' AND ending = 'SENT' AND (
                    SELECT MAX(e.deliveredAt) FROM edition_articles ea JOIN editions e ON e.id = ea.editionId JOIN articles a ON a.id = ea.articleId
                    WHERE e.status = 'DELIVERED' AND (a.id = articles.id OR (a.url != '' AND a.url = articles.url))) BETWEEN :since AND :settled)
                OR (state = 'SKIPPED' AND (:skippedToo OR ending IS NULL OR ending IN (:reached))))
           AND $ASKABLE ORDER BY id LIMIT :limit""",
    )
    suspend fun unreportedRead(sourceId: Long, limit: Int, skippedToo: Boolean, since: Instant, settled: Instant, reached: List<String> = ArticleEnd.REACHED): List<TtrssRef>

    /** Of [guids], the source's articles the reader skipped here. */
    @Query("SELECT guid FROM articles WHERE sourceId = :sourceId AND guid IN (:guids) AND state = 'SKIPPED' AND ending = 'SKIPPED'")
    suspend fun skippedGuids(sourceId: Long, guids: List<String>): List<String>

    /**
     * A source's articles to tell the server are unread: waiting ones it last had as read, or is
     * to be told of anyway ([ArticleEntity.tellUnread]), and skipped ones it has as read and is to
     * be told of, unless skips are read there ([skipsRead]). Those it can't be asked about as
     * well: [toldUnreadOnTrust] sees they aren't told again.
     */
    @Query(
        """SELECT guid, originId FROM articles WHERE sourceId = :sourceId
           AND ((state = 'NEW' AND (reportedRead = 1 OR tellUnread = 1))
                OR (state = 'SKIPPED' AND tellUnread = 1 AND reportedRead = 1 AND NOT :skipsRead))
           ORDER BY id LIMIT :limit""",
    )
    suspend fun toTellUnread(sourceId: Long, limit: Int, skipsRead: Boolean): List<TtrssRef>

    /**
     * Of [guids], just told to tt-rss as unread, those it can't be asked about (not [ASKABLE])
     * count as unread there without its word: it would never confirm them, and they would be
     * told again at every sync, undoing a read made in tt-rss each time.
     */
    @Query("UPDATE articles SET reportedRead = 0, tellUnread = 0 WHERE sourceId = :sourceId AND guid IN (:guids) AND NOT $ASKABLE")
    suspend fun toldUnreadOnTrust(sourceId: Long, guids: List<String>)

    /** Read sync turned off or on: what was to be told while it was last on is stale by the time it's on again. */
    @Query("UPDATE articles SET tellUnread = 0 WHERE sourceId = :sourceId AND tellUnread = 1")
    suspend fun dropTellUnread(sourceId: Long)

    /** Skips are now read in tt-rss: one that was to be told as unread is told as read instead, like the rest. */
    @Query("UPDATE articles SET tellUnread = 0, reportedRead = 0 WHERE sourceId = :sourceId AND state = 'SKIPPED' AND tellUnread = 1")
    suspend fun tellSkipsRead(sourceId: Long)

    /**
     * A source's waiting articles the server last had as unread, to check whether they've been read
     * there since. Not starred ones: a star wins. Nor one it's being told is unread: read there is
     * what the telling is for.
     */
    @Query("SELECT guid, originId FROM articles WHERE sourceId = :sourceId AND state = 'NEW' AND starredAt IS NULL AND reportedRead = 0 AND tellUnread = 0")
    suspend fun waitingUnread(sourceId: Long): List<TtrssRef>

    /** Of [guids], a source's done articles tt-rss last confirmed as read. Not one it's being told is unread ([ArticleEntity.tellUnread]): unread there is the app's own doing. */
    @Query("SELECT guid, originId FROM articles WHERE sourceId = :sourceId AND guid IN (:guids) AND state IN ('SKIPPED', 'DELIVERED') AND reportedRead = 1 AND tellUnread = 0")
    suspend fun confirmedReadAmong(sourceId: Long, guids: List<String>): List<TtrssRef>

    /**
     * Read in tt-rss since the last sync, with nothing changed here: out of the paper, ended as
     * the account counts a read there ([ArticleEnd.READ_ELSEWHERE] or [ArticleEnd.SKIPPED_ELSEWHERE]).
     */
    @Query(
        """UPDATE articles SET state = 'SKIPPED', ending = :ending, reportedRead = 1 WHERE sourceId = :sourceId AND guid IN (:guids)
           AND state = 'NEW' AND starredAt IS NULL AND reportedRead = 0 AND tellUnread = 0""",
    )
    suspend fun readOnServer(sourceId: Long, guids: List<String>, ending: ArticleEnd)

    /**
     * Marked unread in tt-rss since the last sync, with nothing changed here: waiting again, and found
     * again [now] so it doesn't expire at once, as when marked unread here.
     */
    @Query(
        """UPDATE articles SET state = CASE WHEN id IN ($IN_UNSENT) THEN 'IN_EDITION' ELSE 'NEW' END,
               reportedRead = 0, discoveredAt = :now, ending = NULL, usedUpBy = NULL, rememberedAt = NULL WHERE sourceId = :sourceId AND guid IN (:guids)
           AND state IN ('SKIPPED', 'DELIVERED') AND reportedRead = 1 AND tellUnread = 0""",
    )
    suspend fun unreadOnServer(sourceId: Long, guids: List<String>, now: Instant)

    /** Of [guids], those of the source's articles waiting or in an unsent edition: unread here. */
    @Query("SELECT guid FROM articles WHERE sourceId = :sourceId AND state IN ('NEW', 'IN_EDITION') AND guid IN (:guids)")
    suspend fun unreadGuids(sourceId: Long, guids: List<String>): List<String>

    /** What tt-rss confirmed. Unread, nothing is left to tell it ([ArticleEntity.tellUnread]). */
    @Query("UPDATE articles SET reportedRead = :read, tellUnread = CASE WHEN :read THEN tellUnread ELSE 0 END WHERE sourceId = :sourceId AND guid IN (:guids)")
    suspend fun setReportedRead(sourceId: Long, guids: List<String>, read: Boolean = true)

    /** Expires one of an aggregator's feeds' unpicked articles; starred ones stay. */
    @Query("UPDATE articles SET state = 'EXPIRED', ending = 'EXPIRED' WHERE sourceId = :sourceId AND originId = :originId AND state = 'NEW' AND starredAt IS NULL")
    suspend fun expireWaitingFromFeed(sourceId: Long, originId: String)

    /**
     * After [release]: what [editionId] gave back to a source or feed left out of the paper since
     * it was made is expired, as leaving it out did to what was waiting then. Left waiting, no
     * edition would take it, and its page would say "left out" over articles waiting. Starred
     * ones stay. [moving] are phone feeds moved to tt-rss, paused but still in the paper.
     */
    @Query(
        """UPDATE articles SET state = 'EXPIRED', ending = 'EXPIRED' WHERE state = 'NEW' AND starredAt IS NULL
           AND id IN (SELECT articleId FROM edition_articles WHERE editionId = :editionId)
           AND (sourceId IN (SELECT id FROM sources WHERE paused = 1 AND id NOT IN (:moving))
                OR EXISTS (SELECT 1 FROM publications p WHERE p.sourceId = articles.sourceId
                           AND p.`key` = COALESCE(articles.originId, '') AND p.leftOut = 1))""",
    )
    suspend fun expireReleasedFromLeftOut(editionId: Long, moving: Set<Long>)

    /** Expires a source's unpicked articles; starred ones are the reader's and stay. */
    @Query("UPDATE articles SET state = 'EXPIRED', ending = 'EXPIRED' WHERE sourceId = :sourceId AND state = 'NEW' AND starredAt IS NULL")
    suspend fun expireWaiting(sourceId: Long)

    /**
     * Expires unpicked articles discovered before [before], except reading-list items and stars.
     * A tt-rss account set to [SourceEntity.markExpiredRead] (and not paused) has them marked read
     * instead, which its next sync passes on to tt-rss with what the reader skipped. Only here, by age: leaving a feed out or
     * changing the category also expire articles, and those stay unread in tt-rss. Old articles
     * arriving for such an account are marked read by [readOnArrival].
     */
    @Query(
        """UPDATE articles SET state = CASE WHEN sourceId IN ($MARKS_EXPIRED_READ) THEN 'SKIPPED' ELSE 'EXPIRED' END, ending = 'EXPIRED', $NOT_TOLD_UNREAD
           WHERE state = 'NEW' AND starredAt IS NULL AND discoveredAt < :before
           AND sourceId IN (SELECT id FROM sources WHERE kind != 'READING_LIST')""",
    )
    suspend fun expireOlderThan(before: Instant): Int

    /**
     * Of [guids], just added for a tt-rss account set to [SourceEntity.markExpiredRead], those
     * published before [before]: marked read as they arrive, as if they had waited their week out
     * here. Each sync takes a feed's newest few unread, so marking those read brings in the next
     * older ones; without this a feed never picked would bring its whole backlog through the paper
     * a few at a time. Only new arrivals: one the reader marked unread keeps its week.
     */
    @Query(
        """UPDATE articles SET state = 'SKIPPED', ending = 'EXPIRED' WHERE sourceId = :sourceId AND guid IN (:guids)
           AND state = 'NEW' AND starredAt IS NULL AND published < :before""",
    )
    suspend fun readOnArrival(sourceId: Long, guids: List<String>, before: Instant)

    /** Of [guids], those a source already has. */
    @Query("SELECT guid FROM articles WHERE sourceId = :sourceId AND guid IN (:guids)")
    suspend fun knownGuids(sourceId: Long, guids: List<String>): List<String>

    /**
     * A source's articles found since [since], newest first: what a new post is judged beside, so
     * a narration that arrives a sync after its post, or alone through tt-rss, still finds it.
     * [originId] narrows a tt-rss account to one of its feeds.
     */
    @Query(
        """SELECT * FROM articles WHERE sourceId = :sourceId AND discoveredAt >= :since
           AND (:originId IS NULL OR originId = :originId) ORDER BY discoveredAt DESC, id DESC LIMIT :limit""",
    )
    suspend fun recentForEpisodes(sourceId: Long, originId: String?, since: Instant, limit: Int): List<ArticleEntity>

    /**
     * Of the rows [recentForEpisodes] would load, those never judged, without their text: whether
     * a sync with nothing new still has a stored post to judge. Both order alike, ties included,
     * since a sync stores all its posts at one time and the two must pick the same rows.
     */
    @Query(
        """SELECT guid, audioUrl IS NOT NULL AS hasAudio FROM (SELECT guid, audioUrl, episodeKind FROM articles
           WHERE sourceId = :sourceId AND discoveredAt >= :since AND (:originId IS NULL OR originId = :originId)
           ORDER BY discoveredAt DESC, id DESC LIMIT :limit) WHERE episodeKind IS NULL""",
    )
    suspend fun unjudgedForEpisodes(sourceId: Long, originId: String?, since: Instant, limit: Int): List<Unjudged>

    /** What a stored article never judged is: not over a kind another sync has just given it. */
    @Query("UPDATE articles SET episodeKind = :kind WHERE sourceId = :sourceId AND guid = :guid AND episodeKind IS NULL")
    suspend fun judgeStored(sourceId: Long, guid: String, kind: EpisodeKind)

    /** The audio a stored article's feed attaches, for one stored without it. */
    @Query(
        """UPDATE articles SET audioUrl = :url, audioType = :type, audioBytes = :bytes, audioSeconds = :seconds
           WHERE sourceId = :sourceId AND guid = :guid AND audioUrl IS NULL""",
    )
    suspend fun keepAudio(sourceId: Long, guid: String, url: String, type: String?, bytes: Long?, seconds: Int?)

    /**
     * Pairs an article found earlier with a post that arrived since, unless it's paired already,
     * with what it's judged to be now the other is there to judge it beside.
     */
    @Query("UPDATE articles SET episodePair = :pair, episodeKind = :kind WHERE sourceId = :sourceId AND guid = :guid AND episodePair IS NULL")
    suspend fun pairEpisode(sourceId: Long, guid: String, pair: String, kind: EpisodeKind)

    /** A source's article by its guid: the post another names as its pair ([ArticleEntity.episodePair]). */
    @Query("SELECT * FROM articles WHERE sourceId = :sourceId AND guid = :guid")
    suspend fun byGuid(sourceId: Long, guid: String): ArticleEntity?

    @Query("UPDATE articles SET audioSeconds = :seconds WHERE id = :id")
    suspend fun setAudioSeconds(id: Long, seconds: Int)

    /** Sets what an article found earlier is, now that more of its source has been seen. */
    @Query("UPDATE articles SET episodeKind = :kind WHERE sourceId = :sourceId AND guid = :guid")
    suspend fun setEpisodeKind(sourceId: Long, guid: String, kind: EpisodeKind)

    /**
     * Old articles keep their row, whose guid stops a feed offering them again, but not the
     * feed's copy of their text, which would otherwise grow the database without end. Counted
     * from delivery where there was one: a link saved long ago and sent today can still be
     * brought back with its text. A starred article keeps it, since it's going out again.
     */
    @Query(
        """UPDATE articles SET feedHtml = NULL WHERE feedHtml IS NOT NULL AND starredAt IS NULL
           AND state IN ('DELIVERED', 'EXPIRED', 'SKIPPED') AND discoveredAt < :before
           AND url NOT IN (SELECT url FROM delivered_urls WHERE deliveredAt >= :before)""",
    )
    suspend fun dropOldFeedHtml(before: Instant): Int

    /**
     * Expires all but the newest [keep] unpicked articles of a source, so a list that grows
     * faster than it's read stays bounded. Starred articles are the reader's and stay.
     */
    @Query(
        """UPDATE articles SET state = 'EXPIRED', ending = 'EXPIRED' WHERE sourceId = :sourceId AND state = 'NEW' AND starredAt IS NULL
           AND id NOT IN (SELECT id FROM articles WHERE sourceId = :sourceId AND state = 'NEW' AND starredAt IS NULL
                          ORDER BY discoveredAt DESC, id DESC LIMIT :keep)""",
    )
    suspend fun keepNewest(sourceId: Long, keep: Int): Int

    /**
     * The edition's sent tt-rss articles to mark read on the server, and tt-rss copies of their
     * links (a story that went out from another source is read too): none from an account set to
     * leave them unread. Sent, as this runs when the marking worker does, possibly hours later: an
     * article can be sent on its own from an unsent edition, or brought back from a sent one, and
     * a copy starred since is going out again.
     */
    @Query(
        """SELECT articles.* FROM articles JOIN sources ON sources.id = articles.sourceId
           WHERE sources.kind = 'TTRSS' AND sources.markReadOnServer = 1 AND articles.state = 'DELIVERED'
           AND (articles.id IN (SELECT articleId FROM edition_articles WHERE editionId = :editionId)
                OR (articles.starredAt IS NULL AND articles.url != '' AND articles.url IN (
                    SELECT a.url FROM edition_articles ea JOIN articles a ON a.id = ea.articleId
                    WHERE ea.editionId = :editionId AND a.url != '' AND a.state = 'DELIVERED')))""",
    )
    suspend fun ttrssInEdition(editionId: Long): List<ArticleEntity>

    /**
     * The edition's own tt-rss articles that are no longer used up, to mark unread on the server
     * after it was marked as not sent. Not ones delivered since in another edition, or marked
     * read here.
     */
    @Query(
        """SELECT articles.* FROM articles JOIN sources ON sources.id = articles.sourceId
           WHERE sources.kind = 'TTRSS' AND sources.markReadOnServer = 1
           AND articles.state NOT IN ('DELIVERED', 'SKIPPED')
           AND articles.id IN (SELECT articleId FROM edition_articles WHERE editionId = :editionId)""",
    )
    suspend fun ttrssUnsentInEdition(editionId: Long): List<ArticleEntity>

    /** The article if it's from tt-rss and its account marks what's sent read there. */
    @Query(
        """SELECT articles.* FROM articles JOIN sources ON sources.id = articles.sourceId
           WHERE articles.id = :id AND sources.kind = 'TTRSS' AND sources.markReadOnServer = 1""",
    )
    suspend fun ttrssArticle(id: Long): ArticleEntity?

    /**
     * The article and the copies of its link that sending it used up (see [deliverCopies]), from
     * tt-rss accounts that mark what's sent read there, as [ttrssInEdition] has them for an edition.
     */
    @Query(
        """SELECT articles.* FROM articles JOIN sources ON sources.id = articles.sourceId
           WHERE sources.kind = 'TTRSS' AND sources.markReadOnServer = 1 AND articles.state = 'DELIVERED'
           AND (articles.id = :id OR (articles.starredAt IS NULL AND articles.url != ''
                AND articles.url = (SELECT url FROM articles WHERE id = :id)))""",
    )
    suspend fun ttrssSentWithLink(id: Long): List<ArticleEntity>
}

/** tt-rss accounts that mark articles read there when they expire here (see [ArticleDao.expireOlderThan]). */
/** [starWaits], of the `articles` table. */
private const val STAR_WAITS = """(starredAt IS NOT NULL AND state != 'IN_EDITION')"""

/** [waitsForBuild], of the `articles` table. */
private const val WAITS_FOR_BUILD = """(state = 'NEW' OR $STAR_WAITS)"""

private const val MARKS_EXPIRED_READ = """SELECT id FROM sources WHERE kind = 'TTRSS' AND paused = 0 AND markReadOnServer = 1 AND markExpiredRead = 1"""

/**
 * An article of tt-rss account :sourceId whose feed is still in the account, going by the last
 * list of its feeds, if there has been one.
 */
private const val FEED_IN_ACCOUNT = """(NOT EXISTS (SELECT 1 FROM sources s WHERE s.id = :sourceId AND s.feedsListedAt IS NOT NULL)
    OR EXISTS (SELECT 1 FROM publications p WHERE p.sourceId = :sourceId AND p.`key` = articles.originId
               AND (p.listed = 1 OR p.outsideCategory = 1)))"""

/**
 * An article of tt-rss account :sourceId whose read state the server can be asked for: its id and
 * its feed's are numbers, as [readStates] needs, and the feed is still in the account.
 */
private const val ASKABLE = """(guid GLOB 'ttrss:[0-9]*' AND substr(guid, 7) NOT GLOB '*[^0-9]*'
    AND originId GLOB '[0-9]*' AND originId NOT GLOB '*[^0-9]*' AND $FEED_IN_ACCOUNT)"""

/**
 * Done again, so no longer to be told as unread ([ArticleEntity.tellUnread]). The telling may
 * have reached tt-rss without being confirmed, so one that was to be told counts as unread there:
 * that is what lets it be told as read.
 */
private const val NOT_TOLD_UNREAD = """tellUnread = 0, reportedRead = CASE WHEN tellUnread = 1 THEN 0 ELSE reportedRead END"""

/**
 * Skipped while it was to be told as unread ([ArticleEntity.tellUnread]). Where skips are read in
 * tt-rss it's told as read instead, as for [NOT_TOLD_UNREAD]. Where they aren't, one tt-rss has as
 * read is still to be told; one it has as unread has nothing left to hear.
 */
private const val SKIPPED_BEFORE_TOLD_UNREAD = """tellUnread = CASE WHEN tellUnread = 1 AND reportedRead = 1
        AND sourceId NOT IN (SELECT id FROM sources WHERE markExpiredRead = 1) THEN 1 ELSE 0 END,
    reportedRead = CASE WHEN tellUnread = 1 AND sourceId IN (SELECT id FROM sources WHERE markExpiredRead = 1) THEN 0 ELSE reportedRead END"""

/** Articles in an edition not yet sent: ready, or being made. */
private const val IN_UNSENT = """SELECT ea.articleId FROM edition_articles ea JOIN editions e ON e.id = ea.editionId
    WHERE ea.articleId IS NOT NULL AND e.status IN ('READY', 'BUILDING')"""

/**
 * A used-up article that went out in an edition, as against one read or heard on the phone; one
 * from before endings were recorded counts, as for [sentInEdition].
 */
private const val SENT_NOT_READ = """(ending = 'SENT' OR ending IS NULL)"""

/** Articles of edition :editionId delivered again in an edition sent after it. */
private const val DELIVERED_SINCE = """SELECT ea.articleId FROM edition_articles ea JOIN editions e ON e.id = ea.editionId
    WHERE ea.editionId != :editionId AND ea.articleId IS NOT NULL AND e.status = 'DELIVERED'
    AND e.deliveredAt > COALESCE((SELECT deliveredAt FROM editions WHERE id = :editionId), 0)"""

/** A source's paid posts with next to nothing free: how many were found, and how many are left out. */
data class PaidOnlyCount(val found: Int, val skipped: Int)

/** One fact about what happened to an article: when it went out, or which unsent edition holds it. */
data class ArticleHistory(val articleId: Long, val sentAt: Instant?, val editionTitle: String?)

/** One delivery's worth of a source's articles. */
data class SentBatch(val sentAt: Instant, val count: Int)

/** How many of a source's articles an unsent edition, by its title, holds. */
data class UnsentCount(val title: String, val count: Int)

/**
 * What a source has done for the paper, for its page's first line: its last [sent] deliveries
 * (newest first), the unsent edition holding some of it, and whether anything of it is [waiting].
 */
data class PaperRecord(val sent: List<SentBatch> = emptyList(), val unsent: UnsentCount? = null, val waiting: Boolean = false)

/** A tt-rss article's guid and the tt-rss feed it came from. */
data class TtrssRef(val guid: String, val originId: String?)

data class EditionContent(
    @Embedded val entry: EditionArticleEntity,
    /** The article's current state; null once its source has been removed. */
    val state: ArticleState?,
    /** How it ended ([ArticleEntity.ending]), meaningful while [state] is a done one. */
    val ending: ArticleEnd? = null,
    /** The article's current star, as against [EditionArticleEntity.starred], its star when the edition was made. */
    val starredAt: Instant? = null,
    /** Left out as a paid post with nothing free ([ArticleEntity.paidSkipped]), which its line says while it's expired. */
    val paidSkipped: Boolean = false,
    /** Where it came from. All null once its source has been removed, as [EditionArticleEntity.articleId] is. */
    val sourceId: Long? = null,
    val sourceKind: SourceKind? = null,
    val sourceName: String? = null,
    val sourcePaused: Boolean? = null,
    /** The tt-rss feed it came from, as [ArticleEntity.originId]; null from a source that is its own publication. */
    val originId: String? = null,
    /**
     * The name of the tt-rss feed it came from, as the account last listed it, else as the article
     * carries it; null from a source that is its own publication. Not
     * [EditionArticleEntity.sourceTitle], which is the byline ("Equator via Longreads").
     */
    val publicationTitle: String? = null,
    /** What the article is beside podcast episodes ([ArticleEntity.episodeKind]); null if never judged. */
    val episodeKind: EpisodeKind? = null,
    /** The post it pairs with ([ArticleEntity.episodePair]), if that is still stored. */
    @Embedded(prefix = "pair_") val pair: EpisodePair? = null,
    /** Whether it has audio of its own ([ArticleEntity.audioUrl]), and its pair; how long each plays, if known. */
    val hasAudio: Boolean = false,
    val pairHasAudio: Boolean = false,
    val audioSeconds: Int? = null,
    val pairAudioSeconds: Int? = null,
) {
    /**
     * The page to open for where this article came from, or null when there is none to open: its
     * source has been removed, or a tt-rss article doesn't name its feed, and a tt-rss account has
     * no page of its own.
     */
    val source: ArticleSource?
        get() {
            val id = sourceId ?: return null
            val kind = sourceKind ?: return null
            val paused = sourcePaused ?: return null
            // A tt-rss account has no page of its own, only its feeds do, so an article that
            // doesn't name its feed has nowhere to go. Never the account's own name instead: that
            // would offer a page that isn't there.
            if (kind == SourceKind.TTRSS) {
                val key = originId ?: return null
                return ArticleSource(id, kind, key, publicationTitle ?: return null, paused)
            }
            return ArticleSource(id, kind, null, sourceName ?: return null, paused)
        }
}

/**
 * Where an article came from, as a page to open: its source, and for a tt-rss account the feed
 * within it ([ArticleEntity.originId], which a feed's page is addressed by).
 */
data class ArticleSource(val id: Long, val kind: SourceKind, val feedKey: String?, val title: String, val paused: Boolean)

/** One row of [EditionDao.observeAllWithMarks]: an edition, and one of its rows if its articles are read ([markId] null if it has none). */
data class EditionWithMark(@Embedded val edition: EditionEntity, val markId: Long?, val state: ArticleState?, val ending: ArticleEnd?, val starred: Boolean)

/** A stored article never judged ([ArticleDao.unjudgedForEpisodes]), and whether it kept its audio. */
data class Unjudged(val guid: String, val hasAudio: Boolean)

/** A post another is paired with, as [ArticleEntity.episodePair] names it. */
data class EpisodePair(val guid: String, val title: String, val episodeKind: EpisodeKind?)

@Dao
interface EditionDao {
    @Query("SELECT * FROM editions WHERE status != 'DELETED' ORDER BY createdAt DESC")
    fun observeAll(): Flow<List<EditionEntity>>

    @Query("SELECT * FROM editions WHERE id = :id AND status != 'DELETED'")
    fun observe(id: Long): Flow<EditionEntity?>

    @Query("SELECT * FROM editions WHERE id = :id")
    suspend fun byId(id: Long): EditionEntity?

    /** Only a ready one: delivered, deleted or released meanwhile, it has nothing left to save. */
    @Query("UPDATE editions SET folderError = :error WHERE id = :id AND status = 'READY'")
    suspend fun setFolderError(id: Long, error: String)

    /**
     * Titles a new edition can't take. A deleted edition that never went out frees its title:
     * Send to Kindle drops only a title it has received. One released as not sent keeps its
     * error, and its title (see [EditionRepository.delete]).
     */
    @Query("SELECT title FROM editions WHERE createdAt >= :since AND NOT (status = 'DELETED' AND deliveredAt IS NULL AND error IS NULL)")
    suspend fun titlesSince(since: Instant): List<String>

    @Query("SELECT * FROM editions WHERE status = :status")
    suspend fun withStatus(status: EditionStatus): List<EditionEntity>

    /** Editions that used their articles up: delivered, or let go with one of [finishedNotes] (finished on the phone). */
    @Query("SELECT COUNT(*) FROM editions WHERE status = 'DELIVERED' OR (status = 'FAILED' AND error IN (:finishedNotes))")
    suspend fun countUsedUp(finishedNotes: List<String>): Int

    /**
     * When each source (and each tt-rss publication) last had an article in a delivered edition,
     * or in one never sent (finished on the phone and still ready, or let go) an article that
     * reached the reader anyway (read or heard there, or sent since with another edition, which
     * is counted for that one too). Not read: an
     * article goes to read for reasons that aren't the reader seeing it there. Starred
     * articles don't count: they go in whatever the turns, and counting them would push the
     * source's other articles to the back.
     */
    @Query(
        """SELECT a.sourceId AS sourceId, a.originId AS originId, MAX(e.createdAt) AS createdAt
           FROM edition_articles ea JOIN articles a ON a.id = ea.articleId JOIN editions e ON e.id = ea.editionId
           WHERE ea.starred = 0 AND (e.status = 'DELIVERED'
               OR (e.status IN ('READY', 'FAILED') AND a.state = 'DELIVERED'))
           GROUP BY a.sourceId, a.originId""",
    )
    suspend fun lastFeatured(): List<Featured>

    /** Whether an edition started after [since] is being made: one older is taken to have crashed. */
    @Query("SELECT EXISTS(SELECT 1 FROM editions WHERE status = 'BUILDING' AND createdAt > :since)")
    suspend fun buildingSince(since: Instant): Boolean

    /** When the newest edition being made was started, or null if none is. */
    @Query("SELECT MAX(createdAt) FROM editions WHERE status = 'BUILDING'")
    fun observeBuildingSince(): Flow<Instant?>

    /** Only for an edition that turned out to have nothing in it, before anything refers to it. */
    @Query("DELETE FROM editions WHERE id = :id")
    suspend fun deleteEmpty(id: Long)

    @Insert
    suspend fun insert(edition: EditionEntity): Long

    @Update
    suspend fun update(edition: EditionEntity)

    @Query("SELECT * FROM editions WHERE fileName IS NOT NULL ORDER BY createdAt DESC")
    suspend fun withFiles(): List<EditionEntity>

    /**
     * Lets go of an edition's book, unless it's ready or being made by now: one marked as not
     * sent since it was listed is ready again, and needs its book to be sent. The count says which.
     */
    @Query("UPDATE editions SET fileName = NULL WHERE id = :id AND status NOT IN ('READY', 'BUILDING')")
    suspend fun clearFile(id: Long): Int

    @Query("DELETE FROM edition_articles WHERE editionId = :editionId")
    suspend fun deleteArticles(editionId: Long)

    @Insert
    suspend fun insertArticles(articles: List<EditionArticleEntity>)

    @Query("SELECT * FROM edition_articles WHERE editionId = :editionId ORDER BY position")
    fun observeArticles(editionId: Long): Flow<List<EditionArticleEntity>>

    @Query(
        """SELECT edition_articles.*, articles.state AS state, articles.ending AS ending, articles.starredAt AS starredAt,
                  COALESCE(articles.paidSkipped, 0) AS paidSkipped, articles.episodeKind AS episodeKind,
                  pair.guid AS pair_guid, pair.title AS pair_title, pair.episodeKind AS pair_episodeKind,
                  articles.audioUrl IS NOT NULL AS hasAudio, pair.audioUrl IS NOT NULL AS pairHasAudio,
                  articles.audioSeconds AS audioSeconds, pair.audioSeconds AS pairAudioSeconds,
                  articles.sourceId AS sourceId, articles.originId AS originId,
                  sources.kind AS sourceKind, sources.title AS sourceName, sources.paused AS sourcePaused,
                  COALESCE(publications.title, articles.originTitle) AS publicationTitle FROM edition_articles
           LEFT JOIN articles ON articles.id = edition_articles.articleId
           LEFT JOIN articles AS pair ON pair.sourceId = articles.sourceId AND pair.guid = articles.episodePair
           LEFT JOIN sources ON sources.id = articles.sourceId
           LEFT JOIN publications ON publications.sourceId = articles.sourceId AND publications.key = articles.originId
           WHERE editionId = :editionId ORDER BY edition_articles.position""",
    )
    fun observeContents(editionId: Long): Flow<List<EditionContent>>

    /**
     * [observeAll] with each ready edition's rows as their articles stand now ([observeReadyMarks]),
     * read together: one row per edition, or per article of a ready one. One let go with a note
     * among [notSent] has its rows too, to say whether what it gave back is done since.
     */
    @Query(
        """SELECT e.*, ea.id AS markId, a.state AS state, a.ending AS ending, a.starredAt IS NOT NULL AS starred FROM editions e
           LEFT JOIN edition_articles ea ON ea.editionId = e.id AND (e.status = 'READY' OR (e.status = 'FAILED' AND e.error IN (:notSent)))
           LEFT JOIN articles a ON a.id = ea.articleId
           WHERE e.status != 'DELETED' ORDER BY e.createdAt DESC, e.id, ea.position""",
    )
    fun observeAllWithMarks(notSent: List<String>): Flow<List<EditionWithMark>>

    /** Every ready edition's rows as their articles stand now, for [finishOf]: a handful of rows, one edition as a rule. */
    @Query(
        """SELECT ea.editionId AS editionId, a.state AS state, a.ending AS ending FROM edition_articles ea
           JOIN editions e ON e.id = ea.editionId LEFT JOIN articles a ON a.id = ea.articleId WHERE e.status = 'READY'""",
    )
    fun observeReadyMarks(): Flow<List<EditionMark>>

    /** [observeReadyMarks] for one edition, now; empty unless it's ready. */
    @Query(
        """SELECT ea.editionId AS editionId, a.state AS state, a.ending AS ending FROM edition_articles ea
           JOIN editions e ON e.id = ea.editionId LEFT JOIN articles a ON a.id = ea.articleId
           WHERE e.status = 'READY' AND ea.editionId = :editionId""",
    )
    suspend fun readyMarks(editionId: Long): List<EditionMark>

    @Query("SELECT articleId FROM edition_articles WHERE editionId = :editionId AND articleId IS NOT NULL ORDER BY position")
    suspend fun articleIds(editionId: Long): List<Long>

    @Query("SELECT articleId FROM edition_articles WHERE editionId = :editionId AND position = :position")
    suspend fun articleIdAt(editionId: Long, position: Int): Long?
}

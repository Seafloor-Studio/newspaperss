package com.app.newspaperss.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import com.app.newspaperss.core.episodes.EpisodeKind
import com.app.newspaperss.core.extract.ContentMode
import com.app.newspaperss.core.extract.FullTextEvidence
import java.time.Duration
import java.time.Instant

enum class SourceKind {
    FEED,
    READING_LIST,
    /** A Tiny Tiny RSS account: its url is the API endpoint and its articles come from many feeds. */
    TTRSS,
    /**
     * A curated list read by a scraper ([com.app.newspaperss.core.lists.CuratedList]): its url is
     * [com.app.newspaperss.core.lists.CuratedLists.sourceUrl] and its siteUrl the page read.
     */
    LIST,
}

@Entity(tableName = "sources", indices = [Index(value = ["url"], unique = true)])
data class SourceEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val kind: SourceKind = SourceKind.FEED,
    val url: String,
    val title: String,
    val siteUrl: String? = null,
    val position: Int = 0,
    /**
     * [ContentMode.PAGE] for the kinds of source that carry no feed text (the reading list and
     * curated lists), otherwise [ContentMode.AUTO]: what the check learns, and what the reader
     * chooses, are kept per [PublicationEntity].
     */
    val contentMode: ContentMode = ContentMode.AUTO,
    val paused: Boolean = false,
    /**
     * Unused, and always null: what these held is kept per [PublicationEntity], or not at all
     * (sections). Kept because dropping a column means rebuilding this table, and dropping it
     * with foreign keys on would delete every article.
     */
    val section: String? = null,
    val contentModeChosen: Boolean = false,
    val fullTextEvidence: FullTextEvidence? = null,
    val fullTextStreak: Int = 0,
    val fullTextDay: Long? = null,
    val maxArticles: Int? = null,
    /** tt-rss only: the category to take unread articles from, null for all of them. */
    val ttrssCategoryId: Int? = null,
    val ttrssCategoryTitle: String? = null,
    /** tt-rss only: sync read status both ways, Settings' "Sync read status with tt-rss". */
    val markReadOnServer: Boolean = true,
    /**
     * tt-rss only, with [markReadOnServer]: what the reader skips here is marked read on the
     * server, and an article that waits here past its keep window is marked read there too,
     * rather than expiring. Off, the server hears "read" only of what reached the reader.
     */
    @ColumnInfo(defaultValue = "0") val markExpiredRead: Boolean = false,
    /**
     * tt-rss only, with [markReadOnServer]: an article read in tt-rss while it waited here counts
     * as skipped ([ArticleEnd.SKIPPED_ELSEWHERE]) rather than read ([ArticleEnd.READ_ELSEWHERE]),
     * for a reader who marks things read there to be rid of them.
     */
    @ColumnInfo(defaultValue = "0") val readThereIsSkipped: Boolean = false,
    /** tt-rss only: what the reader stars in tt-rss goes in the next edition, once each ([TtrssStarEntity]). */
    @ColumnInfo(defaultValue = "0") val takeTtrssStars: Boolean = false,
    /**
     * tt-rss only: the stars already there when [takeTtrssStars] was turned on have been noted,
     * and stay out of the paper: a long list of kept stars would otherwise all go in at once.
     */
    @ColumnInfo(defaultValue = "0") val ttrssStarsNoted: Boolean = false,
    /** tt-rss only: the newest article id [FeedSync] has looked at for posts, read or not. */
    val ttrssSeenId: Long? = null,
    /**
     * tt-rss only: when the full list of the account's feeds last filled in its publications
     * ([PublicationEntity.listed]); null before the first, and after the category changes.
     */
    val feedsListedAt: Instant? = null,
    val addedAt: Instant = Instant.now(),
    val lastFetchedAt: Instant? = null,
    /** The last sync error, cleared by the next successful sync. */
    val lastError: String? = null,
    /** When the current run of failed syncs began; null while syncs succeed. */
    val failingSince: Instant? = null,
    /**
     * A problem reporting back to the service (tt-rss not marking delivered articles read).
     * Kept apart from [lastError] so a successful sync doesn't hide it; cleared when reporting
     * back succeeds.
     */
    val serverNote: String? = null,
    /** Unused, and always false: the switch is kept per [PublicationEntity.skipPaidPosts]. Kept as [section] is. */
    @ColumnInfo(defaultValue = "0") val skipPaidPosts: Boolean = false,
)

/** Stored by name, and the DAO queries spell names out as SQL strings ('NEW'): renaming one breaks them. */
enum class ArticleState {
    NEW,
    /** In an edition that hasn't been delivered yet; goes back to NEW if it never is. */
    IN_EDITION,
    /** Used up because it reached the reader: sent in an edition, or finished on the phone ([ArticleEnd] says which). */
    DELIVERED,
    /**
     * Taken out of the paper without going in an edition: skipped here, read in tt-rss, or expired
     * for an account that marks those read ([ArticleEnd] says which). Marked read in tt-rss when
     * read status syncs.
     */
    SKIPPED,
    /** Never picked, and no longer waiting: older than the keep window, its feed left out, or a paid post skipped. */
    EXPIRED,
}

/**
 * How an article that's done ended, which [ArticleState] alone doesn't say. [reachedReader] is
 * the one place that decides which endings show ✓: the rest show ○. Stored by name, and
 * the DAO queries spell names out as SQL strings, as for [ArticleState].
 */
enum class ArticleEnd(val reachedReader: Boolean) {
    /** Its link went out in an edition that was sent. */
    SENT(true),
    /** Read to its end in the app, or marked done there. */
    READ_HERE(true),
    /** Heard through in Listen. */
    HEARD_HERE(true),
    /** Marked read in tt-rss while it waited here. */
    READ_ELSEWHERE(true),
    /** The reader took it out unread. */
    SKIPPED(false),
    /** Marked read in tt-rss while it waited here, for an account where that counts as skipping ([SourceEntity.readThereIsSkipped]). */
    SKIPPED_ELSEWHERE(false),
    /** It waited its time out, or its feed was left out, or it was a paid post with nothing free. */
    EXPIRED(false),
    ;

    companion object {
        /** The names of the endings that reached the reader, for the query that tells tt-rss what was read. */
        val REACHED: List<String> = entries.filter { it.reachedReader }.map { it.name }
    }
}

/** A star the next build acts on. One on an article already in an unsent edition can't change that edition. */
fun starWaits(state: ArticleState, starredAt: Instant?): Boolean = starredAt != null && state != ArticleState.IN_EDITION

/**
 * What the next build may take, if it can be read ([ArticleEntity.unreadable]): a new article, or
 * a starred one, which a star brings back even when it's done. In SQL, [WAITS_FOR_BUILD].
 */
fun waitsForBuild(state: ArticleState, starredAt: Instant?): Boolean = state == ArticleState.NEW || starWaits(state, starredAt)

/** Still to be read: waiting for an edition, or in one that hasn't gone out. Every other state is a done one. */
val ArticleState.waiting: Boolean get() = this == ArticleState.NEW || this == ArticleState.IN_EDITION

/** Whether a done article reached the reader. One from before endings were recorded did if it was delivered. */
fun reachedReader(state: ArticleState, ending: ArticleEnd?): Boolean = ending?.reachedReader ?: (state == ArticleState.DELIVERED)

/** Whether a done article went out in an edition, as far as its row says: one from before endings were recorded counts if it was delivered. */
fun sentInEdition(state: ArticleState, ending: ArticleEnd?): Boolean = ending == ArticleEnd.SENT || (ending == null && state == ArticleState.DELIVERED)

@Entity(
    tableName = "articles",
    foreignKeys = [ForeignKey(entity = SourceEntity::class, parentColumns = ["id"], childColumns = ["sourceId"], onDelete = ForeignKey.CASCADE)],
    // sourceId with discoveredAt answers Sources' "last new" per source, and starredAt Today's count
    // of stars waiting, without reading every article: both are watched, so they run on each write.
    indices = [
        Index(value = ["sourceId", "guid"], unique = true), Index("url"), Index("state"),
        Index(value = ["sourceId", "discoveredAt"]), Index("starredAt"),
    ],
)
data class ArticleEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sourceId: Long,
    val guid: String,
    val url: String,
    val title: String,
    val author: String? = null,
    val published: Instant? = null,
    /** The feed's own HTML for the article, if it has any. */
    val feedHtml: String? = null,
    val discoveredAt: Instant = Instant.now(),
    val state: ArticleState = ArticleState.NEW,
    /**
     * When the reader starred it for the next edition, or null. A flag beside [state], not a
     * state of its own, so unstarring leaves the article as it was. Stars never expire and are
     * cleared on delivery.
     */
    val starredAt: Instant? = null,
    /**
     * The publication an aggregator source (tt-rss) got the article from: its feed id there,
     * so the per-source cap applies per publication, and its title, for the byline. Null for
     * articles from a feed of their own.
     */
    val originId: String? = null,
    val originTitle: String? = null,
    /** Words in a saved link's article, counted when its page is first looked up: the reading list's time estimate. */
    val pageWords: Int? = null,
    /**
     * tt-rss only: the server has it as read, from a sync or delivery. Compared with [state] at each
     * sync to tell the server what the reader finished, or marked not done, here since.
     */
    @ColumnInfo(defaultValue = "0") val reportedRead: Boolean = false,
    /**
     * tt-rss only: the server is to be told, once, that this article is unread, which
     * [reportedRead] and [state] alone can't say. Set, with read sync on, when the reader marks
     * one not done (a skip is never asked about, so it may have been read there since), and when
     * she skips one that had been reported read, for an account that leaves skips unread there
     * (a skip reported while the account marked them read looks the same and must stay read).
     * Cleared when tt-rss confirms it, and when it no longer holds: marked done or skipped
     * again, or read sync or the switch for skips changed.
     */
    @ColumnInfo(defaultValue = "0") val tellUnread: Boolean = false,
    /**
     * How it ended, read only while [state] is one of the done ones. Null on a done one from
     * before this was recorded, which the rows word by [state] alone.
     */
    val ending: ArticleEnd? = null,
    /**
     * The article whose done mark used this copy of its link up ([ArticleDao.useUpCopies]), so
     * that taking the mark back brings back only what it used up; null on one marked itself.
     */
    val usedUpBy: Long? = null,
    /**
     * When this article's done mark remembered its link as delivered, if nothing had before:
     * taking the mark back forgets only a memory it made ([ArticleDao.forgetRemembered]).
     */
    val rememberedAt: Instant? = null,
    /**
     * A link post's own page, when [url] is the story it points to (see
     * [com.app.newspaperss.core.feed.LinkPosts]); null for an ordinary article.
     */
    val viaUrl: String? = null,
    /** A paid post that turned out, when an edition tried it, to have next to nothing free. */
    @ColumnInfo(defaultValue = "0") val paidOnly: Boolean = false,
    /**
     * Left out, as EXPIRED, for its publication's [PublicationEntity.skipPaidPosts] the first time it was found
     * [paidOnly]. Cleared when the reader marks it unread: then they want it, and it isn't skipped again.
     */
    @ColumnInfo(defaultValue = "0") val paidSkipped: Boolean = false,
    /**
     * A saved link that can never be read in an edition, and why in a few words ("not a web
     * page", "error 410"): a PDF, a video, a page gone or too large. Editions leave it out, and
     * the reading list says so, rather than it waiting there for ever.
     */
    val unreadable: String? = null,
    /**
     * The audio file the feed attached to it, if any (a podcast's episode, a narration): its
     * address, type, and size in bytes when the feed gives one.
     */
    val audioUrl: String? = null,
    val audioType: String? = null,
    val audioBytes: Long? = null,
    /**
     * How long its audio plays, in seconds: the feed's own length when it gives one, or measured
     * from the file's first bytes when an edition takes it or the post it reads
     * ([com.app.newspaperss.listen.AudioLengths]). Null until known.
     */
    val audioSeconds: Int? = null,
    /**
     * What it is beside the podcast episodes it may belong to, as the detector judged it
     * ([com.app.newspaperss.core.episodes.EpisodeDetector]), judged again as its pair turns up. Null for an
     * article from before the detector, and for saved links, which it never judges.
     */
    val episodeKind: EpisodeKind? = null,
    /** The guid of the other post of the same episode in the same source: notes and transcript, a narration and its post. */
    val episodePair: String? = null,
) {
    /**
     * When it was published, for showing: a date more than a day after it was fetched is a
     * feed's mistake (scheduled posts, wrong zones, two-digit years), so the fetch date stands in.
     */
    val shownDate: Instant get() = published?.takeUnless { it.isAfter(discoveredAt.plus(Duration.ofDays(1))) } ?: discoveredAt
}

/**
 * Who wrote a source's articles, as against how they arrive: a feed's own publication has [key]
 * "", and each feed in a tt-rss account is one, keyed by its id there ([ArticleEntity.originId]).
 * Settings about the writing live here (article text, cap, left out, paid posts), settings about
 * the connection on the source. A row is written only once there's something to keep, so no
 * row means the defaults.
 */
@Entity(
    tableName = "publications",
    primaryKeys = ["sourceId", "key"],
    foreignKeys = [ForeignKey(entity = SourceEntity::class, parentColumns = ["id"], childColumns = ["sourceId"], onDelete = ForeignKey.CASCADE)],
)
data class PublicationEntity(
    val sourceId: Long,
    val key: String,
    /**
     * What the automatic full-text check has learned (see
     * [com.app.newspaperss.core.extract.FullTextCheck]); a mode the reader chose is [chosenMode].
     */
    val contentMode: ContentMode = ContentMode.AUTO,
    /** The latest article's [FullTextEvidence] and the run of days behind it. */
    val fullTextEvidence: FullTextEvidence? = null,
    val fullTextStreak: Int = 0,
    /** The epoch day the last piece of evidence was counted. */
    val fullTextDay: Long? = null,
    /** The epoch day a long item was last checked against its page. */
    val checkedDay: Long? = null,
    /** The name it was last listed under, so a left-out feed stays listed after its articles are gone. */
    val title: String? = null,
    /**
     * The reader left it out of the paper: sync stops fetching it and the planner skips any of its
     * articles still here, unless starred.
     */
    @ColumnInfo(defaultValue = "0") val leftOut: Boolean = false,
    /** The article text the reader chose, which the check leaves alone; null leaves it to the check. */
    val chosenMode: ContentMode? = null,
    /** At most this many articles per edition; null follows the edition setting. */
    val maxArticles: Int? = null,
    /**
     * Leave out posts with next to nothing free, paid or for subscribers (see
     * [com.app.newspaperss.core.extract.ExtractedArticle.nothingFree]) instead of giving them a place.
     */
    @ColumnInfo(defaultValue = "0") val skipPaidPosts: Boolean = false,
    /**
     * Listen's voice reads its posts even where they have a recording to play in their place
     * (see [com.app.newspaperss.listen.Readings]).
     */
    @ColumnInfo(defaultValue = "0") val recordingsOff: Boolean = false,
    /** tt-rss only: the feed's own address, from the account's feed list. */
    val feedUrl: String? = null,
    /** tt-rss only: the feed's site, as its articles name it. */
    val siteUrl: String? = null,
    /** tt-rss only: the category it's in there. */
    val category: String? = null,
    /**
     * tt-rss only: in the latest full list of the feeds the account takes articles from
     * ([SourceEntity.feedsListedAt]). A feed unsubscribed there, or outside the chosen category,
     * isn't.
     */
    @ColumnInfo(defaultValue = "0") val listed: Boolean = false,
    /**
     * tt-rss only: in the account but outside the category the paper takes articles from, in the
     * same list as [listed]. Sources counts these as "Not in your paper".
     */
    @ColumnInfo(defaultValue = "0") val outsideCategory: Boolean = false,
    /**
     * tt-rss only: subscribed there but not fetched by it yet, as of the same list as [listed].
     * A feed added from here has nothing to give until tt-rss's own schedule gets to it.
     */
    @ColumnInfo(defaultValue = "0") val awaitingFirstFetch: Boolean = false,
    /**
     * tt-rss only: why tt-rss's own latest try to fetch the feed failed, as it words it; null
     * when it worked. tt-rss fetches its feeds itself, so without this a dead feed just goes quiet.
     */
    val serverError: String? = null,
    /** tt-rss only: when the feed last posted, of the articles the app has seen there, read or not. */
    val newestPostAt: Instant? = null,
    /** tt-rss only: when the app started watching the feed post, for one with no post seen since. */
    val watchedSince: Instant? = null,
) {
    /** tt-rss only: still in the account, in the paper's category or outside it. */
    val inAccount: Boolean get() = listed || outsideCategory

    /**
     * This feed with [other]'s settings: what moving a feed between the phone and tt-rss keeps.
     * A setting added to the feed belongs here, or a move drops it.
     */
    fun withSettingsOf(other: PublicationEntity) = copy(
        contentMode = other.contentMode,
        fullTextEvidence = other.fullTextEvidence,
        fullTextStreak = other.fullTextStreak,
        fullTextDay = other.fullTextDay,
        checkedDay = other.checkedDay,
        chosenMode = other.chosenMode,
        maxArticles = other.maxArticles,
        skipPaidPosts = other.skipPaidPosts,
        recordingsOff = other.recordingsOff,
    )

    companion object {
        /** The key of a source's own feed, and of an article with no [ArticleEntity.originId]. */
        const val OWN = ""

        fun keyOf(article: ArticleEntity) = article.originId ?: OWN
    }
}

/** A feed an aggregator's articles came from, as the source page lists it. */
data class FeedName(val originId: String, val title: String?, val lastSeen: Instant)

/**
 * A link that went out in a delivered edition, or that the reader marked read in a feed since
 * moved to tt-rss. Kept apart from articles, which go when their source is removed, so a source
 * removed and added again, or a story that turns up later in another source, doesn't deliver it
 * a second time.
 */
@Entity(tableName = "delivered_urls")
data class DeliveredUrlEntity(
    @PrimaryKey val url: String,
    val deliveredAt: Instant,
)

/**
 * A star in tt-rss that an account set to [SourceEntity.takeTtrssStars] has seen: taken into the
 * paper, or there when the option was turned on. Kept apart from articles, which are trimmed, so a
 * star kept for months doesn't go in again. Forgotten when the star goes, so starring it again
 * sends it again.
 */
@Entity(
    tableName = "ttrss_stars",
    primaryKeys = ["sourceId", "articleId"],
    foreignKeys = [ForeignKey(entity = SourceEntity::class, parentColumns = ["id"], childColumns = ["sourceId"], onDelete = ForeignKey.CASCADE)],
)
data class TtrssStarEntity(val sourceId: Long, val articleId: Long)

/** How an edition stood when a newer one was made and it was let go unsent. */
enum class Released {
    /** With articles to give back for the next edition. */
    GAVE_BACK,

    /** Finished on the phone, something in it read or heard: nothing went back. */
    READ,

    /** Finished on the phone with everything skipped. */
    SKIPPED,
}

enum class EditionStatus {
    BUILDING, READY, DELIVERED, FAILED,

    /**
     * Deleted by the reader: only the row stays. One that was delivered, or released as not sent
     * (its error kept), holds its title, so a later edition can't take the same one (Send to
     * Kindle drops a title it has seen). Hidden everywhere else.
     */
    DELETED,
}

/**
 * How a ready edition finished by itself, with nothing in it left to send: at least one of its
 * articles reached the reader on the phone, or none did. Never stored while the edition is ready:
 * [finishOf] works it out from its articles, so marking one not done makes it ready to send again.
 */
enum class EditionFinish { READ, SKIPPED }

/** One row of an edition's contents as its article stands now; [state] is null once the article is gone. */
data class EditionMark(val editionId: Long, val state: ArticleState?, val ending: ArticleEnd?)

/**
 * Whether an edition with these rows has finished: none of its articles is still not done.
 *
 * @param goneCounts a row whose article is gone (its source was removed) keeps the edition from
 *   finishing: it's in the book, nothing says it was read, and it has no mark to say so with. Only
 *   sending the book gets it to the reader, so Send stays the edition's next step. False once the
 *   edition is let go, when the question is only whether anything went back.
 */
fun finishOf(marks: List<EditionMark>, goneCounts: Boolean = true): EditionFinish? {
    val here = marks.filter { it.state != null }
    if (here.isEmpty() || (goneCounts && here.size < marks.size)) return null
    if (here.any { it.state?.waiting == true }) return null
    return if (here.any { reachedReader(it.state!!, it.ending) }) EditionFinish.READ else EditionFinish.SKIPPED
}

/**
 * How an edition let go as not sent has finished since: every article it gave back was read,
 * heard or skipped, with none still waiting. Null if any went out in a later edition: "Not sent"
 * and its note already say where that one went.
 *
 * @param starred one of them is starred, which brings a done article back: it waits for an edition again.
 */
fun finishedSince(marks: List<EditionMark>, starred: Boolean): EditionFinish? =
    if (starred || marks.any { it.state != null && sentInEdition(it.state, it.ending) }) null else finishOf(marks, goneCounts = false)

@Entity(tableName = "editions")
data class EditionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val title: String,
    val createdAt: Instant = Instant.now(),
    val status: EditionStatus = EditionStatus.BUILDING,
    /** The EPUB, relative to the app's editions directory. */
    val fileName: String? = null,
    val articleCount: Int = 0,
    val minutes: Double = 0.0,
    /**
     * When it was last delivered. Kept when it's marked as not sent: sending it again then knows
     * the work done on first delivery is done.
     */
    val deliveredAt: Instant? = null,
    val error: String? = null,
    /**
     * Why its copy to the reader's folder last failed, in words for the reader. Means something
     * only while it's [EditionStatus.READY]: it's cleared when the edition is delivered.
     */
    val folderError: String? = null,
    /**
     * Let go unsent when a newer edition was made, and how it stood then; null for any other
     * edition. Set with [EditionStatus.FAILED], whose [error] is then its note for the reader,
     * and cleared if it's sent after all. Deleted, it keeps both, and means nothing.
     */
    val released: Released? = null,
)

@Entity(
    tableName = "edition_articles",
    foreignKeys = [
        ForeignKey(entity = EditionEntity::class, parentColumns = ["id"], childColumns = ["editionId"], onDelete = ForeignKey.CASCADE),
        // SET_NULL, not CASCADE: removing a source mustn't erase past editions' contents.
        ForeignKey(entity = ArticleEntity::class, parentColumns = ["id"], childColumns = ["articleId"], onDelete = ForeignKey.SET_NULL),
    ],
    indices = [Index("editionId"), Index("articleId")],
)
data class EditionArticleEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val editionId: Long,
    /** Null once the article's source has been removed. */
    val articleId: Long?,
    val position: Int,
    // Copied so an edition's contents survive its source being deleted.
    val title: String,
    val sourceTitle: String,
    val minutes: Double,
    /** It went in because it was starred. */
    @ColumnInfo(defaultValue = "0") val starred: Boolean = false,
    /**
     * The article's state before it went in, which it gets back if the edition is never sent: a
     * starred article that was delivered, marked read or expired stays so once unstarred.
     */
    val stateBefore: ArticleState? = null,
    /** How it had ended ([ArticleEntity.ending]) when [stateBefore] is a done state, given back with it. */
    val endingBefore: ArticleEnd? = null,
)

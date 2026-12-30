package com.app.newspaperss.data

import androidx.room.withTransaction
import com.app.newspaperss.core.net.HttpClient
import com.app.newspaperss.core.ttrss.TtrssCategory
import com.app.newspaperss.core.ttrss.TtrssClient
import com.app.newspaperss.core.ttrss.TtrssException
import com.app.newspaperss.core.ttrss.TtrssFeed
import com.app.newspaperss.core.ttrss.TtrssSubscription
import kotlinx.coroutines.flow.first
import java.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import java.io.IOException
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The tt-rss account as the screens show it.
 *
 * @property source the account's source; null when there's none (never signed in, or signed out).
 * @property user the saved username, readable even when the password isn't.
 * @property usable a saved login for [source] whose password can be read.
 */
data class TtrssStatus(val source: SourceEntity?, val user: String?, val usable: Boolean) {
    /** Articles can come from it: there's a source and a login that works for it. */
    val signedIn get() = source != null && usable

    companion object {
        val NONE = TtrssStatus(null, null, false)
    }
}

/** Connecting a tt-rss account, forgetting it, and telling tt-rss what was delivered. */
class TtrssRepository(
    private val db: AppDatabase,
    private val http: HttpClient,
    private val accounts: TtrssAccountStore,
    private val sources: SourceRepository,
    private val clock: Clock = Clock.systemUTC(),
) {
    /**
     * The login and when tt-rss last refused it here. After a refusal, tt-rss refuses that user
     * for 5 seconds whatever the password, and each try starts the wait again
     * (`AUTH_MIN_INTERVAL`), so a quickly corrected typo comes back as a wrong password too.
     * Its answer is the same either way; only the timing tells them apart.
     */
    @Volatile private var lastRefusal: Pair<Pair<String, String>, Instant>? = null

    sealed interface Check {
        data class Failed(val message: String) : Check
        /** The login works; [feeds] is null if they couldn't be read. */
        data class Passed(val feeds: List<TtrssFeed>?) : Check
    }

    /** Logs in to check the account and reads its feeds, saving nothing. */
    private suspend fun check(address: String, user: String, password: String): Check {
        val account = TtrssAccount(TtrssClient.apiUrl(address), user.trim(), password)
        val started = clock.instant()
        account.client(http).session { client ->
            try {
                client.login()
                // Only shown to the reader: failing to read them isn't failing to sign in.
                val feeds = try {
                    client.allFeeds()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
                return Check.Passed(feeds)
            } catch (e: TtrssException) {
                if (e !is TtrssException.LoginFailed) return Check.Failed(e.reason)
                val who = account.apiUrl to account.user.lowercase()
                val soonAfterAnother = lastRefusal?.let { (last, at) -> last == who && started < at + LOCKOUT } == true
                lastRefusal = who to clock.instant()
                return Check.Failed(if (soonAfterAnother) REFUSED_SOON_AFTER else e.reason)
            } catch (e: IOException) {
                return Check.Failed(
                    if (FeedSync.tooSlow(e)) "${address.trim()} took too long to answer. Try again in a moment."
                    else "Couldn't reach ${address.trim()}. Check the address and your connection.",
                )
            }
        }
    }

    /** What a sign-in found in the account: [feeds] in [categories] (the ones that have feeds). */
    data class Found(val feeds: Int, val categories: Int)

    sealed interface SignIn {
        data class Failed(val message: String) : SignIn
        /** Signed in and saved; [found] is null if the feed list couldn't be read. */
        data class SignedIn(val found: Found?) : SignIn
    }

    /**
     * Checks the login and, if it works, saves it and adds its source, taking articles from all
     * feeds. The same login signing in again keeps its category; another one starts from all.
     *
     * @param saved runs straight after the account is saved, e.g. to record the server setup.
     *   The saving and it can't be cancelled once begun: cut short between them, the account
     *   would be there with nothing saying it was chosen.
     */
    suspend fun signIn(address: String, user: String, password: String, saved: suspend () -> Unit = {}): SignIn {
        val check = check(address, user, password)
        if (check is Check.Failed) return SignIn.Failed(check.message)
        val feeds = (check as Check.Passed).feeds
        withContext(NonCancellable) {
            add(address, user, password)?.let { return@withContext it }
            saved()
            null
        }?.let { return SignIn.Failed(it) }
        return SignIn.SignedIn(feeds?.let { f -> Found(f.size, f.mapNotNull { it.categoryId }.distinct().size) })
    }

    /**
     * What [bringFeedsHome] did: feeds [added] to the phone, [alreadyHere] on it, and [noAddress]
     * left behind; [toResume] are the phone feeds to unpause once signed out.
     */
    data class BroughtHome(
        val added: Int, val alreadyHere: Int, val noAddress: Int, val toResume: List<Long> = emptyList(),
        /** tt-rss didn't give a fresh list: the feeds are those of the last one, which may be out of date. */
        val fromOldList: Boolean = false,
    )

    /**
     * Before leaving the server: the account's feeds in the paper become phone feeds, with their
     * settings (article text, cap, paid posts). Not a feed outside the paper's category, which the
     * paper wasn't taking, nor one the feed list hasn't given an address for. A feed already on the
     * phone stays as it is, paused or not. The articles stay with the account.
     *
     * The feeds come paused, for [resumeBroughtHome] after signing out: the app killed in between
     * would otherwise fetch each feed both here and from tt-rss.
     */
    suspend fun bringFeedsHome(): BroughtHome {
        val none = BroughtHome(0, 0, 0)
        // A fresh list, if tt-rss answers soon: the one kept goes stale when the category changes,
        // and there's none before the first. The reader is waiting, so not for long.
        val listed = usableAccount()?.let { (login, source) ->
            login.client(http).session { client ->
                try {
                    withTimeoutOrNull(LIST_BEFORE_LEAVING.toMillis()) { listTtrssFeeds(db, client, source, clock.instant()) } == true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    false
                }
            }
        } == true
        return db.withTransaction {
            val account = accountSource() ?: return@withTransaction none
            val publications = db.sources().allPublications().filter { it.sourceId == account.id && it.key != PublicationEntity.OWN }
            // Without a fresh list, the last one: never more than the paper took then.
            val feeds = publications.filter { it.listed }
            val phone = db.sources().all().filter { it.kind == SourceKind.FEED }.toMutableList()
            val toResume = mutableListOf<Long>()
            var added = 0
            var alreadyHere = 0
            var noAddress = 0
            for (feed in feeds) {
                val url = feed.feedUrl
                val here = url?.let { u -> phone.firstOrNull { sameFeed(it.url, u) } }
                when {
                    url.isNullOrBlank() -> noAddress++
                    // Paused or not: a pause on the phone is the reader's.
                    here != null -> alreadyHere++
                    else -> {
                        val id = sources.addFeed(url, feed.title)
                        db.sources().savePublication(
                            PublicationEntity(sourceId = id, key = PublicationEntity.OWN).withSettingsOf(feed),
                        )
                        db.sources().setPaused(id, true)
                        // Left out of the paper is what pausing is for a phone feed: that one stays paused.
                        if (!feed.leftOut) toResume += id
                        db.sources().byId(id)?.let { phone += it }
                        added++
                    }
                }
            }
            BroughtHome(added, alreadyHere, noAddress, toResume, fromOldList = !listed)
        }
    }

    /** Unpauses the feeds [bringFeedsHome] brought, once the account is gone. */
    suspend fun resumeBroughtHome(brought: BroughtHome) = brought.toResume.forEach { sources.setLeftOut(it, false) }

    /** Forgets the login and removes the account's source, with its articles. */
    suspend fun signOut() {
        accounts.clear()
        db.sources().ofKind(SourceKind.TTRSS).forEach { sources.remove(it) }
    }

    /** The account's source and whether its saved login can be used, kept up to date. */
    fun observeStatus(): Flow<TtrssStatus> = combine(sources.observe(), accounts.observe()) { all, stored ->
        val source = all.firstOrNull { it.kind == SourceKind.TTRSS }
        when (stored) {
            is StoredAccount.Ready -> TtrssStatus(source, stored.account.user, usable = source != null && stored.account.apiUrl == source.url)
            StoredAccount.Locked -> TtrssStatus(source, accounts.login()?.second, usable = false)
            StoredAccount.None -> TtrssStatus(source, null, usable = false)
        }
    }

    /**
     * Saves an account that [check] passed and adds its source. The same login signing in again
     * keeps the category it had; another starts from all unread. Returns an error to show the
     * reader, or null.
     */
    private suspend fun add(address: String, user: String, password: String): String? {
        val account = TtrssAccount(TtrssClient.apiUrl(address), user.trim(), password)
        val previous = try {
            accounts.login()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        try {
            accounts.save(account)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            // Some devices' Keystore throws runtime exceptions of its own.
            return "Couldn't store the password securely on this phone."
        }
        // Category and feed ids belong to each tt-rss user, and this may be another user on the same
        // server. Another login starts from all unread; its feeds' publications (left out, what the
        // text check learned) aren't, so they're kept for the same user signing in again, after a
        // lost Keystore key say, and go only when the login is another one or was forgotten.
        val sameLogin = previous == (account.apiUrl to account.user)
        // Another user's articles, stars included, would go in under this one's feed ids: the source
        // goes with them, as for another server. A new source rather than emptying this one, so a
        // sync still running for the first user can't add theirs back: its source is gone.
        if (previous != null && !sameLogin) db.sources().ofKind(SourceKind.TTRSS).forEach { sources.remove(it) }
        val sourceId = sources.addTtrss(account.apiUrl)
        db.withTransaction {
            val kept = if (sameLogin) db.sources().byId(sourceId) else null
            db.sources().setTtrssCategory(sourceId, kept?.ttrssCategoryId, kept?.ttrssCategoryTitle)
            if (!sameLogin) db.sources().clearPublications(sourceId)
        }
        return null
    }

    sealed interface Categories {
        data class Loaded(val categories: List<TtrssCategory>) : Categories
        data class Failed(val message: String) : Categories
    }

    /**
     * The account's categories, for choosing which one its source takes articles from, or with
     * [includeEmpty] one to subscribe a feed into.
     */
    suspend fun categories(includeEmpty: Boolean = false): Categories {
        val account = accounts.ready() ?: return Categories.Failed(FeedSync.SIGN_IN_AGAIN)
        return account.client(http).session { client ->
            try {
                Categories.Loaded(client.categories(includeEmpty))
            } catch (e: TtrssException) {
                Categories.Failed(e.reason)
            } catch (e: IOException) {
                Categories.Failed(FeedSync.ttrssUnreachable(e))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Categories.Failed("Couldn't load your tt-rss categories.")
            }
        }
    }

    /**
     * Takes unread articles from [category] only, or from all feeds when it's null. Articles
     * waiting from before go when a category is chosen: which category each came from isn't kept.
     */
    suspend fun chooseCategory(sourceId: Long, category: TtrssCategory?) = db.withTransaction {
        db.sources().setTtrssCategory(sourceId, category?.id, category?.title)
        if (category != null) db.articles().expireWaiting(sourceId)
    }

    /**
     * For a reader coming back to a big backlog: marks everything that reached tt-rss more than two
     * weeks ago read there, in the source's category if it has one. Null when done, else why not.
     *
     * Articles already waiting here aren't changed here: tt-rss dates this by when it received each
     * article, which isn't kept here, and matching by publication date instead would drop
     * backdated articles tt-rss still has unread. With read sync on, the next sync brings in what
     * it marked read, as for anything read there.
     */
    suspend fun startFresh(sourceId: Long): String? {
        val source = db.sources().byId(sourceId) ?: return "This source has been removed."
        val account = accounts.ready() ?: return FeedSync.SIGN_IN_AGAIN
        // A category id means nothing on another server, and "everything" would be someone else's.
        if (account.apiUrl != source.url) return FeedSync.SIGN_IN_AGAIN
        account.client(http).session { client ->
            try {
                val category = source.ttrssCategoryId
                if (category != null) client.markReadOlderThanTwoWeeks(category, isCategory = true) else client.markReadOlderThanTwoWeeks()
            } catch (e: CancellationException) {
                throw e
            } catch (e: TtrssException) {
                return e.reason
            } catch (e: IOException) {
                // The catch-up may still be running on the server after the app stops waiting.
                return if (FeedSync.tooSlow(e)) "tt-rss took too long to answer. It may still be working through it: check in tt-rss before trying again." else FeedSync.ttrssUnreachable(e)
            }
        }
        return null
    }

    /** A tt-rss login: its API address and username. Feed ids belong to it. */
    data class Login(val apiUrl: String, val user: String)

    /** What subscribing to a feed in tt-rss came to. */
    sealed interface Subscribed {
        /**
         * In tt-rss now, in [category] (null is Uncategorized). [feedId] is null when neither
         * tt-rss nor its feed list said it, so it can't be undone from here. [outsidePaper]: it's
         * outside the category the paper takes articles from.
         */
        data class Added(val feedId: Int?, val category: String?, val outsidePaper: Boolean = false, val login: Login? = null) : Subscribed
        /** [feed] is how it's listed here, or null if it isn't yet. */
        data class Already(val feed: PublicationEntity?) : Subscribed
        /** [couldntFetch]: tt-rss couldn't download or read a feed the phone just could. */
        data class Failed(val reason: String, val couldntFetch: Boolean = false) : Subscribed
    }

    /**
     * The account's feed at [feedUrl], as last listed, or null. A feed unsubscribed in tt-rss is
     * still stored here, unlisted, and doesn't count.
     */
    suspend fun feedAt(feedUrl: String): PublicationEntity? {
        val source = accountSource() ?: return null
        return db.sources().observePublicationsOf(source.id).first().firstOrNull { p ->
            p.feedUrl != null && sameFeed(p.feedUrl, feedUrl) && p.inAccount
        }
    }

    /**
     * Subscribes to [feedUrl] in tt-rss, in [category], then lists the account's feeds straight
     * away rather than at the next daily check, so the feed shows on Sources and its id is known
     * for Undo. tt-rss fetches the feed before it answers, so this can take half a minute; the
     * caller runs it where closing a screen doesn't cancel it.
     */
    suspend fun subscribe(feedUrl: String, category: TtrssCategory): Subscribed {
        val (account, source) = usableAccount() ?: return Subscribed.Failed(FeedSync.SIGN_IN_AGAIN)
        val login = Login(account.apiUrl, account.user)
        // Feeds already listed: on a server that doesn't return the new feed's id, the one to
        // undo is a new row, never a near-duplicate address the reader already had.
        val before = listedKeys(source.id)
        val (answer, id, listed) = account.client(http).session { client ->
            val answer = when (val asked = ask(client, feedUrl, category.id)) {
                is Asked.Answered -> asked.answer
                is Asked.Failed -> return asked.failed
            }
            // tt-rss has it now: nothing after this may report a failure.
            val id = when (answer) {
                is TtrssSubscription.Added -> answer.feedId
                is TtrssSubscription.AlreadySubscribed -> answer.feedId
                is TtrssSubscription.Refused -> null
            }
            val listed = try {
                // Not if another login signed in while tt-rss was answering: this client would list
                // the old account's feeds under the new one. Read again otherwise, since the subscribe
                // may have taken long enough for the daily list to run.
                if (accounts.login() == login.apiUrl to login.user) db.sources().byId(source.id)?.let { listTtrssFeeds(db, client, it, clock.instant()) }
                id?.let { db.sources().publication(source.id, it.toString()) }?.takeIf { it.inAccount }
                    ?: if (answer is TtrssSubscription.AlreadySubscribed) feedAt(feedUrl) else newFeedAt(source.id, feedUrl, before)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            Triple(answer, id, listed)
        }
        return if (answer is TtrssSubscription.AlreadySubscribed) {
            Subscribed.Already(listed)
        } else {
            Subscribed.Added(
                id ?: listed?.key?.toIntOrNull(),
                if (listed != null) listed.category else category.title.takeIf { category.id != 0 },
                outsidePaper = listed?.outsideCategory == true,
                login = login,
            )
        }
    }

    private sealed interface Asked {
        /** tt-rss subscribed to it, or has it already. */
        data class Answered(val answer: TtrssSubscription) : Asked
        /** [unreachable]: tt-rss didn't answer, rather than saying no. */
        data class Failed(val failed: Subscribed.Failed, val unreachable: Boolean = false) : Asked
    }

    /** Asks tt-rss to subscribe; a refusal or no answer at all comes back as [Asked.Failed], in words. */
    private suspend fun ask(client: TtrssClient, feedUrl: String, categoryId: Int): Asked {
        val answer = try {
            client.subscribeToFeed(feedUrl, categoryId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: TtrssException) {
            return Asked.Failed(Subscribed.Failed(e.reason))
        } catch (e: IOException) {
            // tt-rss may still add it after the app stops waiting.
            return Asked.Failed(
                Subscribed.Failed(
                    if (FeedSync.tooSlow(e)) "tt-rss took too long to answer. It may still add it: check in tt-rss before trying again." else FeedSync.ttrssUnreachable(e),
                ),
                unreachable = true,
            )
        } catch (e: Exception) {
            return Asked.Failed(Subscribed.Failed("Something went wrong asking tt-rss."))
        }
        if (answer is TtrssSubscription.Refused) return Asked.Failed(Subscribed.Failed(answer.reason, answer.couldntFetch))
        return Asked.Answered(answer)
    }

    /** The login saved, whether or not its password can be read. */
    suspend fun savedLogin(): Login? = accounts.login()?.let { (url, user) -> Login(url, user) }

    /** The login the account's source can be used with now, or null. */
    suspend fun login(): Login? = usableAccount()?.let { (account, _) -> Login(account.apiUrl, account.user) }

    /** The tt-rss account's source, if there is one. */
    private suspend fun accountSource(): SourceEntity? = db.sources().ofKind(SourceKind.TTRSS).firstOrNull()

    /** The account's feeds as last listed, by key: what a move compares with to find a new feed. */
    suspend fun listedKeys(): Set<String> = accountSource()?.let { listedKeys(it.id) }.orEmpty()

    /** What asking tt-rss to take a phone feed came to. */
    sealed interface MoveAnswer {
        /** In tt-rss now; [already] it was there before. [feedId] is null when tt-rss didn't say it. */
        data class In(val feedId: Int?, val already: Boolean) : MoveAnswer
        /**
         * [stopsBatch]: the rest of the move would fail the same way (tt-rss didn't answer, or the
         * login is gone or changed), so it's given up together rather than each after its own wait.
         */
        data class Failed(val reason: String, val stopsBatch: Boolean = false) : MoveAnswer
    }

    /**
     * Subscribes to [feedUrl] in [categoryId] for a move, only while [login] is still the one
     * signed in: a move started under one login mustn't put feeds into another's account. Unlike
     * [subscribe], the feeds aren't listed after each one; [listFor] does that once for the batch.
     */
    suspend fun subscribeForMove(feedUrl: String, categoryId: Int, login: Login): MoveAnswer {
        val (account, _) = usableAccount() ?: return MoveAnswer.Failed(FeedSync.SIGN_IN_AGAIN, stopsBatch = true)
        if (Login(account.apiUrl, account.user) != login) return MoveAnswer.Failed(SIGNED_IN_AGAIN, stopsBatch = true)
        return account.client(http).session { client ->
            when (val asked = ask(client, feedUrl, categoryId)) {
                is Asked.Failed -> MoveAnswer.Failed(asked.failed.reason, stopsBatch = asked.unreachable)
                is Asked.Answered -> when (val answer = asked.answer) {
                    is TtrssSubscription.Added -> MoveAnswer.In(answer.feedId, already = false)
                    is TtrssSubscription.AlreadySubscribed -> MoveAnswer.In(answer.feedId, already = true)
                    is TtrssSubscription.Refused -> MoveAnswer.Failed(answer.reason)
                }
            }
        }
    }

    /**
     * Lists the account's feeds again, if [login] is still the one signed in: otherwise the list
     * would be another account's, filed under this one. Returns whether it listed them.
     */
    suspend fun listFor(login: Login): Boolean {
        val (account, source) = usableAccount() ?: return false
        if (Login(account.apiUrl, account.user) != login) return false
        return account.client(http).session { client ->
            try {
                listTtrssFeeds(db, client, source, clock.instant())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false
            }
        }
    }

    /**
     * The feed a move put [feedUrl] in as, once listed: by the id tt-rss gave, else for a feed it
     * already had by address, else the feed new since [before] (see [newFeedAt]). Null when none
     * is sure: carrying settings onto a guess could give them to another feed.
     */
    suspend fun movedFeedAt(feedUrl: String, feedId: Int?, already: Boolean, before: Set<String>): PublicationEntity? {
        val source = accountSource() ?: return null
        feedId?.let { id -> return db.sources().publication(source.id, id.toString()) ?: PublicationEntity(source.id, id.toString()) }
        return if (already) feedAt(feedUrl) else newFeedAt(source.id, feedUrl, before)
    }

    /**
     * The feed a subscribe to [feedUrl] just added, from a server that didn't say its id: new
     * since [before], at that address exactly, or failing that the only new one at much the same
     * address. Anything less sure is no answer, since Undo would unsubscribe it.
     */
    private suspend fun newFeedAt(sourceId: Long, feedUrl: String, before: Set<String>): PublicationEntity? {
        val new = db.sources().observePublicationsOf(sourceId).first()
            .filter { it.inAccount && it.key !in before && it.feedUrl != null && sameFeed(it.feedUrl, feedUrl) }
        return new.firstOrNull { it.feedUrl == feedUrl } ?: new.singleOrNull()
    }

    private suspend fun listedKeys(sourceId: Long): Set<String> =
        db.sources().observePublicationsOf(sourceId).first().filter { it.inAccount }.map { it.key }.toSet()

    /**
     * Unsubscribes from the feed [feedId] of [login] in tt-rss, as Undo after [subscribe].
     * The feed is also left out here, and its waiting articles go, except starred ones: tt-rss
     * may have fetched it and a sync brought them in the seconds before Undo, and a sync still
     * running can add more after this, which the planner then skips. Returns an error to show
     * the reader, or null.
     */
    suspend fun unsubscribe(feedId: Int, login: Login?): String? {
        val (account, source) = usableAccount() ?: return FeedSync.SIGN_IN_AGAIN
        // Another login since: the id is someone else's feed, or none.
        if (login != null && login != Login(account.apiUrl, account.user)) return "You've signed in to tt-rss again since. Remove it in tt-rss itself."
        account.client(http).session { client ->
            try {
                try {
                    client.unsubscribeFeed(feedId)
                } catch (e: TtrssException.ApiError) {
                    // Both mean there's no such feed: it's already gone, as asked.
                    if (e.code != "E_OPERATION_FAILED" && e.code != "FEED_NOT_FOUND") throw e
                }
                val key = feedId.toString()
                db.withTransaction {
                    val publication = db.sources().publication(source.id, key) ?: PublicationEntity(source.id, key)
                    db.sources().savePublication(publication.copy(leftOut = true))
                    db.articles().expireWaitingFromFeed(source.id, key)
                }
                db.sources().byId(source.id)?.let { listTtrssFeeds(db, client, it, clock.instant()) }
                return null
            } catch (e: CancellationException) {
                throw e
            } catch (e: TtrssException) {
                return e.reason
            } catch (e: IOException) {
                return FeedSync.ttrssUnreachable(e)
            } catch (e: Exception) {
                return "Something went wrong taking it out."
            }
        }
    }

    /** The saved login and the account's source, when the login is for that source's server. */
    private suspend fun usableAccount(): Pair<TtrssAccount, SourceEntity>? {
        val source = accountSource() ?: return null
        val account = accounts.ready() ?: return null
        // Feed and category ids mean nothing on another server.
        return if (account.apiUrl == source.url) account to source else null
    }

    companion object {
        /** How long leaving waits for tt-rss's feed list before going by the last one. */
        val LIST_BEFORE_LEAVING: Duration = Duration.ofSeconds(20)

        /**
         * How soon after a refusal another one may be tt-rss's wait rather than the password.
         * tt-rss compares whole seconds, which makes its wait 4 to 5 seconds, never longer, and
         * a refusal comes back after tt-rss noted it, so 5 seconds from then can't miss one.
         */
        private val LOCKOUT: Duration = Duration.ofSeconds(5)

        const val REFUSED_SOON_AFTER = "tt-rss didn't accept that username and password. " +
            "After a wrong password it turns every sign-in away for a few seconds, so if this one is right, wait 5 seconds and try again."

        /** Another login signed in while a move was under way. */
        const val SIGNED_IN_AGAIN = "You signed in to tt-rss again while it was moving. Move it again to put it in this account."
    }

    /** Nothing in the app leaves a whole tt-rss account out, but an older version could pause one: this is the way back. */
    suspend fun resume(sourceId: Long) = sources.setLeftOut(sourceId, false)

    suspend fun setMarkRead(sourceId: Long, markRead: Boolean) = db.withTransaction {
        db.sources().setMarkReadOnServer(sourceId, markRead)
        db.articles().dropTellUnread(sourceId)
    }

    suspend fun setMarkExpiredRead(sourceId: Long, markRead: Boolean) = db.withTransaction {
        db.sources().setMarkExpiredRead(sourceId, markRead)
        if (markRead) db.articles().tellSkipsRead(sourceId)
    }

    /** From the next sync on: what's already recorded stays as it is. */
    suspend fun setReadThereIsSkipped(sourceId: Long, skipped: Boolean) = db.sources().setReadThereIsSkipped(sourceId, skipped)

    suspend fun setTakeStars(sourceId: Long, take: Boolean) = db.sources().setTakeTtrssStars(sourceId, take)

    /**
     * Brings the server in line with the edition: its tt-rss articles read once it's delivered,
     * unread again once it's marked as not sent. Decided when this runs rather than when it was
     * asked for, so a late retry can't undo a newer change. Returns false if it failed in a way
     * that may pass.
     */
    suspend fun syncRead(editionId: Long): Boolean = when (db.editions().byId(editionId)?.status) {
        EditionStatus.DELIVERED -> markRead(editionId)
        EditionStatus.READY, EditionStatus.FAILED -> markUnread(editionId)
        else -> true
    }

    /**
     * Brings the server in line with one article marked done on its own, with the copies of its
     * link that used up, or brought back, or skipped after it was reported read (see
     * [EditionRepository.toggleDone]). Only those, and only what the server hasn't been told or
     * is to be told anyway ([ArticleEntity.tellUnread]), so a read or unread made in tt-rss since
     * the last sync stays. Decided when this runs, like [syncRead].
     */
    suspend fun syncArticleRead(articleId: Long): Boolean {
        val article = db.articles().byId(articleId) ?: return true
        return when (article.state) {
            ArticleState.DELIVERED -> update(db.articles().ttrssSentWithLink(articleId).filter { !it.reportedRead }, read = true, "Sent articles weren't marked read in tt-rss.") { markRead(it) }
            ArticleState.NEW, ArticleState.IN_EDITION -> update(
                listOfNotNull(db.articles().ttrssArticle(articleId)?.takeIf { it.reportedRead || it.tellUnread }),
                read = false,
                "Articles from an edition that wasn't sent weren't marked unread in tt-rss.",
            ) { markUnread(it) }
            ArticleState.SKIPPED -> update(
                listOfNotNull(db.articles().ttrssArticle(articleId)?.takeIf { it.tellUnread && it.reportedRead && db.sources().byId(it.sourceId)?.markExpiredRead == false }),
                read = false,
                "A skipped article wasn't marked unread in tt-rss.",
            ) { markUnread(it) }
            else -> true
        }
    }

    /**
     * Marks the edition's tt-rss articles read on the server. Returns false if it failed in a
     * way that may pass (the server unreachable), after noting the problem on the source.
     */
    suspend fun markRead(editionId: Long): Boolean =
        update(db.articles().ttrssInEdition(editionId), read = true, "Sent articles weren't marked read in tt-rss.") { markRead(it) }

    /** Marks the tt-rss articles of an edition marked as not sent unread again, like [markRead]. */
    suspend fun markUnread(editionId: Long): Boolean =
        update(db.articles().ttrssUnsentInEdition(editionId), read = false, "Articles from an edition that wasn't sent weren't marked unread in tt-rss.") { markUnread(it) }

    private suspend fun update(articles: List<ArticleEntity>, read: Boolean, failed: String, call: suspend TtrssClient.(List<Long>) -> Unit): Boolean {
        if (articles.isEmpty()) return true
        val sourceIds = articles.map { it.sourceId }.distinct()
        // The store failing to read is tried again later; only no login at all asks to sign in.
        val stored = try {
            accounts.load()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return false
        }
        val account = (stored as? StoredAccount.Ready)?.account
        if (account == null) {
            sourceIds.forEach { db.sources().setServerNote(it, FeedSync.SIGN_IN_AGAIN) }
            return true
        }
        val ids = articles.mapNotNull { it.guid.removePrefix(FeedSync.TTRSS_GUID_PREFIX).toLongOrNull() }
        val (problem, retry) = account.client(http).session { client ->
            try {
                client.call(ids)
                // Only what tt-rss confirms: one it didn't take stays as the app last knew it, for the
                // next sync to put right.
                val confirmed = client.confirmed(articles.map { TtrssRef(it.guid, it.originId) }, read).toSet()
                articles.filter { it.guid in confirmed }.groupBy { it.sourceId }
                    .forEach { (sourceId, its) -> its.map { it.guid }.chunked(500).forEach { db.articles().setReportedRead(sourceId, it, read) } }
                sourceIds.forEach { db.sources().setServerNote(it, null) }
                return true
            } catch (e: CancellationException) {
                throw e
            } catch (e: TtrssException) {
                e.message to (e is TtrssException.HttpError)
            } catch (e: IOException) {
                FeedSync.ttrssUnreachable(e) to true
            }
        }
        sourceIds.forEach { db.sources().setServerNote(it, "$failed $problem") }
        return !retry
    }
}

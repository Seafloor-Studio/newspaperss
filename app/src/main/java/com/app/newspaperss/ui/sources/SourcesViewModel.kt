package com.app.newspaperss.ui.sources

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.app.newspaperss.core.feed.FeedFinder
import com.app.newspaperss.core.feed.FindResult
import com.app.newspaperss.core.feed.FoundFeed
import com.app.newspaperss.core.lists.CuratedList
import com.app.newspaperss.core.lists.CuratedLists
import com.app.newspaperss.data.PublicationEntity
import com.app.newspaperss.data.SourceEntity
import com.app.newspaperss.data.SourceKind
import com.app.newspaperss.data.SourceRepository
import android.content.ContentResolver
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import java.time.Instant
import com.app.newspaperss.data.TtrssRepository
import com.app.newspaperss.data.TtrssSubscriptions
import com.app.newspaperss.core.ttrss.TtrssCategory
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import java.io.IOException
import com.app.newspaperss.data.FeedChoice
import com.app.newspaperss.data.FeedMoves
import com.app.newspaperss.core.plural
import com.app.newspaperss.data.sortTitle
import com.app.newspaperss.settings.FeedsFrom
import com.app.newspaperss.settings.SettingsStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** A row in Sources: the source, its newest article, and its own publication (its settings, and what the full-text check found). */
data class SourceRow(
    val source: SourceEntity,
    val lastNew: Instant?,
    val text: PublicationEntity? = null,
)

/**
 * The tt-rss part of Sources in the server setup.
 *
 * @property account the tt-rss account's source; null while there's none to show (signed out).
 * @property categories the feeds in the paper, under the server's categories.
 * @property leftOut how many of the account's feeds the reader left out.
 * @property leftOutFeeds those feeds, A to Z.
 * @property outside the account's feeds in categories the paper doesn't take from, by category.
 */
data class ServerSources(
    val account: SourceEntity?,
    val categories: List<FeedCategory> = emptyList(),
    val leftOut: Int = 0,
    val leftOutFeeds: List<FeedChoice> = emptyList(),
    val outside: List<FeedCategory> = emptyList(),
    /** The paper's feeds tt-rss's own fetcher fails on, by name, A to Z. */
    val cantFetch: List<String> = emptyList(),
) {
    /**
     * A category was chosen and its feeds haven't been listed yet. Until they are, the feeds
     * known are from before, and many aren't in the new category: none are shown but the
     * left-out ones.
     */
    val waitingForList get() = account?.ttrssCategoryId != null && account.feedsListedAt == null
}

/**
 * Sources as shown: [rows] on this phone, and [server] in the server setup (null in the phone
 * setup). [phoneFeeds] is what the server setup's banner says about feeds still on the phone.
 */
data class SourcesList(val rows: List<SourceRow>, val server: ServerSources?, val needsSignIn: Boolean, val phoneFeeds: PhoneFeeds? = null) {
    /** The phone's sources that go in the paper: what Sources lists. */
    val inPaper get() = rows.filter { !it.source.paused }

    /** The phone's sources left out of the paper, A to Z: on the Left out page with the account's. */
    val leftOutRows get() = rows.filter { it.source.paused }.sortedBy { sortTitle(it.source.title) }

    /** Everything left out, from the phone and the account. */
    val leftOut get() = leftOutRows.size + (server?.leftOut ?: 0)
}

/** A server category and its feeds, A to Z; [name] null is Uncategorized. */
data class FeedCategory(val name: String?, val feeds: List<FeedChoice>)

const val UNCATEGORIZED = "Uncategorized"

internal fun outsideFeed(p: PublicationEntity) = FeedChoice(p.key, p.title ?: p.key, inPaper = false, p)

/**
 * Feeds under their categories, A to Z with Uncategorized last. A feed with no category, or
 * tt-rss's own "Uncategorized" (category 0), goes there: Google Reader servers can give none at all.
 */
internal fun byCategory(feeds: List<FeedChoice>): List<FeedCategory> =
    feeds.groupBy { f -> f.publication?.category?.trim()?.takeIf { it.isNotEmpty() && it != UNCATEGORIZED } }
        .map { (name, fs) -> FeedCategory(name, fs.sortedBy { sortTitle(it.title) }) }
        .sortedWith(compareBy<FeedCategory> { it.name == null }.thenBy { it.name?.lowercase() })

/**
 * The categories to subscribe a feed into: A to Z, then Uncategorized, always there and under
 * the app's own name, as Sources shows it, whatever language the server speaks.
 */
internal fun pickerCategories(categories: List<TtrssCategory>): List<TtrssCategory> =
    categories.filter { it.id != UNCATEGORIZED_ID && it.title.isNotBlank() }.sortedBy { it.title.lowercase() } +
        TtrssCategory(UNCATEGORIZED_ID, UNCATEGORIZED)

/** Why a feed already in tt-rss isn't in the paper, if it isn't. */
internal fun alreadyNote(s: AddState.AlreadyIn): String? = when {
    s.leftOut -> "You left it out of your paper. It's under Left out on Sources."
    s.outsidePaper -> "It's outside the category your paper takes articles from."
    else -> null
}

/** A feed already in tt-rss, said in one line. */
internal fun alreadyLine(s: AddState.AlreadyIn): String =
    listOfNotNull("${s.title} is already in your tt-rss, in ${s.category ?: UNCATEGORIZED}.", alreadyNote(s)).joinToString(" ")

/**
 * The Add dialog. Each state with a `page` can save that page to the reading list instead: an
 * article the reader typed, not a site's front page.
 */
sealed interface AddState {
    data object Closed : AddState
    /** @property page a page with no feed, which can be saved to the reading list instead. */
    data class Editing(val input: String = "", val error: String? = null, val page: String? = null) : AddState
    data class Searching(val input: String) : AddState
    data class Choosing(val input: String, val feeds: List<FoundFeed>, val page: String? = null) : AddState

    /**
     * The server setup: [feed] found, to subscribe to in tt-rss in the category [chosen].
     * [categories] is null while loading; [error] says why only Uncategorized is offered.
     */
    data class Subscribing(
        val feed: FoundFeed,
        val page: String?,
        val categories: List<TtrssCategory>? = null,
        val chosen: Int = UNCATEGORIZED_ID,
        val error: String? = null,
        /** The category list is open in place of the step. Here, not in the screen, so it goes with the step. */
        val picking: Boolean = false,
    ) : AddState

    /** Waiting for tt-rss's answer, which can take half a minute; closing the dialog doesn't stop it. */
    data class Asking(val request: TtrssSubscriptions.Request) : AddState

    /** Already in the account: [category] null is Uncategorized. */
    data class AlreadyIn(val title: String, val category: String?, val leftOut: Boolean = false, val outsidePaper: Boolean = false) : AddState

    /** The server setup, a site with no feed for tt-rss to follow: [list] a curated list the app can read from it instead. */
    data class NoFeed(val site: String, val page: String?, val list: CuratedList?) : AddState

    /** tt-rss didn't subscribe, [reason] in words. [couldntFetch]: it couldn't download or read the feed the phone found. */
    data class Refused(val reason: String, val couldntFetch: Boolean, val page: String?) : AddState
}

/**
 * A line for the snackbar; with [undo], an Undo that unsubscribes the feed just added in tt-rss.
 */
data class Notice(val id: Long, val text: String, val undo: Undone? = null) {
    data class Undone(val request: TtrssSubscriptions.Request, val feedId: Int, val login: TtrssRepository.Login?)
}

/** tt-rss's category for feeds in none. */
const val UNCATEGORIZED_ID = 0

/**
 * @param ttrss with [settings], says when the server setup has no working account.
 * @param subscriptions with [ttrss], adds sites to tt-rss in the server setup.
 * @param moves with [ttrss] and [settings], moves phone feeds into tt-rss in the server setup.
 */
class SourcesViewModel(
    private val repository: SourceRepository,
    private val finder: FeedFinder,
    private val ttrss: TtrssRepository? = null,
    /** Saves a page to the reading list; null where that isn't offered. */
    private val saveToReadingList: (suspend (url: String) -> Boolean)? = null,
    private val settings: SettingsStore? = null,
    private val subscriptions: TtrssSubscriptions? = null,
    moves: FeedMoves? = null,
    /** Keeps the address typed into Add a site if Android ends the app in the background. */
    private val saved: SavedStateHandle = SavedStateHandle(),
    private val onSourcesChanged: () -> Unit,
) : ViewModel() {
    /** Moving phone feeds into tt-rss; null where that isn't offered. */
    val mover: PhoneFeedMover? =
        if (moves != null && ttrss != null && settings != null) PhoneFeedMover(moves, ttrss, settings, repository, viewModelScope) else null

    /**
     * The sources on this phone, in the reader's order, as the edition takes them. A tt-rss
     * account is never among them: in the server setup it has its own part of the screen. Nor
     * is a feed moved to tt-rss and kept only for its stars.
     */
    private val phoneRows: Flow<List<SourceRow>> =
        combine(repository.observe(), repository.observeActivity(), repository.observeOwnPublications(), moves?.state ?: flowOf(FeedMoves.State())) { sources, activity, texts, moving ->
            val bySource = activity.associate { it.sourceId to it.lastNew }
            // A feed being moved is paused a moment before it's noted as moved: not left out, so not shown as it.
            val carrying = moving.subscribed.map { it.sourceId }.toSet()
            sources.filter { it.kind != SourceKind.READING_LIST && it.kind != SourceKind.TTRSS && !moving.hides(it) && !(it.paused && it.id in carrying) }.map { s -> SourceRow(s, bySource[s.id], texts[s.id]) }
        }

    /** The server setup, with its account's id if there is one. */
    private data class ServerSetup(val accountId: Long?)

    /**
     * The tt-rss part of Sources in the server setup; null in the phone setup, where nothing of
     * tt-rss shows even if an account was somehow left behind.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val serverPart: Flow<ServerSources?> =
        (if (settings == null) flowOf(null) else combine(settings.settings, repository.observe()) { s, sources ->
            val account = sources.firstOrNull { it.kind == SourceKind.TTRSS }
            if (s.feedsFrom(hasServer = account != null) == FeedsFrom.SERVER) ServerSetup(account?.id) else null
        }).distinctUntilChanged().flatMapLatest { setup ->
            val id = setup?.accountId
            when {
                setup == null -> flowOf(null)
                id == null -> flowOf(ServerSources(null))
                else -> combine(repository.observe(id), repository.observeFeeds(id), repository.observeOutsideCategory(id)) { source, feeds, outside ->
                    // Left out still counts: its list is how a feed left out comes back.
                    val leftOut = feeds.filter { !it.inPaper }.sortedBy { sortTitle(it.title) }
                    if (ServerSources(source).waitingForList) return@combine ServerSources(source, leftOut = leftOut.size, leftOutFeeds = leftOut)
                    ServerSources(
                        source,
                        byCategory(feeds.filter { it.inPaper }),
                        leftOut = leftOut.size,
                        leftOutFeeds = leftOut,
                        outside = byCategory(outside.map(::outsideFeed)),
                        cantFetch = feeds.filter { it.inPaper && it.publication?.serverError != null }.map { it.title }.sortedBy(::sortTitle),
                    )
                }
            }
        }

    /**
     * The tt-rss categories folded on Sources, by name ("" for Uncategorized), kept across
     * restarts. Null until read, so the list doesn't draw them open and then fold them.
     */
    val folded: StateFlow<Set<String>?> = (settings?.settings?.map { it.foldedCategories } ?: flowOf(emptySet()))
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun toggleCategory(name: String) {
        val store = settings ?: return
        viewModelScope.launch {
            store.update { s -> s.copy(foldedCategories = if (name in s.foldedCategories) s.foldedCategories - name else s.foldedCategories + name) }
        }
    }

    /** The curated lists not added yet, offered in the add dialog. */
    val curatedLists: StateFlow<List<CuratedList>> = repository.observe().map { sources ->
        val added = sources.map { it.url }.toSet()
        CuratedLists.all.filter { CuratedLists.sourceUrl(it) !in added }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    // Back where it was typed, after Android ended the app: a search under way, or a step
    // after it, comes back as the address to search again.
    private val _add = MutableStateFlow<AddState>(saved.get<String>(ADD_INPUT)?.let { AddState.Editing(it) } ?: AddState.Closed)
    val add: StateFlow<AddState> = _add.asStateFlow()

    /**
     * Sites go to tt-rss rather than this phone: the server setup. Read from the settings rather
     * than [screen], which may not have loaded when Add is tapped: a site would land on the phone.
     */
    private suspend fun toServer(): Boolean {
        if (settings == null || ttrss == null || subscriptions == null) return false
        val hasServer = repository.observe().first().any { it.kind == SourceKind.TTRSS }
        return settings.current().feedsFrom(hasServer) == FeedsFrom.SERVER
    }

    fun openAdd() { _add.value = AddState.Editing() }
    private var search: Job? = null

    fun closeAdd() {
        search?.cancel()
        _add.value = AddState.Closed
    }
    fun editInput(text: String) { _add.value = AddState.Editing(text) }

    fun find() {
        val input = (add.value as? AddState.Editing)?.input ?: return
        _add.value = AddState.Searching(input)
        search = viewModelScope.launch {
            val server = toServer()
            when (val result = finder.find(input)) {
                is FindResult.NotFound -> {
                    val page = result.page?.takeIf { saveToReadingList != null }
                    val list = if (server) curatedListAt(input) else null
                    _add.value = if (server && (page != null || list != null)) AddState.NoFeed(SourceRepository.hostOf(input), page, list) else AddState.Editing(input, result.reason, page)
                }
                is FindResult.Found -> {
                    val page = result.page?.takeIf { saveToReadingList != null }
                    when {
                        result.feeds.size > 1 -> _add.value = AddState.Choosing(input, result.feeds, page)
                        server -> toSubscribe(result.feeds.single(), page)
                        else -> {
                            subscribe(result.feeds.single())
                            _add.value = AddState.Closed
                        }
                    }
                }
            }
        }
    }

    /** A curated list the app can read whose site is [input], not added yet. */
    private fun curatedListAt(input: String): CuratedList? {
        val host = SourceRepository.hostOf(input).lowercase()
        return curatedLists.value.firstOrNull { SourceRepository.hostOf(it.pageUrl).lowercase() == host }
    }

    /**
     * Unless tt-rss already has it, offers to subscribe to [feed] there, in the category last
     * used, else the one the paper takes articles from, else Uncategorized.
     */
    private suspend fun toSubscribe(feed: FoundFeed, page: String?) {
        val ttrss = ttrss ?: return
        ttrss.feedAt(feed.url)?.let { known ->
            _add.value = AddState.AlreadyIn(known.title ?: feed.title ?: SourceRepository.hostOf(feed.url), known.category, known.leftOut, known.outsideCategory)
            return
        }
        _add.value = AddState.Subscribing(feed, page)
        val loaded = ttrss.categories(includeEmpty = true)
        val categories = pickerCategories((loaded as? TtrssRepository.Categories.Loaded)?.categories.orEmpty())
        val ids = categories.map { it.id }.toSet()
        val chosen = listOfNotNull(settings?.current()?.lastCategoryId, screen.value?.server?.account?.ttrssCategoryId).firstOrNull { it in ids } ?: UNCATEGORIZED_ID
        _add.value = AddState.Subscribing(feed, page, categories, chosen, (loaded as? TtrssRepository.Categories.Failed)?.message, picking = (add.value as? AddState.Subscribing)?.picking == true)
    }

    /** Opens or closes the category list of the Subscribe step. */
    fun pickCategory(open: Boolean) {
        val s = add.value as? AddState.Subscribing ?: return
        _add.value = s.copy(picking = open)
    }

    fun chooseCategory(id: Int) {
        val s = add.value as? AddState.Subscribing ?: return
        if (s.categories?.any { it.id == id } == true) _add.value = s.copy(chosen = id)
    }

    /** Asks tt-rss to subscribe, once: the dialog moves on to Asking, so a second tap finds nothing to do. */
    fun subscribeInTtrss() {
        val s = add.value as? AddState.Subscribing ?: return
        val category = s.categories?.firstOrNull { it.id == s.chosen } ?: return
        val subscriptions = subscriptions ?: return
        val request = TtrssSubscriptions.Request(s.feed.url, s.feed.title, category, s.page)
        _add.value = AddState.Asking(request)
        // False while tt-rss is being asked about it already, from a dialog closed earlier or its
        // Undo: that answer comes here too (see take).
        subscriptions.subscribe(request)
        viewModelScope.launch { settings?.update { it.copy(lastCategoryId = category.id) } }
    }

    /** Outcomes from tt-rss that haven't been shown; [take] shows one. */
    val subscribeResults: StateFlow<List<TtrssSubscriptions.Result>> = subscriptions?.results ?: MutableStateFlow(emptyList())

    private val _notices = MutableStateFlow<List<Notice>>(emptyList())
    /** Snackbar lines waiting to be shown, oldest first; the screen calls [noticeShown] after each. */
    val notices: StateFlow<List<Notice>> = _notices.asStateFlow()
    private var nextNotice = 0L

    fun noticeShown(notice: Notice) { _notices.value -= notice }

    private fun notify(text: String, undo: Notice.Undone? = null) { _notices.value += Notice(nextNotice++, text, undo) }

    /**
     * Shows what tt-rss answered: in the dialog if it's still open on that feed, else as a
     * snackbar line. A feed added says so in the snackbar either way, with Undo.
     */
    fun take(result: TtrssSubscriptions.Result) {
        subscriptions?.shown(result.id)
        when (val outcome = result.outcome) {
            is TtrssSubscriptions.Outcome.Subscribed -> {
                val request = outcome.request
                val open = (add.value as? AddState.Asking)?.request?.feedUrl == request.feedUrl
                val title = request.title ?: SourceRepository.hostOf(request.feedUrl)
                when (val answer = outcome.answer) {
                    is TtrssRepository.Subscribed.Added -> {
                        if (open) _add.value = AddState.Closed
                        val outside = screen.value?.server?.account?.ttrssCategoryTitle?.takeIf { answer.outsidePaper }
                        notify(
                            "Added to your tt-rss, in ${answer.category ?: UNCATEGORIZED}." + outside?.let { " Your paper takes articles from $it only." }.orEmpty(),
                            answer.feedId?.let { Notice.Undone(request, it, answer.login) },
                        )
                    }
                    is TtrssRepository.Subscribed.Already -> {
                        val feed = answer.feed
                        val known = AddState.AlreadyIn(feed?.title ?: title, feed?.category, feed?.leftOut == true, feed?.outsideCategory == true)
                        if (open) _add.value = known else notify(alreadyLine(known))
                    }
                    is TtrssRepository.Subscribed.Failed ->
                        if (open) _add.value = AddState.Refused(answer.reason, answer.couldntFetch, request.page)
                        else notify("tt-rss didn't add $title. ${answer.reason}")
                }
            }
            is TtrssSubscriptions.Outcome.Unsubscribed -> {
                val title = outcome.request.title ?: SourceRepository.hostOf(outcome.request.feedUrl)
                // Added again while its Undo was running: that request couldn't start.
                val asking = add.value as? AddState.Asking
                if (asking?.request?.feedUrl == outcome.request.feedUrl) {
                    _add.value = AddState.Refused("It was being taken out of your tt-rss just then. Add it again now if you want it.", false, asking.request.page)
                }
                notify(outcome.error?.let { "Couldn't take $title out of your tt-rss. $it" } ?: "Took $title out of your tt-rss.")
            }
        }
    }

    /** Undo for a feed just added: unsubscribes it in tt-rss. */
    fun undo(undone: Notice.Undone) {
        subscriptions?.unsubscribe(undone.request, undone.feedId, undone.login)
    }

    /** A site with no feed, or one tt-rss can't follow: its page goes to the reading list instead, so the reader isn't left at a dead end. */
    fun saveInstead() {
        val page = when (val s = add.value) {
            is AddState.Editing -> s.page
            is AddState.NoFeed -> s.page
            is AddState.Refused -> s.page
            else -> null
        } ?: return
        val save = saveToReadingList ?: return
        _add.value = AddState.Closed
        viewModelScope.launch {
            _message.value = if (save(page)) "Saved to your reading list" else "It's already in your reading list"
        }
    }

    fun choose(feed: FoundFeed) {
        val choosing = add.value as? AddState.Choosing ?: return
        search = viewModelScope.launch {
            if (toServer()) {
                toSubscribe(feed, choosing.page)
            } else {
                subscribe(feed)
                _add.value = AddState.Closed
            }
        }
    }

    fun addList(list: CuratedList) {
        viewModelScope.launch {
            repository.addList(list)
            _add.value = AddState.Closed
            onSourcesChanged()
        }
    }

    /**
     * The server setup without a working account to take articles from: never signed in,
     * signed out, or its password unreadable. Sources says so at the top.
     */
    private val signInNeeded: Flow<Boolean> =
        (if (settings == null || ttrss == null) flowOf(false) else combine(settings.settings, ttrss.observeStatus()) { s, status ->
            s.feedsFrom(hasServer = status.source != null) == FeedsFrom.SERVER && !status.signedIn
        })

    /**
     * Everything the list shows, null until all of it has loaded. One value rather than three:
     * a part arriving late (the account row, the sign-in banner) would land above rows already
     * shown, and the list keeps its first visible row in place, so it would open scrolled past it.
     */
    val screen: StateFlow<SourcesList?> = combine(phoneRows, serverPart, signInNeeded, mover?.status ?: flowOf(null)) { rows, server, signIn, phoneFeeds ->
        // Only with an account to move them to; a move under way shows whatever happens to the account.
        val shown = phoneFeeds?.takeIf { server != null && (!signIn || it is PhoneFeeds.Moving) }
        SourcesList(rows, server, signIn, shown)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    init {
        viewModelScope.launch {
            _add.collect { state ->
                when (state) {
                    is AddState.Editing -> saved[ADD_INPUT] = state.input
                    is AddState.Searching -> saved[ADD_INPUT] = state.input
                    is AddState.Choosing -> saved[ADD_INPUT] = state.input
                    // The later steps hold a found feed, not what was typed; their dialog closing
                    // is the end of it.
                    AddState.Closed -> saved.remove<String>(ADD_INPUT)
                    else -> {}
                }
            }
        }
        // Said once, whichever screen started the move.
        mover?.let { m ->
            viewModelScope.launch {
                m.movedAll.collect { moved ->
                    if (moved > 0) notify("Moved ${plural(moved, "feed")} to your tt-rss")
                    m.resultShown()
                }
            }
        }
    }

    fun refresh() = onSourcesChanged()

    private val _message = MutableStateFlow<String?>(null)
    /** A one-line result to show the reader, e.g. after an import. */
    val message: StateFlow<String?> = _message.asStateFlow()

    fun dismissMessage() { _message.value = null }

    // Files come from the system picker, often a cloud provider: reads and writes can be slow or fail.
    fun importOpml(resolver: ContentResolver, uri: Uri) {
        viewModelScope.launch {
            _message.value = try {
                val text = withContext(Dispatchers.IO) {
                    resolver.openInputStream(uri)?.use { it.bufferedReader().readText() } ?: throw IOException("empty")
                }
                val (inFile, added) = repository.importOpml(text)
                if (added > 0) onSourcesChanged()
                if (inFile == 0) OPML_EMPTY else opmlAdded(inFile, added)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                OPML_UNREADABLE
            }
        }
    }

    fun exportOpml(resolver: ContentResolver, uri: Uri) {
        viewModelScope.launch {
            _message.value = try {
                val text = repository.exportOpml()
                withContext(Dispatchers.IO) {
                    resolver.openOutputStream(uri, "wt")?.use { it.write(text.toByteArray()) } ?: throw IOException("no stream")
                }
                "Your sites are saved."
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                "Couldn't save the file."
            }
        }
    }

    private suspend fun subscribe(feed: FoundFeed) {
        repository.addFeed(feed.url, feed.title)
        onSourcesChanged()
    }
}

private const val ADD_INPUT = "sources.addInput"

internal const val OPML_EMPTY = "No sites in that file. Is it an OPML export from another reader?"
internal const val OPML_UNREADABLE = "Couldn't read that file. Is it an OPML export from another reader?"

/** What an OPML import did, of the [inFile] sites it held (at least one): said the same in Sources and in onboarding. */
internal fun opmlAdded(inFile: Int, added: Int): String = when {
    added == 0 -> "All the sites in that file are added already."
    added < inFile -> "Added ${plural(added, "site")}. " +
        (if (inFile - added == 1) "The other one was added already." else "The other ${inFile - added} were added already.")
    else -> "Added ${plural(added, "site")}."
}

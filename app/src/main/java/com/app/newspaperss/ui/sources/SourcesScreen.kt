package com.app.newspaperss.ui.sources

import com.app.newspaperss.data.FeedSync
import java.time.Duration
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.app.newspaperss.ui.components.showWhileStarted
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.background
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.MoreVert
import com.app.newspaperss.core.plural
import androidx.compose.material.icons.filled.Refresh
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Surface
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.OutlinedButton
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.LaunchedEffect
import com.app.newspaperss.ui.components.LocalClock
import kotlinx.coroutines.flow.first
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import android.text.format.DateFormat
import java.time.format.DateTimeFormatter
import java.util.Locale
import com.app.newspaperss.data.FeedChoice
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import com.app.newspaperss.data.SourceRepository
import com.app.newspaperss.core.extract.ContentMode
import com.app.newspaperss.core.extract.FullTextEvidence
import com.app.newspaperss.core.lists.CuratedList
import com.app.newspaperss.data.PublicationEntity
import com.app.newspaperss.data.SourceEntity
import com.app.newspaperss.data.SourceKind
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.RadioButton
import androidx.compose.ui.semantics.Role

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SourcesScreen(
    viewModel: SourcesViewModel,
    onOpenReadingList: () -> Unit = {},
    onOpenSource: (Long) -> Unit = {},
    onOpenFeed: (sourceId: Long, key: String) -> Unit = { _, _ -> },
    onOpenLeftOut: () -> Unit = {},
    onOpenNotInPaper: (sourceId: Long) -> Unit = {},
    /** Opens Settings › Where your feeds live: the tt-rss account, and signing in to it. */
    onOpenAccount: () -> Unit = {},
) {
    val screen by viewModel.screen.collectAsStateWithLifecycle()
    val add by viewModel.add.collectAsStateWithLifecycle()
    val message by viewModel.message.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val context = LocalContext.current
    var menu by remember { mutableStateOf(false) }
    val importFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.importOpml(context.contentResolver, uri)
    }
    val exportFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/x-opml")) { uri ->
        if (uri != null) viewModel.exportOpml(context.contentResolver, uri)
    }
    LaunchedEffect(message) {
        message?.let {
            snackbar.showWhileStarted(lifecycle, it)
            viewModel.dismissMessage()
        }
    }
    // tt-rss's answers, which can arrive after the dialog that asked has closed.
    val results by viewModel.subscribeResults.collectAsStateWithLifecycle()
    LaunchedEffect(results) { results.firstOrNull()?.let(viewModel::take) }
    LaunchedEffect(Unit) {
        viewModel.notices.collect { waiting ->
            val notice = waiting.firstOrNull() ?: return@collect
            // A snackbar under an open dialog can't be reached, and its Undo would time out unseen.
            viewModel.add.first { it == AddState.Closed }
            val undo = notice.undo
            val answer = snackbar.showWhileStarted(lifecycle, notice.text, actionLabel = undo?.let { "Undo" }, duration = SnackbarDuration.Long)
            if (answer == SnackbarResult.ActionPerformed && undo != null) viewModel.undo(undo)
            viewModel.noticeShown(notice)
        }
    }
    val server = screen?.server != null
    val locale = LocalConfiguration.current.locales[0]
    val is24Hour = DateFormat.is24HourFormat(context)
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Sources") },
                actions = {
                    IconButton(onClick = viewModel::refresh) { Icon(Icons.Default.Refresh, contentDescription = "Check for new articles") }
                    Box {
                        IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, contentDescription = "More options") }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            // With a server, feeds are added in tt-rss, so a file's are imported there
                            // (Preferences › Feeds); exporting still helps without its web page to hand.
                            if (server) {
                                DropdownMenuItem(text = { Text("Where your feeds live") }, onClick = { menu = false; onOpenAccount() })
                            } else {
                                DropdownMenuItem(
                                    text = { Text("Import from another reader (OPML)") },
                                    onClick = { menu = false; importFile.launch(arrayOf("*/*")) },
                                )
                            }
                            DropdownMenuItem(
                                text = { Text("Export your sites (OPML)") },
                                onClick = { menu = false; exportFile.launch("NewspapeRSS-sources.opml") },
                            )
                        }
                    }
                },
            )
        },
        floatingActionButton = {
            val addLabel = if (server) "Add a site" else "Add a source"
            ExtendedFloatingActionButton(
                onClick = viewModel::openAdd,
                // This FAB hides its text from accessibility and announces the icon's description instead.
                icon = { Icon(Icons.Default.Add, contentDescription = addLabel) },
                text = { Text(addLabel) },
                // Filled like the app's other main buttons: the default pale container turns
                // almost white on e-ink.
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        val shown = screen
        val list = shown?.rows
        val srv = shown?.server
        when {
            list == null -> Box(Modifier.fillMaxSize().padding(padding))
            srv == null && list.isEmpty() -> Column(Modifier.padding(padding)) {
                ReadingListRow(onOpenReadingList)
                EmptySources(Modifier)
            }
            // Nothing folds or moves, and every key is unique and stable: on e-ink a list that
            // shifts is redrawn whole, and two equal keys crash the list.
            else -> Column(Modifier.padding(padding)) {
                // With a server, the account itself only shows when something needs doing: its
                // settings are in Settings, and nearly everything listed comes from it. Above the
                // list rather than in it: the list keeps its first row in place, so a banner
                // appearing later as its first item would land out of sight.
                val account = srv?.account
                val clock = LocalClock.current
                // At most a third of the screen, scrolling within it, so with large text the list keeps room.
                val bannerMax = (LocalConfiguration.current.screenHeightDp / 3).dp
                Column(Modifier.heightIn(max = bannerMax).verticalScroll(rememberScrollState())) {
                    if (srv != null && shown.needsSignIn) SignInBanner(onOpenAccount)
                    else account?.let { accountProblem(it, locale, is24Hour, clock.instant(), clock.zone) }?.let { AccountProblemBanner(it, onOpenAccount) }
                        // The account itself is fine but some of its feeds aren't: named here, as their
                        // rows can be under folded categories, and each is fixed in tt-rss.
                        ?: srv?.cantFetch?.let(::cantFetchLine)?.let { AccountProblemBanner(it, onOpen = null, announce = false) }
                }
                SourceList(shown, viewModel, onOpenReadingList, onOpenSource, onOpenFeed, onOpenLeftOut, onOpenNotInPaper)
            }
        }
    }
    val curatedLists by viewModel.curatedLists.collectAsStateWithLifecycle()
    AddSourceDialog(add, curatedLists, viewModel, server)
    viewModel.mover?.let { mover ->
        val sheet by mover.sheet.collectAsStateWithLifecycle()
        sheet?.let { MoveSheetDialog(it, mover) }
    }
}

// Every group heading is pinned, not just the categories': a pinned heading stays until the
// next one pushes it off, so the last category's would otherwise sit over the groups after it.
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SourceList(
    shown: SourcesList,
    viewModel: SourcesViewModel,
    onOpenReadingList: () -> Unit,
    onOpenSource: (Long) -> Unit,
    onOpenFeed: (sourceId: Long, key: String) -> Unit,
    onOpenLeftOut: () -> Unit,
    onOpenNotInPaper: (sourceId: Long) -> Unit,
) {
    val list = shown.inPaper
    val srv = shown.server
    val account = srv?.account
    val folded = viewModel.folded.collectAsStateWithLifecycle().value ?: return
    LazyColumn(contentPadding = PaddingValues(bottom = 96.dp)) {
        item(key = "reading-list") {
            ReadingListRow(onOpenReadingList)
            GroupEnd()
        }
        if (srv == null) {
            itemsIndexed(list, key = { _, it -> "source/${it.source.id}" }) { i, row ->
                if (i > 0) RowDivider()
                SourceItem(row, onOpen = { onOpenSource(row.source.id) })
                if (i == list.lastIndex) GroupEnd()
            }
            outsidePaper(shown, onOpenLeftOut, onOpenNotInPaper)
            return@LazyColumn
        }
        val (feeds, lists) = list.partition { it.source.kind == SourceKind.FEED }
        // Above the server's feeds, since they ask for something: moving into tt-rss.
        val mover = viewModel.mover
        val moving = shown.phoneFeeds?.takeIf { mover != null }
        if (feeds.isNotEmpty() || moving != null) {
            stickyHeader(key = "on-phone") { SectionHeading("Still on this phone") }
            if (mover != null && moving != null) {
                item(key = "phone-feeds") { PhoneFeedsBanner(moving, onMove = { mover.open() }, onMoveOthers = mover::open) }
            }
            itemsIndexed(feeds, key = { _, it -> "source/${it.source.id}" }) { i, row ->
                if (i > 0) RowDivider()
                SourceItem(row, onOpen = { onOpenSource(row.source.id) })
                if (i == feeds.lastIndex) GroupEnd()
            }
        }
        if (account != null) serverCategories(account.id, srv, folded, viewModel::toggleCategory, onOpenFeed)
        if (lists.isNotEmpty()) {
            stickyHeader(key = "lists") { SectionHeading("Curated lists") }
            itemsIndexed(lists, key = { _, it -> "source/${it.source.id}" }) { i, row ->
                if (i > 0) RowDivider()
                SourceItem(row, onOpen = { onOpenSource(row.source.id) })
                if (i == lists.lastIndex) GroupEnd()
            }
        }
        outsidePaper(shown, onOpenLeftOut, onOpenNotInPaper)
    }
}

/** The server setup with no working account: nothing comes from tt-rss until the reader signs in. */
@Composable
private fun SignInBanner(onSignIn: () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Column(Modifier.padding(16.dp)) {
            Text("Sign in to your tt-rss", style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
            Text(
                "Your sites come from your tt-rss, and NewspapeRSS isn't signed in to it. Until it is, your paper has only what's on this phone.",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(top = 4.dp, bottom = 8.dp),
            )
            Button(onClick = onSignIn) { Text("Sign in") }
        }
    }
}

@Composable
private fun ReadingListRow(onClick: () -> Unit) {
    ListItem(
        headlineContent = { Text("Your reading list") },
        supportingContent = { Text("Links you share to NewspapeRSS from any app") },
        leadingContent = { Icon(Icons.Default.BookmarkBorder, contentDescription = null) },
        modifier = Modifier.clickable(onClickLabel = "Open reading list", onClick = onClick),
    )
}

@Composable
private fun EmptySources(modifier: Modifier) {
    Column(
        modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("No sources yet", style = MaterialTheme.typography.headlineSmall)
        Text(
            "Add a website you like to read. Paste its address and NewspapeRSS does the rest.",
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
}

/** The problem with the tt-rss account, and the way to Settings, where it's put right. */
@Composable
private fun AccountProblemBanner(problem: String, onOpen: (() -> Unit)?, announce: Boolean = true) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Column(Modifier.padding(16.dp)) {
            // A heading, so TalkBack can jump to it, and announced when it appears while Sources is open.
            // Announced when the account fails; a standing list of feeds, which changes as they do, isn't.
            Text(problem, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.semantics { heading(); if (announce) liveRegion = LiveRegionMode.Polite })
            if (onOpen != null) {
                OutlinedButton(onClick = onOpen, modifier = Modifier.padding(top = 8.dp).semantics { contentDescription = "Your tt-rss settings" }) {
                    Text("Settings")
                }
            }
        }
    }
}

/** The paper's feeds from tt-rss, under its categories. */
@OptIn(ExperimentalFoundationApi::class)
private fun LazyListScope.serverCategories(
    accountId: Long,
    server: ServerSources,
    folded: Set<String>,
    onToggle: (String) -> Unit,
    onOpenFeed: (sourceId: Long, key: String) -> Unit,
) {
    if (server.categories.isEmpty()) {
        item(key = "no-feeds") {
            val category = server.account?.ttrssCategoryTitle
            Text(
                when {
                    server.waitingForList -> "Your feeds${category?.let { " in $it" }.orEmpty()} show here after the next check."
                    server.account?.lastFetchedAt == null -> "Your feeds show here once your tt-rss has been checked."
                    else -> "None of your feeds are in the paper."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
    }
    server.categories.forEach { category ->
        val name = category.name ?: UNCATEGORIZED
        // A feed is listed once, under one category, so its id alone is a unique key.
        // Pinned while its feeds scroll by, so in a long category you know which one you're in.
        val foldKey = category.name.orEmpty()
        val open = foldKey !in folded
        stickyHeader(key = category.name?.let { "category/$it" } ?: "uncategorized") {
            CategoryHeading(name, category.feeds.size, open) { onToggle(foldKey) }
            if (!open) GroupEnd()
        }
        if (open) {
            itemsIndexed(category.feeds, key = { _, it -> "feed/${it.originId}" }) { i, feed ->
                if (i > 0) RowDivider()
                ListItem(
                    headlineContent = { Text(feed.title) },
                    supportingContent = feedNote(feed, LocalClock.current.instant(), server.account?.feedsListedAt)?.let { { Text(it, style = MaterialTheme.typography.bodySmall) } },
                    modifier = Modifier.clickable(onClickLabel = "Open ${feed.title}") { onOpenFeed(accountId, feed.originId) },
                )
                if (i == category.feeds.lastIndex) GroupEnd()
            }
        }
    }
}

/** What isn't in the paper: the account's feeds outside its category, and everything left out, on the phone or in the account. */
@OptIn(ExperimentalFoundationApi::class)
private fun LazyListScope.outsidePaper(shown: SourcesList, onOpenLeftOut: () -> Unit, onOpenNotInPaper: (Long) -> Unit) {
    val account = shown.server?.account
    val outside = shown.server?.outside.orEmpty().takeIf { account != null }.orEmpty()
    val leftOut = shown.leftOut
    if (outside.isNotEmpty() || leftOut > 0) stickyHeader(key = "outside-heading") { SectionHeading("Not in your paper") }
    if (account != null && outside.isNotEmpty()) {
        item(key = "not-in-paper") {
            val title = account.ttrssCategoryTitle?.let { "Outside $it" } ?: "Outside your category"
            LinkRow(title, plural(outside.sumOf { it.feeds.size }, "feed")) { onOpenNotInPaper(account.id) }
            if (leftOut == 0) GroupEnd()
        }
    }
    if (leftOut > 0) {
        item(key = "left-out") {
            if (outside.isNotEmpty()) RowDivider()
            LinkRow("Left out", leftOutCount(shown), onOpenLeftOut)
            GroupEnd()
        }
    }
}

/** "2 feeds", or "3 sources" once a curated list is among them. */
internal fun leftOutCount(shown: SourcesList): String =
    plural(shown.leftOut, if (shown.leftOutRows.any { it.source.kind != SourceKind.FEED }) "source" else "feed")

/**
 * The heading every group on the page shares, categories included. Black, as rust is for what
 * you tap and turns a light grey on e-ink; semibold, as at a row's size it would otherwise pass
 * for one.
 */
private val headingStyle @Composable get() = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold)

@Composable
private fun SectionHeading(text: String) {
    Text(
        text,
        style = headingStyle,
        modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background).padding(start = 16.dp, end = 16.dp, top = 24.dp, bottom = 4.dp).semantics { heading() },
    )
}

/**
 * A server category: the section heading with its count, folding its feeds away when tapped.
 * Opaque, as it's pinned over the rows while they scroll by. TalkBack reads "News, 9 feeds".
 */
@Composable
private fun CategoryHeading(name: String, feeds: Int, open: Boolean, onToggle: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background)
            .clickable(onClickLabel = if (open) "Hide its feeds" else "Show its feeds", role = Role.Button, onClick = onToggle)
            .heightIn(min = 48.dp)
            .padding(start = 16.dp, end = 12.dp, top = 16.dp, bottom = 4.dp)
            .semantics(mergeDescendants = true) {
                heading()
                contentDescription = "$name, ${plural(feeds, "feed")}"
                stateDescription = if (open) "Expanded" else "Collapsed"
            },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(name, style = headingStyle, modifier = Modifier.weight(1f))
        Text("$feeds", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Icon(
            if (open) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
            contentDescription = null,
            modifier = Modifier.padding(start = 8.dp),
        )
    }
}

/** Between two rows of one group, starting at the text so the groups' edges stay clean. */
@Composable
private fun RowDivider() = HorizontalDivider(Modifier.padding(start = 16.dp))

/** Closes a group, across the whole width. */
@Composable
private fun GroupEnd() = HorizontalDivider()

@Composable
private fun LinkRow(title: String, detail: String, onOpen: () -> Unit) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = { Text(detail, style = MaterialTheme.typography.bodySmall) },
        trailingContent = { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null) },
        modifier = Modifier.clickable(onClickLabel = "Open $title", onClick = onOpen),
    )
}

/**
 * Why nothing new is coming from the account, or null: left out, its last sync's error and since
 * when, or a problem telling tt-rss what was read. A problem is marked with ⚠, as colour doesn't
 * show on e-ink.
 */
internal fun accountProblem(account: SourceEntity, locale: Locale, is24Hour: Boolean, now: Instant = Instant.now(), zone: ZoneId = ZoneId.systemDefault()): String? = when {
    account.paused -> "Your tt-rss is left out of your paper: nothing new comes from it until you bring it back in Settings."
    account.lastError != null -> listOfNotNull(
        "⚠ ${account.lastError}",
        account.failingSince?.let { failingSinceLine(it, locale, is24Hour, now, zone) },
        "Showing what it last listed.",
    ).joinToString(" ")
    account.serverNote != null -> "⚠ ${account.serverNote}"
    else -> null
}

/**
 * The paper's feeds tt-rss can't fetch, by name: at most three, then how many more. Null when
 * there are none.
 */
internal fun cantFetchLine(titles: List<String>): String? {
    if (titles.isEmpty()) return null
    val named = titles.take(MAX_NAMED_FEEDS)
    val more = titles.size - named.size
    val list = when {
        more > 0 -> named.joinToString(", ") + " and $more more"
        named.size == 1 -> named.single()
        else -> named.dropLast(1).joinToString(", ") + " and " + named.last()
    }
    val feeds = if (titles.size == 1) "one of your feeds" else "${titles.size} of your feeds"
    val their = if (titles.size == 1) "its address" else "their addresses"
    return "⚠ tt-rss couldn't fetch $feeds last time it tried: $list. If this stays, check $their in tt-rss."
}

private const val MAX_NAMED_FEEDS = 3

/** "Since 6:10 AM" today, or "Since Sep 30". */
private fun failingSinceLine(since: Instant, locale: Locale, is24Hour: Boolean, now: Instant, zone: ZoneId): String {
    val date = since.atZone(zone)
    val skeleton = when {
        date.toLocalDate() == now.atZone(zone).toLocalDate() -> if (is24Hour) "Hm" else "hma"
        date.year == now.atZone(zone).year -> "MMMd"
        else -> "yMMMd"
    }
    return "Since ${DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, skeleton), locale).format(date)}."
}

/** "Nothing new in 3 weeks", once a feed has gone [FeedSync.QUIET_AFTER] without posting; then months past two. */
internal fun quietLine(newestPost: Instant, now: Instant): String? {
    val days = Duration.between(newestPost, now).toDays()
    if (days < FeedSync.QUIET_AFTER.toDays()) return null
    return if (days < 60) "Nothing new in ${days / 7} weeks" else "Nothing new in ${days / 30} months"
}

/** A feed just subscribed to in tt-rss, which has nothing to give until tt-rss's own schedule fetches it. */
internal const val WAITING_FOR_FIRST_FETCH = "Not fetched by tt-rss yet"

/**
 * A feed tt-rss still hadn't fetched by a listing of the account's feeds ([listedAt], what
 * [PublicationEntity.awaitingFirstFetch] is as of) made a day or more after the app first saw
 * it. tt-rss records a failed fetch as an error, so one never tried isn't waiting for its
 * schedule: its updates are most likely turned off there ("Disable updates"). Not by the clock:
 * a feed fetched since the last listing would read as never fetched until the next.
 */
internal const val NEVER_FETCHED = "Never fetched by tt-rss"

internal fun neverFetched(p: PublicationEntity?, listedAt: Instant?): Boolean {
    val seen = p?.watchedSince ?: return false
    return p.awaitingFirstFetch && p.serverError == null && listedAt != null && Duration.between(seen, listedAt) >= Duration.ofDays(1)
}

/**
 * tt-rss's preferences with the feed's own settings open, its update interval among them, for
 * the account whose API is at [apiUrl]; null unless that ends in tt-rss's usual `/api/`. Signed
 * out of tt-rss in the browser, its sign-in goes to the main page instead, and a second tap opens it.
 */
internal fun ttrssFeedSettings(apiUrl: String, feedKey: String): String? {
    val id = feedKey.toIntOrNull() ?: return null
    val api = apiUrl.trimEnd('/')
    if (!api.endsWith("/api")) return null
    return "${api.removeSuffix("/api")}/prefs.php?tab=feeds&method=editfeed&methodparam=$id"
}

/**
 * A feed tt-rss's own fetcher failed on the last time it tried: dead, moved, turning the server
 * away, or just a timeout that the next try gets past. "Last time": tt-rss reports even a one-off.
 */
internal const val SERVER_CANT_FETCH = "tt-rss couldn't fetch it last time"

/**
 * A line under a feed only when it has something to say: tt-rss failing to fetch it, a first
 * fetch still to come, nothing new for weeks, or its own settings. A line under all of them would
 * be noise.
 */
internal fun feedNote(feed: FeedChoice, now: Instant, listedAt: Instant? = null): String? {
    val p = feed.publication
    return listOfNotNull(
        SERVER_CANT_FETCH.takeIf { p?.serverError != null },
        (if (neverFetched(p, listedAt)) NEVER_FETCHED else WAITING_FOR_FIRST_FETCH).takeIf { p?.awaitingFirstFetch == true && p.serverError == null },
        // Not when tt-rss can't fetch it or hasn't yet: that line says why already. With no post
        // seen, from when the app started watching: tt-rss may have deleted the last one.
        (p?.newestPostAt ?: p?.watchedSince)?.takeIf { p?.serverError == null && p?.awaitingFirstFetch != true }?.let { quietLine(it, now) },
        when (p?.chosenMode) {
            ContentMode.FEED -> "Feed's text"
            ContentMode.PAGE -> "Full page"
            else -> null
        },
        p?.maxArticles?.let { "At most $it" },
        "Skips posts with nothing free".takeIf { p?.skipPaidPosts == true },
    ).joinToString(" · ").ifEmpty { null }
}

/** A source's row: tapping it opens the source's page, where its settings are. Nothing else on the row, so 50+ rows stay plain. */
@Composable
private fun SourceItem(row: SourceRow, onOpen: () -> Unit) {
    val s = row.source
    val fullText = if (s.kind == SourceKind.FEED) fullTextLine(row.text) else null
    val clock = LocalClock.current
    val status = statusLine(s, row.lastNew, clock.instant(), clock.zone)
    ListItem(
        modifier = Modifier.clickable(onClickLabel = "Open ${s.title}", onClick = onOpen),
        headlineContent = { Text(s.title) },
        supportingContent = {
            Column {
                Text(SourceRepository.hostOf(s.siteUrl ?: s.url), style = MaterialTheme.typography.bodySmall)
                Text(
                    status,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (hasProblem(s)) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (fullText != null) {
                    Text(fullText, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        },
    )
}

@Composable
internal fun RemoveSourceDialog(source: SourceEntity, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Remove ${source.title}?") },
        text = {
            Text(
                when (source.kind) {
                    SourceKind.TTRSS -> "Its waiting and starred articles go with it. This also signs NewspapeRSS out of your tt-rss account; your articles stay on the server."
                    else -> "Its waiting and starred articles go with it. If you add it again, articles you already got won't be sent again."
                },
            )
        },
        confirmButton = { TextButton(onClick = onConfirm) { Text("Remove source") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Keep") } },
    )
}

@Composable
internal fun ContentModeDialog(current: ContentMode, onChoose: (ContentMode) -> Unit, onDismiss: () -> Unit, automatic: String = "Automatic") {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Article text") },
        text = {
            Column(Modifier.selectableGroup()) {
                CONTENT_MODE_CHOICES.forEach { (mode, choice) ->
                    val label = if (mode == ContentMode.AUTO) automatic else choice
                    Row(
                        Modifier.fillMaxWidth()
                            .heightIn(min = 48.dp).selectable(selected = mode == current, role = Role.RadioButton, onClick = { onChoose(mode) })
                            .padding(vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = mode == current, onClick = null)
                        Text(label, modifier = Modifier.padding(start = 12.dp))
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

private val CONTENT_MODE_CHOICES = listOf(
    ContentMode.AUTO to "Automatic",
    ContentMode.FEED to "Always use the text the site sends",
    ContentMode.PAGE to "Always fetch the full page",
)

/** The one line that says how a source is doing: left out, its problem, or how recently it published. */
internal fun statusLine(source: SourceEntity, lastNew: Instant?, now: Instant = Instant.now(), zone: ZoneId = ZoneId.systemDefault()): String = when {
    source.paused -> "Left out"
    source.lastError != null -> source.lastError
    source.serverNote != null -> source.serverNote
    source.lastFetchedAt == null -> "Checking…"
    else -> freshness(lastNew, now, zone)
}

internal fun hasProblem(source: SourceEntity) = (source.lastError != null || source.serverNote != null) && !source.paused

/**
 * Where a publication's article text comes from, once the app knows or the reader has chosen;
 * null while it's still checking.
 */
internal fun fullTextLine(learned: PublicationEntity?): String? {
    when (learned?.chosenMode) {
        ContentMode.FEED -> return "Uses the text the site sends (your choice)"
        ContentMode.PAGE -> return "Always fetches the full page (your choice)"
        else -> {}
    }
    return when (textFound(learned)) {
        TextFound.CHECKING -> null
        TextFound.FULL -> "Full articles"
        TextFound.SUMMARIES -> "Summaries only"
        TextFound.BLOCKED -> "Site blocks fetching: using the summaries it sends"
    }
}

/** What the automatic article-text check has found for a publication, whatever the reader chose. */
internal enum class TextFound { CHECKING, FULL, SUMMARIES, BLOCKED }

internal fun textFound(learned: PublicationEntity?): TextFound = when (learned?.contentMode ?: ContentMode.AUTO) {
    ContentMode.AUTO -> TextFound.CHECKING
    ContentMode.PAGE -> TextFound.FULL
    ContentMode.FEED -> when (learned?.fullTextEvidence) {
        FullTextEvidence.FEED_SHORT -> TextFound.SUMMARIES
        FullTextEvidence.BLOCKED -> TextFound.BLOCKED
        else -> TextFound.FULL
    }
}

@Composable
private fun AddSourceDialog(state: AddState, curatedLists: List<CuratedList>, viewModel: SourcesViewModel, server: Boolean) {
    if (state == AddState.Closed) return
    // The category list replaces the Subscribe step's content, then Done brings it back.
    val picking = state is AddState.Subscribing && state.picking
    AlertDialog(
        // Back from the category list returns to the Subscribe step rather than losing the feed found.
        onDismissRequest = { if (picking) viewModel.pickCategory(false) else viewModel.closeAdd() },
        title = {
            Text(
                when (state) {
                    is AddState.Choosing -> "Which part of this site?"
                    is AddState.Subscribing -> if (picking) "Category" else "Subscribe in your tt-rss"
                    is AddState.Asking -> "Subscribe in your tt-rss"
                    is AddState.AlreadyIn -> "Already in your tt-rss"
                    is AddState.NoFeed -> if (state.list != null) "A curated list" else "No feed on this site"
                    is AddState.Refused -> if (state.couldntFetch) "tt-rss couldn't fetch it" else "tt-rss didn't add it"
                    else -> if (server) "Add a site" else "Add a source"
                },
            )
        },
        text = {
            when (state) {
                // Scrolls: at large text an error plus the curated lists can outgrow the dialog.
                is AddState.Editing -> Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("Paste a website or feed address.", modifier = Modifier.padding(bottom = 8.dp))
                    OutlinedTextField(
                        value = state.input,
                        onValueChange = viewModel::editInput,
                        placeholder = { Text("example.com") },
                        singleLine = true,
                        isError = state.error != null,
                        supportingText = state.error?.let { { Text(it) } },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                        keyboardActions = KeyboardActions(onGo = { viewModel.find() }),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (server) Muted("It goes into your tt-rss, so your other reader apps get it too.")
                    if (state.page != null) {
                        TextButton(onClick = viewModel::saveInstead) { Text("Save this page to your reading list instead") }
                    }
                    if (curatedLists.isNotEmpty()) CuratedListChoices(curatedLists, viewModel::addList)
                }
                is AddState.Searching -> Text("Checking ${state.input}…", modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                is AddState.Choosing -> Column {
                    Text("This site offers more than one set of articles.", modifier = Modifier.padding(bottom = 8.dp))
                    state.feeds.forEach { feed ->
                        Text(
                            feed.title ?: feed.url,
                            modifier = Modifier.fillMaxWidth().clickable { viewModel.choose(feed) }.padding(vertical = 12.dp),
                        )
                    }
                }
                is AddState.Subscribing -> if (picking) CategoryChoices(state, viewModel::chooseCategory) else SubscribeStep(state, onPick = { viewModel.pickCategory(true) })
                is AddState.Asking -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    // Stepped text rather than a spinner: e-ink redraws the whole screen for an animation.
                    Text("Asking tt-rss to subscribe…", modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    Muted("A slow server can take half a minute. You can close this; it carries on.")
                }
                is AddState.AlreadyIn -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("${state.title} is in ${state.category ?: UNCATEGORIZED}.")
                    alreadyNote(state)?.let { Muted(it) }
                }
                is AddState.NoFeed -> Column {
                    Text(
                        if (state.list != null) "${state.site} has no feed, but NewspapeRSS can read its picks each day, on this phone."
                        else "${state.site} doesn't offer a feed, so tt-rss can't follow it.",
                    )
                    state.list?.let { list -> TextButton(onClick = { viewModel.addList(list) }) { Text("Add ${list.title}") } }
                    if (state.page != null) TextButton(onClick = viewModel::saveInstead) { Text("Save this page to your reading list") }
                }
                is AddState.Refused -> Column {
                    Text(state.reason)
                    if (state.couldntFetch) Muted("Some sites block servers, or your server can't reach them.")
                    if (state.page != null) TextButton(onClick = viewModel::saveInstead) { Text("Save this page to your reading list") }
                }
                AddState.Closed -> {}
            }
        },
        confirmButton = {
            when {
                state is AddState.Editing -> TextButton(onClick = viewModel::find, enabled = state.input.isNotBlank()) { Text("Add") }
                picking -> TextButton(onClick = { viewModel.pickCategory(false) }) { Text("Done") }
                state is AddState.Subscribing -> TextButton(onClick = viewModel::subscribeInTtrss, enabled = state.categories != null) { Text("Subscribe") }
                state is AddState.AlreadyIn -> TextButton(onClick = viewModel::closeAdd) { Text("OK") }
            }
        },
        dismissButton = {
            when (state) {
                is AddState.AlreadyIn -> {}
                is AddState.Asking -> TextButton(onClick = viewModel::closeAdd) { Text("Close") }
                else -> if (!picking) TextButton(onClick = viewModel::closeAdd) { Text("Cancel") }
            }
        },
    )
}

@Composable
internal fun Muted(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
}

/** The feed found, and the tt-rss category it goes into. */
@Composable
private fun SubscribeStep(state: AddState.Subscribing, onPick: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(state.feed.title ?: SourceRepository.hostOf(state.feed.url), style = MaterialTheme.typography.titleSmall)
        Muted(state.feed.url.substringAfter("://").removePrefix("www."))
        Text("Category", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 12.dp))
        val categories = state.categories
        if (categories == null) {
            Text("Loading your categories…", modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        } else {
            val name = categories.firstOrNull { it.id == state.chosen }?.title ?: UNCATEGORIZED
            OutlinedButton(onClick = onPick, modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Category, $name" }) {
                Text(name, modifier = Modifier.weight(1f))
                Icon(Icons.Default.ArrowDropDown, contentDescription = null)
            }
        }
        state.error?.let { Text("Couldn't load your categories. $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
        // tt-rss's API can't make a category.
        Muted("To add a category, make it in tt-rss first.")
    }
}

@Composable
private fun CategoryChoices(state: AddState.Subscribing, onChoose: (Int) -> Unit) {
    Column(Modifier.selectableGroup().verticalScroll(rememberScrollState())) {
        state.categories.orEmpty().forEach { category ->
            Row(
                Modifier.fillMaxWidth()
                    .heightIn(min = 48.dp).selectable(selected = category.id == state.chosen, role = Role.RadioButton, onClick = { onChoose(category.id) })
                    .padding(vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = category.id == state.chosen, onClick = null)
                Text(category.title, modifier = Modifier.padding(start = 12.dp))
            }
        }
        Muted("To add a category, make it in tt-rss first.")
    }
}

/** Sites that aren't feeds but pick a few links a day; one tap adds one. */
@Composable
private fun CuratedListChoices(lists: List<CuratedList>, onAdd: (CuratedList) -> Unit) {
    Text("Curated lists", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 16.dp))
    lists.forEach { list ->
        Column(Modifier.fillMaxWidth().clickable(onClickLabel = "Add ${list.title}") { onAdd(list) }.padding(vertical = 8.dp)) {
            Text(list.title)
            Text(list.blurb, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** How recently a site published, so a quiet or dead one stands out without counting what's unread. */
internal fun freshness(lastNew: Instant?, now: Instant = Instant.now(), zone: ZoneId = ZoneId.systemDefault()): String {
    if (lastNew == null) return "No articles yet"
    val days = ChronoUnit.DAYS.between(lastNew.atZone(zone).toLocalDate(), now.atZone(zone).toLocalDate())
    return when {
        days <= 0 -> "New articles today"
        days == 1L -> "Last new article yesterday"
        else -> "Last new article $days days ago"
    }
}

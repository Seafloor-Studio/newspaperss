package com.app.newspaperss.ui.sources

import android.text.format.DateFormat
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import com.app.newspaperss.data.ArticleEntity
import com.app.newspaperss.data.PaidOnlyCount
import com.app.newspaperss.data.PaperRecord
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.material.icons.filled.RssFeed
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.app.newspaperss.ui.components.showWhileStarted
import com.app.newspaperss.core.episodes.EpisodeKind
import com.app.newspaperss.core.extract.ContentMode
import com.app.newspaperss.core.plural
import com.app.newspaperss.data.PublicationEntity
import com.app.newspaperss.data.SourceEntity
import com.app.newspaperss.data.SourceKind
import com.app.newspaperss.ui.components.BUILDING_NOTE
import com.app.newspaperss.ui.components.LocalClock
import com.app.newspaperss.ui.components.historyLine
import com.app.newspaperss.ui.settings.SettingsViewModel
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** One source's health and its recent articles, so the reader can see what it has been sending. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
/**
 * @param onGone leaves the screen once the source is removed, from here or elsewhere. It runs
 *   after the removal finishes, when the reader may already have left, so it mustn't just go up.
 * @param onChangeWhatGoesIn opens the setting that says which tt-rss feeds the paper takes from.
 */
fun SourceDetailScreen(viewModel: SourceDetailViewModel, onBack: () -> Unit, onGone: () -> Unit = onBack, onChangeWhatGoesIn: () -> Unit = {}) {
    val detail by viewModel.detail.collectAsStateWithLifecycle()
    val source = detail?.source
    val locale = LocalConfiguration.current.locales[0]
    val clock = LocalClock.current
    val is24Hour = DateFormat.is24HourFormat(LocalContext.current)
    // Saved: an open confirmation survives a rotation.
    var removing by rememberSaveable { mutableStateOf(false) }
    var choosingMode by rememberSaveable { mutableStateOf(false) }
    var leavingOut by rememberSaveable { mutableStateOf(false) }
    var settingsOpen by rememberSaveable { mutableStateOf(false) }
    val gone = detail != null && source == null
    LaunchedEffect(gone) { if (gone) onGone() }
    val snackbar = remember { SnackbarHostState() }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val undoOffer by viewModel.undoOffer.collectAsStateWithLifecycle()
    val notice by viewModel.notice.collectAsStateWithLifecycle()
    val building by viewModel.building.collectAsStateWithLifecycle()
    LaunchedEffect(undoOffer) {
        val offer = undoOffer ?: return@LaunchedEffect
        // Ended however the snackbar goes, including the screen leaving or rotating, so a stale
        // Undo never comes back. Missed, starring still brings the article back.
        try {
            // Long: on e-ink the reader may not see it straight away.
            val result = snackbar.showWhileStarted(lifecycle, undoMessage(offer.change), actionLabel = "Undo", duration = SnackbarDuration.Long)
            if (result == SnackbarResult.ActionPerformed) viewModel.undo(offer)
        } finally {
            viewModel.undoOfferEnded(offer)
        }
    }
    LaunchedEffect(notice) {
        val text = notice ?: return@LaunchedEffect
        try {
            snackbar.showWhileStarted(lifecycle, text, duration = SnackbarDuration.Long)
        } finally {
            viewModel.noticeShown()
        }
    }
    // Ids rather than articles, so a selected article that changes state underneath is counted
    // as it is now; saved so a rotation keeps the selection.
    var selecting by rememberSaveable { mutableStateOf(false) }
    var selected by rememberSaveable(stateSaver = IdSetSaver) { mutableStateOf(emptySet<Long>()) }
    fun stopSelecting() {
        selecting = false
        selected = emptySet()
    }
    BackHandler(enabled = selecting) { stopSelecting() }
    LaunchedEffect(detail) {
        // Only once loaded: straight after a process restart the list is briefly empty.
        val ids = detail?.articles?.mapTo(HashSet()) { it.id } ?: return@LaunchedEffect
        if (ids.isEmpty()) stopSelecting() else if (!ids.containsAll(selected)) selected = selected intersect ids
    }
    val articles = detail?.articles.orEmpty()
    val publication = detail?.text
    val offered = offeredSettings(viewModel, source, publication, detail?.paidOnly, articles)
    val outside = viewModel.isFeed && outsideThePaper(publication, source)
    // A sheet or dialog open when a check finds the feed outside the category closes: its row is gone too.
    LaunchedEffect(outside) { if (outside) { settingsOpen = false; choosingMode = false; leavingOut = false } }
    val knownTitle = publication?.title ?: articles.firstNotNullOfOrNull { it.originTitle }
    val feedTitle = knownTitle ?: "A feed"
    val scope = rememberCoroutineScope()
    // One at a time: tapping again replaces the last, rather than queueing in front of an Undo.
    var copiedNote by remember { mutableStateOf<Job?>(null) }
    val onCopied: (String) -> Unit = { message ->
        copiedNote?.cancel()
        copiedNote = scope.launch { snackbar.showSnackbar(message, duration = SnackbarDuration.Long) }
    }
    Scaffold(
        topBar = {
            if (selecting) {
                TopAppBar(
                    title = { Text("${selected.size} selected", modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) },
                    navigationIcon = { IconButton(onClick = ::stopSelecting) { Icon(Icons.Default.Close, contentDescription = "Stop selecting") } },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                    modifier = Modifier.semantics { paneTitle = "Selecting. Tap articles to choose them." },
                )
            } else {
                TopAppBar(
                    title = { Text(if (viewModel.isFeed) feedTitle else source?.title.orEmpty(), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.semantics { heading() }) },
                    navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") } },
                    // The feed's own address and removing are both rare: in the menu, as on an edition's
                    // page, the same place on every source. A tt-rss account is left from Settings, as
                    // the server setup, and a tt-rss feed left out from its settings.
                    actions = {
                        val feed = source?.let { feedLink(it, publication, viewModel.isFeed) }
                        val removable = source != null && !viewModel.isFeed && source.kind != SourceKind.TTRSS
                        if (feed != null || removable) {
                            val context = LocalContext.current
                            var menu by remember { mutableStateOf(false) }
                            Box {
                                IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, contentDescription = "More options") }
                                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                    feed?.let { url ->
                                        DropdownMenuItem(
                                            text = { Text("Open feed") },
                                            leadingIcon = { Icon(Icons.Default.RssFeed, contentDescription = null) },
                                            onClick = { menu = false; openAddress(context, url, onCopied) },
                                        )
                                    }
                                    if (removable) DropdownMenuItem(text = { Text("Remove source") }, onClick = { menu = false; removing = true })
                                }
                            }
                        }
                    },
                )
            }
        },
    ) { padding ->
        if (source == null) {
            Box(Modifier.fillMaxSize().padding(padding))
            return@Scaffold
        }
        // The selection bar lies over the list instead of being the Scaffold's bottom bar, and the
        // room reserved for it at the end of the list only ever grows: either change in the
        // list's bottom padding would scroll a list that's at its end, moving every row (a full
        // redraw on e-ink) on the way in or out of selection mode.
        val density = LocalDensity.current
        var barRoom by remember { mutableStateOf(0.dp) }
        var barHeight by remember { mutableStateOf(0.dp) }
        Box(Modifier.fillMaxSize().padding(padding)) {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp + barRoom)) {
                item {
                    val lastNew = articles.maxOfOrNull { it.discoveredAt }
                    val paper = detail?.paper ?: PaperRecord()
                    val status = if (viewModel.isFeed) {
                        feedStatus(publication, source, lastNew, paper, articles.isNotEmpty(), locale, is24Hour, clock.instant(), clock.zone)
                    } else {
                        phoneStatus(source, lastNew, paper, articles.isNotEmpty(), locale, is24Hour, clock.instant(), clock.zone)
                    }
                    SourceHeader(siteLink(source, publication, viewModel.isFeed), status, onCopied) { action ->
                        when (action) {
                            HeaderAction.BringBackSource -> viewModel.bringBackSource()
                            HeaderAction.BringBack -> viewModel.setInPaper(knownTitle, true)
                            HeaderAction.ChangeWhatGoesIn -> onChangeWhatGoesIn()
                            // A link: it opens itself.
                            is HeaderAction.TtrssSettings -> {}
                        }
                    }
                    // Left out, its sheet would hold only Bring back, which is the button above. Outside the
                    // paper's category, nothing set here would reach the paper.
                    if (!(if (viewModel.isFeed) publication?.leftOut == true || outside else source.paused)) {
                        SettingsRow(settingsSummary(offered, publication, detail?.defaultMax ?: 1, nounFor(source, viewModel.isFeed)), onClick = { settingsOpen = true })
                    }
                    // One visible rule: above it the source, below it its articles.
                    HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.outlineVariant)
                    if (articles.isNotEmpty()) {
                        ArticlesHeading(selecting, onSelect = { selecting = true })
                    } else if (!status.saysNoArticles) {
                        Text(
                            "No articles from here yet.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 16.dp),
                        )
                    }
                    if (building && articles.isNotEmpty()) {
                        Text(BUILDING_NOTE, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
                    }
                }
                items(articles, key = { it.id }) { article ->
                    RecentArticle(
                        article,
                        historyLine(
                            article,
                            detail?.history?.get(article.id),
                            // A curated list's link can go sooner, once it falls out of the newest 12, so no day count there.
                            expires = source.kind == SourceKind.FEED || source.kind == SourceKind.TTRSS,
                            now = clock.instant(),
                            zone = clock.zone,
                        ),
                        locale,
                        building,
                        selection = if (selecting) article.id in selected else null,
                        onStar = { viewModel.setStarred(article.id, it) },
                        onToggleDone = { viewModel.toggleDone(article.id) },
                        onSelect = { selected = if (article.id in selected) selected - article.id else selected + article.id },
                        onStartSelecting = {
                            selecting = true
                            selected = selected + article.id
                        },
                        pairs = detail?.episodePairs.orEmpty(),
                        // A tt-rss feed's page is all from one feed, whose name is the page's title.
                        showOrigin = !viewModel.isFeed,
                    )
                    // Inset: full-width rules chopped the list into boxes to track across.
                    HorizontalDivider(Modifier.padding(start = 56.dp), color = MaterialTheme.colorScheme.outlineVariant)
                }
                if (articles.isNotEmpty()) item { ListLegend(source.kind) }
            }
            if (selecting) {
                SelectionBar(
                    chosen = articles.filter { it.id in selected },
                    building = building,
                    onStar = { ids, starred -> viewModel.setStarred(ids, starred); stopSelecting() },
                    onSkip = { ids -> viewModel.skip(ids); stopSelecting() },
                    modifier = Modifier.align(Alignment.BottomCenter).onSizeChanged {
                        val height = with(density) { it.height.toDp() }
                        barHeight = height
                        if (height > barRoom) barRoom = height
                    },
                )
            }
            // Here rather than in the Scaffold, so it sits above the bar instead of over its buttons.
            SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).padding(bottom = if (selecting) barHeight else 0.dp))
        }
    }
    if (settingsOpen && source != null) {
        SettingsSheet(
            offered, source, publication, detail,
            episodes = episodesLine(articles),
            viewModel = viewModel,
            onChooseMode = { choosingMode = true },
            onLeaveOut = { leavingOut = true },
            onDismiss = { settingsOpen = false },
            isFeed = viewModel.isFeed,
        )
    }
    if (choosingMode && source != null) {
        ContentModeDialog(
            detail?.text?.chosenMode ?: ContentMode.AUTO,
            onChoose = { choosingMode = false; viewModel.chooseContentMode(it) },
            onDismiss = { choosingMode = false },
            automatic = if (viewModel.isFeed) "Automatic: learned for this feed" else "Automatic",
        )
    }
    if (leavingOut) {
        // The sheet closes too: left out, the page has the one thing it would hold, Bring back.
        LeaveOutDialog(
            if (viewModel.isFeed) feedTitle else source?.title.orEmpty(),
            inTtrss = viewModel.isFeed,
            onConfirm = {
                leavingOut = false
                settingsOpen = false
                if (viewModel.isFeed) viewModel.setInPaper(knownTitle, false) else viewModel.leaveOut()
            },
            onDismiss = { leavingOut = false },
        )
    }
    if (removing && source != null) {
        RemoveSourceDialog(source, onConfirm = { removing = false; viewModel.remove() }, onDismiss = { removing = false })
    }
}

@Composable
private fun LeaveOutDialog(title: String, inTtrss: Boolean, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Leave $title out?") },
        text = {
            val stays = if (inTtrss) "stays in your tt-rss" else "moves to Left out on Sources"
            Text("It $stays, so you can bring it back. It isn't fetched for the paper, and its waiting articles go, except ones you starred.")
        },
        confirmButton = { TextButton(onClick = onConfirm) { Text("Leave out") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/**
 * Which of the site's settings its page offers. Left out, it offers nothing else: the page has
 * Bring back.
 */
internal data class SiteSettings(
    val leaveOut: Boolean = false,
    val mode: Boolean = false,
    val cap: Boolean = false,
    val paidPosts: Boolean = false,
    val recordings: Boolean = false,
)

private fun offeredSettings(
    viewModel: SourceDetailViewModel,
    source: SourceEntity?,
    publication: PublicationEntity?,
    paidOnly: PaidOnlyCount?,
    articles: List<ArticleEntity>,
): SiteSettings {
    source ?: return SiteSettings()
    val leftOut = viewModel.isFeed && publication?.leftOut == true
    // Each tt-rss feed has its own posts, on its page; the account's page has none.
    val ownsPosts = source.kind != SourceKind.READING_LIST && (source.kind != SourceKind.TTRSS || viewModel.isFeed) && !leftOut
    val off = publication?.recordingsOff == true
    return SiteSettings(
        leaveOut = source.kind != SourceKind.READING_LIST,
        mode = !leftOut && (viewModel.isFeed || source.kind == SourceKind.FEED),
        cap = !leftOut && (viewModel.isFeed || source.kind != SourceKind.TTRSS),
        // Offered before any paid post arrives, so a reader who knows the publication can set it ahead.
        paidPosts = ownsPosts && paidOnly != null,
        // Only on a source with a post that could play one in Listen (see Readings): most never have one.
        recordings = ownsPosts && viewModel.recordings && (off || articles.any(::mayPlayARecording)),
    )
}

/** A reading, its audio version, or a transcript with an episode: notes' episodes don't play in place. */
private fun mayPlayARecording(article: ArticleEntity) = when (article.episodeKind) {
    EpisodeKind.ARTICLE, EpisodeKind.AUDIO_VERSION -> article.audioUrl != null
    EpisodeKind.TRANSCRIPT -> article.audioUrl != null || article.episodePair != null
    else -> false
}

/**
 * The settings row's words: the [rule] in force for how many articles go in each edition, said
 * whether it's the default or not, and the [extras] set differently from plain defaults, or null.
 */
internal data class SettingsSummary(val title: String, val rule: String, val extras: String?) {
    /** As TalkBack reads the row. */
    val spoken get() = listOfNotNull(if (rule == title) title else "$title: $rule", extras).joinToString(". ")
}

/**
 * The rule ("1 article an edition, more if there's room", or the site's own limit), then in the
 * sheet's order what else differs. Not left out: the page says that, with the button that
 * undoes it. Not full articles either: that's the quiet, expected case.
 */
internal fun settingsSummary(offered: SiteSettings, publication: PublicationEntity?, defaultMax: Int, noun: String): SettingsSummary {
    val title = settingsTitle(noun)
    val rule = when {
        !offered.cap -> title
        publication?.maxArticles != null -> "At most ${plural(publication.maxArticles, "article")} an edition"
        else -> "${plural(defaultMax, "article")} an edition, more if there's room"
    }
    val text = when {
        !offered.mode -> null
        publication?.chosenMode == ContentMode.FEED -> "Feed's text (your choice)"
        publication?.chosenMode == ContentMode.PAGE -> "Full page (your choice)"
        textFound(publication).let { it == TextFound.SUMMARIES || it == TextFound.BLOCKED } -> "Summaries only"
        else -> null
    }
    val extras = listOfNotNull(
        text,
        "Skips posts with nothing free".takeIf { offered.paidPosts && publication?.skipPaidPosts == true },
        "Recordings off".takeIf { offered.recordings && publication?.recordingsOff == true },
    ).joinToString(" · ").ifEmpty { null }
    return SettingsSummary(title, rule, extras)
}

/** One row that says how the site is set and opens its settings; no heading, the icon says what it is. */
@Composable
private fun SettingsRow(summary: SettingsSummary, onClick: () -> Unit) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        Modifier.fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .clearAndSetSemantics {
                contentDescription = summary.spoken
                role = Role.Button
                onClick { onClick(); true }
            }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Default.Tune, contentDescription = null, tint = muted)
        Column(Modifier.weight(1f).padding(horizontal = 16.dp)) {
            Text(summary.rule, style = MaterialTheme.typography.bodyLarge)
            summary.extras?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = muted) }
        }
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = muted)
    }
}

/** A pale rule between the sheet's settings: lighter than the list's, so the settings stay quiet. */
@Composable
private fun SettingsRule() = HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.surfaceContainerHighest)

private fun settingsTitle(noun: String) = "This $noun's settings"

/** What the page's settings belong to: a curated list and the reading list aren't one site, nor a tt-rss account. */
private fun nounFor(source: SourceEntity?, isFeed: Boolean) = when {
    source?.kind == SourceKind.LIST || source?.kind == SourceKind.READING_LIST -> "list"
    source?.kind == SourceKind.TTRSS && !isFeed -> "account"
    else -> "site"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsSheet(
    offered: SiteSettings,
    source: SourceEntity,
    publication: PublicationEntity?,
    detail: SourceDetail?,
    episodes: String?,
    viewModel: SourceDetailViewModel,
    onChooseMode: () -> Unit,
    onLeaveOut: () -> Unit,
    onDismiss: () -> Unit,
    isFeed: Boolean,
) {
    val noun = nounFor(source, isFeed)
    // Fully open at once: half open would hide the settings below the article limit.
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = state) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
            Text(
                settingsTitle(noun),
                style = MaterialTheme.typography.headlineSmall,
                modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp).semantics { heading() },
            )
            val rows = buildList<@Composable () -> Unit> {
                if (offered.leaveOut) add {
                    ChoiceRow("Leave out of my paper", "It ${if (isFeed) "stays in your tt-rss" else "moves to Left out on Sources"} and isn't fetched.", onClick = onLeaveOut)
                }
                if (offered.mode) add { ChoiceRow("Article text", modeLine(publication), onClick = onChooseMode) }
                if (offered.cap) add {
                    ArticleCap(publication?.maxArticles, detail?.defaultMax ?: 1, viewModel::stepMaxArticles, viewModel::followEditionMax)
                }
                if (offered.paidPosts) add {
                    PaidPostsOption(publication?.skipPaidPosts == true, detail?.paidOnly ?: PaidOnlyCount(0, 0), viewModel::setSkipPaidPosts)
                }
                if (offered.recordings) add {
                    SwitchRow(
                        "Its recordings in Listen",
                        "Readings and episodes play in place of the voice, from the next time you open an edition in Listen.",
                        publication?.recordingsOff != true,
                        onChange = viewModel::setRecordingsOn,
                    )
                }
            }
            rows.forEachIndexed { i, row ->
                if (i > 0) SettingsRule()
                row()
            }
            // Under the recordings switch, the last row, when there is one. Notes posts' episodes don't
            // play in place, so a source posting only those has no switch but still says how often.
            episodes?.let { SheetNote(it, Modifier.padding(top = if (offered.recordings) 0.dp else 12.dp)) }
            // The path the reader tapped through on Sources to get here.
            if (isFeed) {
                SheetNote(listOfNotNull("In your tt-rss", publication?.category?.let { "category $it" }).joinToString(" · "), Modifier.padding(top = 12.dp))
            }
        }
    }
}

@Composable
private fun SheetNote(text: String, modifier: Modifier) = Text(
    text,
    style = MaterialTheme.typography.bodySmall,
    color = MaterialTheme.colorScheme.onSurfaceVariant,
    modifier = modifier.padding(horizontal = 16.dp),
)

@Composable
private fun SwitchRow(title: String, detail: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .heightIn(min = 48.dp).toggleable(value = checked, role = Role.Switch, onValueChange = onChange)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 16.dp)) {
            Text(title)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = null)
    }
}

@Composable
private fun ChoiceRow(title: String, detail: String, onClick: () -> Unit, chevron: Boolean = true) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (chevron) Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun PaidPostsOption(skip: Boolean, paidOnly: PaidOnlyCount, onChange: (Boolean) -> Unit) {
    SwitchRow(
        "Skip posts with nothing free",
        when {
            skip && paidOnly.skipped > 0 -> "${plural(paidOnly.skipped, "post")} skipped so far: a title and a picture, nothing to read."
            skip -> "A post that's only a title and a picture won't take a place."
            paidOnly.found > 0 -> "Some of its posts are for subscribers, with only a title and a picture free."
            else -> "Leaves out posts for subscribers that are only a title and a picture."
        },
        skip,
        onChange,
    )
}

/** The font scale from which rows stack rather than squeeze. */
internal const val LARGE_TEXT = 1.3f

/**
 * How many articles a source puts in each edition: the edition's number, which gives way when
 * there's room, or its own, a hard limit. [from] names the source in the sentence ("this site",
 * "your reading list").
 */
@Composable
internal fun ArticleCap(own: Int?, default: Int, onStep: (Int) -> Unit, onFollowDefault: () -> Unit, from: String = "this site") {
    val max = own ?: default
    val words: @Composable (Modifier) -> Unit = { modifier ->
        Column(modifier) {
            Text(
                if (own == null) "${plural(default, "article")} from $from, then more if there's room"
                else "At most ${plural(own, "article")} from $from in each edition",
            )
            Text(
                if (own == null) "Your edition setting. Choose fewer or more to set a firm limit for $from."
                else "Your edition setting: ${plural(default, "article")} from each source, then more if there's room",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    val buttons: @Composable () -> Unit = {
        OutlinedButton(onClick = { onStep(-1) }, enabled = own == null || own > 1, modifier = Modifier.semantics { contentDescription = "Fewer articles from $from" }) {
            Text("−")
        }
        OutlinedButton(
            onClick = { onStep(1) },
            enabled = max < SettingsViewModel.MAX_PER_SOURCE,
            modifier = Modifier.padding(start = 8.dp).semantics { contentDescription = "More articles from $from" },
        ) { Text("+") }
    }
    val padding = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = if (own == null) 12.dp else 0.dp)
    // At large text the buttons get their own line: beside the words they squeezed them to a few
    // words a line.
    if (LocalDensity.current.fontScale >= LARGE_TEXT) {
        Column(padding) {
            words(Modifier)
            Row(Modifier.padding(top = 8.dp)) { buttons() }
        }
    } else {
        Row(padding, verticalAlignment = Alignment.CenterVertically) {
            words(Modifier.weight(1f))
            buttons()
        }
    }
    if (own != null) {
        TextButton(onClick = onFollowDefault, modifier = Modifier.padding(horizontal = 4.dp)) { Text("Use your edition setting") }
    }
}

/** The article-text setting in a few words, for its row: the reader's choice, or what Automatic has found. */
private fun modeLine(publication: PublicationEntity?) = when (publication?.chosenMode) {
    ContentMode.FEED -> "Feed's text"
    ContentMode.PAGE -> "Full page"
    else -> when (textFound(publication)) {
        TextFound.CHECKING -> "Automatic · still checking"
        TextFound.FULL -> "Automatic · full articles"
        TextFound.SUMMARIES -> "Automatic · summaries only"
        TextFound.BLOCKED -> "Automatic · summaries only: the site blocks fetching the full page"
    }
}

/** Null until a failure has lasted past the day it started: one bad sync isn't worth a second line. */
internal fun failingLine(since: Instant?, locale: Locale, now: Instant = Instant.now(), zone: ZoneId = ZoneId.systemDefault()): String? {
    if (since == null) return null
    val days = ChronoUnit.DAYS.between(since.atZone(zone).toLocalDate(), now.atZone(zone).toLocalDate())
    return when {
        days <= 0 -> null
        days == 1L -> "Failing since yesterday"
        else -> "Failing for $days days, since ${shortDate(since, locale, now, zone)}"
    }
}

internal fun lastCheckedLine(at: Instant?, locale: Locale, is24Hour: Boolean, now: Instant = Instant.now(), zone: ZoneId = ZoneId.systemDefault()): String? {
    if (at == null) return null
    val date = at.atZone(zone)
    return if (date.toLocalDate() == now.atZone(zone).toLocalDate()) {
        val pattern = DateFormat.getBestDateTimePattern(locale, if (is24Hour) "Hm" else "hma")
        "Last checked today at ${DateTimeFormatter.ofPattern(pattern, locale).format(date)}"
    } else {
        "Last checked ${shortDate(at, locale, now, zone)}"
    }
}

/** Month and day, and the year too when it isn't this one. */
internal fun shortDate(at: Instant, locale: Locale, now: Instant = Instant.now(), zone: ZoneId = ZoneId.systemDefault()): String {
    val date = at.atZone(zone)
    val skeleton = if (date.year == now.atZone(zone).year) "MMMd" else "yMMMd"
    return DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, skeleton), locale).format(date)
}

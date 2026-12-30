package com.app.newspaperss.ui.today

import android.content.ClipboardManager
import android.content.ClipData
import com.app.newspaperss.ui.components.LocalClock
import com.app.newspaperss.ui.edition.articlesAndMinutes
import com.app.newspaperss.ui.edition.minutesLabel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.semantics.heading
import android.content.ActivityNotFoundException
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.testTag
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.app.newspaperss.data.EditionArticleEntity
import com.app.newspaperss.data.EditionEntity
import com.app.newspaperss.data.EditionFinish
import com.app.newspaperss.data.EditionStatus
import com.app.newspaperss.ui.edition.COULD_NOT_BE_MADE
import com.app.newspaperss.ui.edition.finishLabel
import com.app.newspaperss.ui.edition.finishShown
import androidx.compose.ui.platform.LocalView
import androidx.compose.runtime.LaunchedEffect
import com.app.newspaperss.edition.EditionBuilder
import com.app.newspaperss.delivery.EditionEmail
import com.app.newspaperss.delivery.EditionIntents
import com.app.newspaperss.delivery.KindleSend
import com.app.newspaperss.ui.edition.KindleNote
import com.app.newspaperss.ui.edition.MarkNotSentDialog
import com.app.newspaperss.ui.edition.MarkAsSentLine
import com.app.newspaperss.ui.edition.MoreAction
import com.app.newspaperss.ui.edition.NextStepButton
import com.app.newspaperss.ui.edition.editionChoices
import com.app.newspaperss.ui.edition.rememberKindleApp
import com.app.newspaperss.ui.edition.startKindle
import com.app.newspaperss.DebugUpdates
import com.app.newspaperss.InstallTap
import com.app.newspaperss.SelfUpdate
import com.app.newspaperss.unknownAppsSettings
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import com.app.newspaperss.ui.components.openInBrowser
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/**
 * A live build's line about a newer one: on its way, ready to install, or waiting for "Install
 * unknown apps". The browser link is the fallback whenever installing it here can't happen.
 */
@Composable
private fun NewerBuildLine(newerBuild: Int?, selfUpdate: SelfUpdate, onInstall: suspend () -> InstallTap) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val download = {
        val link = DebugUpdates.downloadFor(android.os.Build.SUPPORTED_ABIS)
        if (!openInBrowser(context, link)) {
            context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("Download link", link))
            Toast.makeText(context, "No browser here. The download link is copied", Toast.LENGTH_LONG).show()
        }
    }
    val modifier = Modifier.padding(bottom = 8.dp)
    @Composable
    fun Line(text: String, onClick: () -> Unit) = TextButton(onClick = onClick, modifier = modifier) { Text(text, textAlign = TextAlign.Center) }
    when (selfUpdate) {
        is SelfUpdate.Downloading -> if (selfUpdate.waitingForWifi) {
            Line("Test build ${selfUpdate.build} downloads on Wi-Fi. Download it now", download)
        } else {
            Text("Downloading test build ${selfUpdate.build}", style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center, modifier = modifier)
        }
        is SelfUpdate.Ready -> Line("Test build ${selfUpdate.build} is ready. Install it") {
            scope.launch {
                when (val tap = onInstall()) {
                    InstallTap.Started -> {}
                    is InstallTap.Waiting -> Toast.makeText(context, tap.reason, Toast.LENGTH_LONG).show()
                    InstallTap.Unavailable -> download()
                }
            }
        }
        is SelfUpdate.NeedsPermission -> Line("Test build ${selfUpdate.build} is ready. Allow installing it") {
            if (runCatching { context.startActivity(unknownAppsSettings(context)) }.isFailure) download()
        }
        is SelfUpdate.NewKey -> Line("Test builds have a new key. Uninstall this one, then download the newest", download)
        SelfUpdate.None -> newerBuild?.let { Line("Test build $it is out. Download it", download) }
    }
}

@Composable
fun TodayScreen(
    viewModel: TodayViewModel,
    today: LocalDate = LocalDate.now(LocalClock.current),
    newerBuild: Int? = null,
    /** On a live (debug) build, how far it is with installing [newerBuild] itself. */
    selfUpdate: SelfUpdate = SelfUpdate.None,
    onInstall: suspend () -> InstallTap = { InstallTap.Unavailable },
    onOpenEdition: (Long) -> Unit = {},
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    fun launch(intent: android.content.Intent): Boolean = try {
        context.startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, "No reading app on this phone can open the edition. Try Send instead.", Toast.LENGTH_LONG).show()
        false
    }
    val editions = state.editions.orEmpty()
    val latest = editions.firstOrNull()
    // Remembered here, not in the panel, which moves below the card once an edition is ready.
    val announcer = remember { BuildAnnouncer() }
    val savingToFolder by viewModel.savingToFolder.collectAsStateWithLifecycle()
    LazyColumn(Modifier.fillMaxWidth().padding(horizontal = 20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        // Keyed, so an item keeps its state when others come and go above it: the build panel's
        // status line has to stay the same node for TalkBack to announce its changes.
        item(key = "masthead") { Masthead(today, Modifier.padding(top = 24.dp, bottom = 16.dp)) }
        if (newerBuild != null || selfUpdate != SelfUpdate.None) {
            item(key = "newerBuild") { NewerBuildLine(newerBuild, selfUpdate, onInstall) }
        }
        state.next?.let { next ->
            item(key = "next") { Text("Next edition: $next", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(bottom = 8.dp)) }
        }
        if (state.starredWaiting > 0) {
            item(key = "starred") {
                // Right after a build, these are exactly the stars that didn't fit. The glyph is
                // decoration, so TalkBack reads only the words.
                val words = if (state.starredWaiting == 1) "1 starred article is waiting for your next edition" else "${state.starredWaiting} starred articles are waiting for your next edition"
                Text(
                    "★ $words",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(bottom = 8.dp).clearAndSetSemantics { contentDescription = words },
                )
            }
        }
        if (state.editions != null && latest == null && state.build == BuildState.Idle) {
            item(key = "firstPrompt") {
                Text(
                    if (state.next != null) "Your first edition arrives on schedule. Or make one now." else "Make your first edition whenever you're ready.",
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(vertical = 16.dp),
                )
            }
        }
        // A ready edition waiting to be sent comes first; making another is secondary. One that
        // finished on the phone isn't waiting: Today moves on as after a send.
        val latestFinish = latest?.let { finishShown(it, state.finished[it.id]) }
        val readyWaiting = latest?.status == EditionStatus.READY && latestFinish == null
        // A filled button only when there's no edition yet: once one is made, another is optional.
        // A failed edition's card has its own Try again, and a ready one's Send comes before a retry.
        // One released as not sent wasn't a failure: making another is offered as after a sent one.
        val make = when {
            latest == null -> MakeButton.PRIMARY
            latest.status == EditionStatus.FAILED && !EditionBuilder.released(latest) -> MakeButton.NONE
            readyWaiting -> MakeButton.ANOTHER
            state.build is BuildState.Failed -> MakeButton.RETRY
            else -> MakeButton.ANOTHER
        }
        // A build that failed making an edition leaves its reason on the card too; the status line
        // keeps it, so TalkBack announces it, and the card doesn't say it again.
        val saidAbove = (state.build as? BuildState.Failed)?.reason
        // The same key in both places: only one exists at a time, and it moves rather than restarts.
        if (!readyWaiting) item(key = "build") { BuildPanel(state.build, announcer, make, hadOne = latest != null, onMake = viewModel::makeOneNow) }
        if (latest != null) {
            item(key = "latest") {
                // From the articles that came with the edition, so it's there whenever Send can be tapped:
                // the mail app has to open while the screen is still in front, with no load to wait for.
                val emailBody = remember(latest.title, state.latestArticles) { EditionEmail.body(latest.title, state.latestArticles) }
                val hasFile = remember(latest.fileName, latest.status) { viewModel.fileOf(latest) != null }
                LatestEdition(
                    latest,
                    finish = latestFinish,
                    articles = state.latestArticles,
                    first = editions.size == 1,
                    saidAbove = saidAbove,
                    deviceName = state.deviceName,
                    preferOpen = state.preferOpen,
                    offerOpen = state.offerOpen,
                    kindleReader = state.kindleReader,
                    hasFile = hasFile,
                    sentToKindle = state.sentToKindle[latest.id],
                    // Only when Send opens the mail app itself; otherwise it's the share sheet, as usual.
                    emailsKindle = state.kindleEmail?.let { remember(it) { EditionIntents.mailAppFor(context, it) } } != null,
                    onRetry = viewModel::makeOneNow,
                    onDetails = { onOpenEdition(latest.id) },
                    onSend = {
                        viewModel.fileOf(latest)?.let {
                            EditionIntents.launchSend(context, it, latest.title, latest.id, state.kindleEmail, emailBody) { viewModel.markEmailed(latest.id) }
                        }
                    },
                    onOpen = {
                        viewModel.fileOf(latest)?.let {
                            // Reading here is how an edition reaches a Boox.
                            if (launch(EditionIntents.open(context, it)) && state.preferOpen) viewModel.markSent(latest)
                        }
                    },
                    onSendAnotherWay = {
                        viewModel.fileOf(latest)?.let { EditionIntents.launchSend(context, it, latest.title, latest.id, kindleEmail = null) {} }
                    },
                    onSent = { viewModel.markSent(latest) },
                    onNotSent = { viewModel.markNotSent(latest.id) },
                    folderRetry = latest.folderError?.takeIf { state.savesToFolder && latest.status == EditionStatus.READY }
                        ?.let { FolderRetry(it, savingToFolder) { viewModel.saveToFolderAgain(latest.id) } },
                )
            }
        }
        if (readyWaiting) item(key = "build") { BuildPanel(state.build, announcer, make, hadOne = latest != null, onMake = viewModel::makeOneNow) }
        // Below the latest edition in every state, so it doesn't jump when the build panel moves.
        if (make == MakeButton.ANOTHER && !isRunning(state.build)) {
            item(key = "another") { TextButton(onClick = viewModel::makeOneNow, modifier = Modifier.padding(top = 8.dp)) { Text("Make another edition") } }
        }
        if (editions.size > 1) {
            item(key = "earlier") {
                Text(
                    "Earlier editions",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.fillMaxWidth().padding(top = 24.dp, bottom = 8.dp).semantics { heading() },
                )
            }
            items(editions.drop(1), key = { it.id }) { edition ->
                EditionRow(edition, state.finished[edition.id], onClick = { onOpenEdition(edition.id) })
                HorizontalDivider()
            }
        }
    }
}

@Composable
fun Masthead(date: LocalDate, modifier: Modifier = Modifier) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text("NewspapeRSS", style = MaterialTheme.typography.displaySmall)
        HorizontalDivider(Modifier.padding(vertical = 4.dp), thickness = 2.dp)
        Text(date.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.FULL)), style = MaterialTheme.typography.labelLarge)
        HorizontalDivider(Modifier.padding(vertical = 4.dp))
    }
}

/** An edition's copy to the reader's folder failed: why, and the way to try again. */
internal class FolderRetry(val error: String, val saving: Boolean, val onAgain: () -> Unit)

internal const val SAVE_TO_FOLDER_AGAIN = "Save to folder again"

/** As a failed build shows its reason and Try again. Nothing retries by itself: the reader may be offline, or need to pick the folder again. */
@Composable
internal fun FolderSaveFailed(retry: FolderRetry, modifier: Modifier = Modifier) {
    Column(modifier) {
        // Polite: a second try that fails for another reason is said, as a build's failure is.
        Text(retry.error, color = MaterialTheme.colorScheme.error, modifier = Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite })
        OutlinedButton(onClick = retry.onAgain, enabled = !retry.saving, modifier = Modifier.padding(top = 8.dp)) {
            Text(if (retry.saving) "Saving…" else SAVE_TO_FOLDER_AGAIN)
        }
    }
}

internal const val BUILD_STATUS = "buildStatus"
internal const val BUILD_PANEL = "buildPanel"

private fun isRunning(build: BuildState) =
    build == BuildState.Syncing || build == BuildState.WaitingForNetwork || build is BuildState.Retrying || build is BuildState.Fetching

private enum class MakeButton { PRIMARY, RETRY, ANOTHER, NONE }

/**
 * What the build status has seen while Today was up. A plain holder, not state: it only has to be
 * right when the status line is next composed, which a build's every change causes.
 */
private class BuildAnnouncer {
    /** A build ran while the screen was up; until then a result is an old one WorkManager kept. */
    var sawRunning = false
    /** That build then finished successfully. */
    var finished = false

    fun update(build: BuildState) {
        val running = isRunning(build)
        if (running) finished = false
        else if (sawRunning && build == BuildState.Idle) finished = true
        if (running) sawRunning = true
    }
}

@Composable
private fun BuildPanel(build: BuildState, announcer: BuildAnnouncer, make: MakeButton, hadOne: Boolean, onMake: () -> Unit) {
    val running = isRunning(build)
    val zone = LocalClock.current.zone
    // Announced only once a build has run while this screen was up: a failure WorkManager still
    // remembers from earlier would otherwise be read out every time Today opens.
    announcer.update(build)
    val status = when (build) {
        BuildState.Syncing -> "Checking your sources for new articles…"
        BuildState.WaitingForNetwork -> "Waiting for an internet connection…"
        is BuildState.Retrying -> "Couldn't read your sources. Trying again at ${timeOf(build.atMillis, zone)}."
        is BuildState.Fetching -> "Making your edition"
        // A finished state once there's been an edition, rather than an empty one.
        BuildState.NothingNew -> if (hadOne) "Nothing new since your last edition. Check back later." else "Nothing new to read yet. Add sources, or check back later."
        is BuildState.Failed -> build.reason
        BuildState.Idle -> if (announcer.finished) "Your edition is ready." else ""
    }
    // With nothing to say and no button, the panel takes no room: above a sent edition's card it
    // would be a blank band two lines tall.
    val quiet = status.isEmpty() && !running && make != MakeButton.PRIMARY && make != MakeButton.RETRY
    Column(Modifier.fillMaxWidth().testTag(BUILD_PANEL).padding(vertical = if (quiet) 0.dp else 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        // One status line, always composed, whose text changes: TalkBack announces a change to a
        // live region, not one appearing. Stepped text rather than a spinner, which smears on e-ink.
        Text(
            status,
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.bodyMedium,
            modifier = (if (quiet) Modifier.height(0.dp) else Modifier.padding(top = 8.dp))
                .testTag(BUILD_STATUS).semantics { if (announcer.sawRunning) liveRegion = LiveRegionMode.Polite },
        )
        // Outside the live region, or TalkBack would read every count. Kept while syncing too, so
        // the page doesn't shift by a line (an extra refresh on e-ink) when fetching starts.
        if (running) {
            Text(
                (build as? BuildState.Fetching)?.done?.let { if (it == 1) "1 article so far" else "$it articles so far" }.orEmpty(),
                style = MaterialTheme.typography.bodySmall,
            )
        }
        // Below the status, so a failure or "nothing new" reads before the button that answers it.
        if (!running) {
            val top = Modifier.padding(top = 8.dp)
            when (make) {
                MakeButton.PRIMARY -> Button(onClick = onMake, modifier = top) { Text("Make an edition now") }
                MakeButton.RETRY -> OutlinedButton(onClick = onMake, modifier = top) { Text("Try again") }
                MakeButton.ANOTHER, MakeButton.NONE -> {}
            }
        }
    }
}

@Composable
private fun LatestEdition(
    edition: EditionEntity,
    finish: EditionFinish?,
    articles: List<EditionArticleEntity>,
    first: Boolean,
    saidAbove: String?,
    deviceName: String,
    preferOpen: Boolean,
    offerOpen: Boolean,
    kindleReader: Boolean,
    hasFile: Boolean,
    sentToKindle: KindleSend?,
    emailsKindle: Boolean,
    onRetry: () -> Unit,
    onDetails: () -> Unit,
    onSend: () -> Unit,
    onOpen: () -> Unit,
    onSendAnotherWay: () -> Unit,
    onSent: () -> Unit,
    onNotSent: () -> Unit,
    folderRetry: FolderRetry? = null,
) {
    val context = LocalContext.current
    val kindleApp = rememberKindleApp()
    val choices = editionChoices(
        edition.status, preferOpen, offerOpen, kindleReader, emailsKindle,
        kindleAppInstalled = kindleApp.value != null, hasFile = hasFile, finished = finish != null,
        released = EditionBuilder.released(edition),
    )
    // The card's own words change with nothing tapped on it (Listen heard the last article), and
    // it's one TalkBack stop that a live region would have read out whole.
    val view = LocalView.current
    var saidFor by remember(edition.id) { mutableStateOf(finish) }
    LaunchedEffect(finish) {
        if (finish != null && finish != saidFor) view.announceForAccessibility("${edition.title}: ${finishLabel(finish)}")
        saidFor = finish
    }
    // An outline as well as the tint, which is almost white on e-ink. The whole card opens the
    // edition; the buttons inside it take their own taps.
    Card(
        Modifier.fillMaxWidth().padding(top = 16.dp).clip(CardDefaults.shape).clickable(onClickLabel = "See what's inside", onClick = onDetails),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(16.dp)) {
            val sent = edition.status == EditionStatus.DELIVERED
            Row {
                Column(Modifier.weight(1f)) {
                    Text(edition.title, style = MaterialTheme.typography.headlineSmall)
                    // An empty failed edition's summary is just "Couldn't be made", which its error already says.
                    if (!(edition.status == EditionStatus.FAILED && edition.articleCount == 0 && edition.error != null && edition.error != saidAbove)) {
                        Text(summary(edition, finish), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 4.dp))
                    }
                }
                // Pulled into the card's padding, so the glyph lines up with the card's edge while
                // the touch target stays 48dp.
                if (choices.more.isNotEmpty()) {
                    EditionMenu(edition.title, choices.more, Modifier.offset(x = 12.dp, y = (-12).dp), onNotSent) { action ->
                        when (action) {
                            MoreAction.SEND, MoreAction.SEND_AGAIN -> onSend()
                            MoreAction.SEND_ANOTHER_WAY -> onSendAnotherWay()
                            MoreAction.OPEN_HERE, MoreAction.READ -> onOpen()
                            MoreAction.OPEN_KINDLE_APP -> startKindle(context, kindleApp)
                            MoreAction.MARK_SENT -> onSent()
                            MoreAction.MARK_NOT_SENT -> {}
                        }
                    }
                }
            }
            // Only for an edition that is or was on its way: a failed one's articles go back to wait.
            // The card itself opens the contents; a card with no button says so in its last line.
            // One finished on the phone and let go since is as it was while it was ready.
            if (edition.status == EditionStatus.READY || sent || finish != null) Headlines(articles, linkLast = choices.next == null)
            when (edition.status) {
                // Finished, it's as a sent one: nothing waits on the card, and the rest is in ⋮.
                EditionStatus.READY -> if (finish == null) {
                    if (first) {
                        Text(
                            if (preferOpen) "Your first edition is ready. Tap Read to start reading."
                            else "Your first edition is ready. Tap Send to put it on your $deviceName.",
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier.padding(top = 12.dp),
                        )
                    }
                    // Above Send: it says why an edition that saves itself is still here.
                    if (hasFile) folderRetry?.let { FolderSaveFailed(it, Modifier.padding(top = 12.dp)) }
                    choices.next?.let { NextStepButton(it, enabled = hasFile, onSend, onOpen, Modifier.padding(top = 12.dp)) }
                    // Says why Send is greyed out, as the edition's page does.
                    if (!hasFile) {
                        Text(
                            "This edition's file has been deleted, so it can't be sent.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(top = 8.dp).semantics(mergeDescendants = true) {},
                        )
                    }
                    MarkAsSentLine(preferOpen, onSent, Modifier.padding(top = 4.dp))
                }
                EditionStatus.DELIVERED -> {
                    sentToKindle?.let { KindleNote(it) }
                    // What's next is reading it: here on a Boox. Everyone else reads it on their e-reader;
                    // sending again and the Kindle app are rare, so they're in ⋮.
                    choices.next?.let { NextStepButton(it, enabled = hasFile, onSend, onOpen, Modifier.padding(top = 12.dp)) }
                }
                EditionStatus.FAILED -> if (finish == null) {
                    val error = edition.error ?: "This edition couldn't be made."
                    // Its own stop too, so it's read just before the button that answers it.
                    if (error != saidAbove) Text(error, color = failureColor(edition), modifier = Modifier.padding(top = 8.dp).semantics(mergeDescendants = true) {})
                    // Released as not sent, it offers what its page does while its book is here. Not
                    // greyed out while one is made: the card is then the edition being made.
                    if (EditionBuilder.released(edition)) {
                        if (hasFile) {
                            MarkAsSentLine(preferOpen, onSent, Modifier.padding(top = 4.dp))
                        } else {
                            Text(
                                "This edition's file has been deleted, so it can't be sent or opened.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.padding(top = 8.dp).semantics(mergeDescendants = true) {},
                            )
                        }
                    } else {
                        OutlinedButton(onClick = onRetry, modifier = Modifier.padding(top = 8.dp)) { Text("Try again") }
                    }
                }
                EditionStatus.BUILDING, EditionStatus.DELETED -> {}
            }
        }
    }
}

/** The edition's first [SHOWN] articles in the book's order, as its contents page opens, and how many more. */
@Composable
private fun Headlines(articles: List<EditionArticleEntity>, linkLast: Boolean) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    articles.take(SHOWN).forEach { article ->
        Column(Modifier.padding(top = 10.dp)) {
            // TalkBack reads the star as "Starred", not the glyph.
            Text(
                if (article.starred) "★ ${article.sourceTitle}" else article.sourceTitle,
                style = MaterialTheme.typography.labelMedium,
                color = muted,
                modifier = Modifier.clearAndSetSemantics { contentDescription = if (article.starred) "Starred, ${article.sourceTitle}" else article.sourceTitle },
            )
            Row(verticalAlignment = Alignment.Bottom) {
                Text(article.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Text(minutesLabel(article.minutes), style = MaterialTheme.typography.bodySmall, color = muted, modifier = Modifier.padding(start = 12.dp))
            }
        }
    }
    val more = articles.size - SHOWN
    // A card with no button ends in a link-coloured line, so the card's own tap has something to show it.
    val last = when {
        linkLast && more > 0 -> "and $more more ›"
        linkLast && articles.isNotEmpty() -> "See what's inside ›"
        more > 0 -> "and $more more"
        else -> null
    }
    last?.let {
        Text(
            it,
            style = MaterialTheme.typography.bodyMedium,
            color = if (linkLast) MaterialTheme.colorScheme.primary else muted,
            // TalkBack reads the words, not the arrow.
            modifier = Modifier.padding(top = 10.dp).semantics { contentDescription = it.removeSuffix(" ›") },
        )
    }
}

private const val SHOWN = 3


/** The card's rare actions; Mark as not sent asks first. */
@Composable
private fun EditionMenu(title: String, actions: List<MoreAction>, modifier: Modifier, onNotSent: () -> Unit, onAction: (MoreAction) -> Unit) {
    var open by remember { mutableStateOf(false) }
    // Keyed by the edition: a newer one can take its place on Today while the dialog is open.
    var asking by rememberSaveable(title) { mutableStateOf(false) }
    Box(modifier) {
        IconButton(onClick = { open = true }) { Icon(Icons.Default.MoreVert, contentDescription = "More options for $title") }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            actions.forEach { action ->
                DropdownMenuItem(text = { Text(action.label) }, onClick = {
                    open = false
                    if (action == MoreAction.MARK_NOT_SENT) asking = true else onAction(action)
                })
            }
        }
    }
    if (asking) MarkNotSentDialog(title, onDismiss = { asking = false }, onConfirm = onNotSent)
}

@Composable
private fun EditionRow(edition: EditionEntity, finish: EditionFinish?, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth().clickable(onClickLabel = "See what's inside", onClick = onClick).padding(vertical = 12.dp)) {
        Text(edition.title, style = MaterialTheme.typography.titleMedium)
        Text(summary(edition, finish), style = MaterialTheme.typography.bodySmall)
    }
}

/**
 * No date: the title has it, for when the edition is due rather than when it was made.
 *
 * @param finish how a ready edition finished by itself, if it has.
 */
internal fun summary(edition: EditionEntity, finish: EditionFinish? = null): String {
    val finished = finishShown(edition, finish)?.let { finishLabel(it).replaceFirstChar(Char::lowercase) }
    val status = when (edition.status) {
        EditionStatus.READY -> finished ?: "ready to send"
        EditionStatus.DELIVERED -> "sent"
        EditionStatus.FAILED -> finished ?: if (EditionBuilder.released(edition)) "not sent" else COULD_NOT_BE_MADE.replaceFirstChar(Char::lowercase)
        EditionStatus.BUILDING -> "being made"
        EditionStatus.DELETED -> "deleted"
    }
    if (edition.articleCount == 0) return status.replaceFirstChar { it.uppercase() }
    return "${articlesAndMinutes(edition.articleCount, edition.minutes)} · $status"
}

/** Red for a failure; an edition that simply wasn't sent in time isn't one. */
@Composable
internal fun failureColor(edition: EditionEntity) =
    if (EditionBuilder.released(edition)) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error

private fun timeOf(epochMillis: Long, zone: java.time.ZoneId): String =
    java.time.Instant.ofEpochMilli(epochMillis).atZone(zone).toLocalTime()
        .format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT))

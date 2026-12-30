package com.app.newspaperss.ui.edition

import com.app.newspaperss.ui.today.FolderSaveFailed
import com.app.newspaperss.ui.today.FolderRetry
import android.content.ActivityNotFoundException
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.app.newspaperss.data.ArticleState
import com.app.newspaperss.data.waiting
import com.app.newspaperss.data.EditionContent
import com.app.newspaperss.data.EditionEntity
import com.app.newspaperss.data.EditionFinish
import com.app.newspaperss.data.EditionStatus
import com.app.newspaperss.delivery.EditionEmail
import com.app.newspaperss.delivery.EditionIntents
import com.app.newspaperss.delivery.FolderDelivery
import com.app.newspaperss.delivery.KindleSend
import com.app.newspaperss.edition.EditionBuilder
import com.app.newspaperss.listen.EpisodeAfter
import com.app.newspaperss.listen.Listening
import com.app.newspaperss.settings.KindleEmail
import com.app.newspaperss.ui.components.ArticleRowFrame
import com.app.newspaperss.ui.components.BUILDING_NOTE
import com.app.newspaperss.ui.components.EpisodeLabelTag
import com.app.newspaperss.ui.components.LocalClock
import com.app.newspaperss.ui.components.DoneToggle
import com.app.newspaperss.ui.components.showWhileStarted
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.app.newspaperss.ui.components.endingLine
import com.app.newspaperss.data.reachedReader
import com.app.newspaperss.data.sentInEdition
import com.app.newspaperss.ui.components.StarToggle
import com.app.newspaperss.ui.components.episodeLabel
import com.app.newspaperss.ui.listen.ListenButton
import com.app.newspaperss.ui.listen.PodcastLine
import com.app.newspaperss.ui.today.failureColor
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/**
 * @param preferOpen the reader reads on this device (a Boox), so opening an edition delivers it.
 * @param offerOpen false for a Kindle or Kobo, whose reader sends the book rather than opening it here.
 * @param kindleReader a sent edition offers to open the Kindle app, where it shows up.
 * @param kindleEmail Send emails the edition to this Kindle address rather than sharing it.
 * @param listening offers to read the edition aloud; null leaves Listen out.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditionDetailScreen(
    viewModel: EditionDetailViewModel,
    onBack: () -> Unit,
    onReadArticle: (position: Int) -> Unit = {},
    preferOpen: Boolean = false,
    offerOpen: Boolean = true,
    kindleReader: Boolean = false,
    kindleEmail: KindleEmail? = null,
    listening: Listening? = null,
    onOpenPlayer: () -> Unit = {},
    /** Plays an episode after the edition, from where it was left. */
    onPlayEpisode: (EpisodeAfter) -> Unit = {},
    /** Where articles being read were left, for their rows; null says nothing of it. */
    readingPlaces: ReadingPlaces? = null,
) {
    val places = readingPlaces?.places?.collectAsStateWithLifecycle()?.value.orEmpty()
    val detail by viewModel.detail.collectAsStateWithLifecycle()
    val episodes by viewModel.episodes.collectAsStateWithLifecycle()
    val building by viewModel.building.collectAsStateWithLifecycle()
    val savesToFolder by viewModel.savesToFolder.collectAsStateWithLifecycle()
    val savingToFolder by viewModel.savingToFolder.collectAsStateWithLifecycle()
    val sentToKindle by viewModel.sentToKindle.collectAsStateWithLifecycle()
    val context = LocalContext.current
    fun launch(intent: Intent): Boolean = try {
        context.startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, "No reading app on this phone can open the edition. Try Send instead.", Toast.LENGTH_LONG).show()
        false
    }

    fun send() {
        val current = detail ?: return
        val edition = current.edition ?: return
        current.file?.let {
            val body = kindleEmail?.let { EditionEmail.body(edition.title, current.contents.map(EditionContent::entry)) }
            EditionIntents.launchSend(context, it, edition.title, edition.id, kindleEmail, body, onMailAppOpened = viewModel::markEmailed)
        }
    }

    fun open() {
        detail?.file?.let { if (launch(EditionIntents.open(context, it)) && preferOpen) viewModel.markSent() }
    }

    fun sendAnotherWay() {
        val current = detail ?: return
        val edition = current.edition ?: return
        current.file?.let { EditionIntents.launchSend(context, it, edition.title, edition.id, kindleEmail = null) {} }
    }

    val saveTo = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(EditionIntents.EPUB_MIME)) { uri ->
        if (uri != null) viewModel.saveCopy(context.contentResolver, uri)
    }
    val copied by viewModel.copied.collectAsStateWithLifecycle()
    LaunchedEffect(copied) {
        copied?.let {
            Toast.makeText(context, it, Toast.LENGTH_SHORT).show()
            viewModel.copySaid()
        }
    }

    val kindleApp = rememberKindleApp()
    val emailsKindle = kindleEmail?.let { remember(it) { EditionIntents.mailAppFor(context, it) } } != null
    val choices = detail?.edition?.let {
        editionChoices(
            it.status, preferOpen, offerOpen, kindleReader, emailsKindle,
            kindleAppInstalled = kindleApp.value != null, hasFile = detail?.file != null, finished = detail?.finish != null,
            released = EditionBuilder.released(it),
        )
    }

    var markingNotSent by rememberSaveable { mutableStateOf(false) }
    detail?.edition?.takeIf { markingNotSent }?.let { edition ->
        MarkNotSentDialog(edition.title, onDismiss = { markingNotSent = false }, onConfirm = viewModel::markNotSent)
    }

    val snackbar = remember { SnackbarHostState() }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val notice by viewModel.notice.collectAsStateWithLifecycle()
    LaunchedEffect(notice) {
        val text = notice ?: return@LaunchedEffect
        try {
            // Long: on e-ink the reader may not see it straight away.
            snackbar.showWhileStarted(lifecycle, text, duration = SnackbarDuration.Long)
        } finally {
            viewModel.noticeShown()
        }
    }

    val saidBySnackbar by viewModel.saidBySnackbar.collectAsStateWithLifecycle()
    val finishedNotice by viewModel.finishedNotice.collectAsStateWithLifecycle()
    LaunchedEffect(finishedNotice) {
        // Null once the tap can't be undone any more (the edition sent, the article marked again):
        // that cancels this, and the snackbar goes with it.
        val said = finishedNotice ?: return@LaunchedEffect
        // Ended however the snackbar goes, so a stale Undo never comes back; the marks still do it.
        try {
            val result = snackbar.showWhileStarted(lifecycle, said.text, actionLabel = "Undo", duration = SnackbarDuration.Long)
            if (result == SnackbarResult.ActionPerformed) viewModel.undoFinish(said)
        } finally {
            viewModel.finishedNoticeEnded(said)
        }
    }

    val deleted by viewModel.deleted.collectAsStateWithLifecycle()
    LaunchedEffect(deleted) { if (deleted) onBack() }
    var deleting by rememberSaveable { mutableStateOf(false) }
    detail?.edition?.takeIf { deleting }?.let { edition ->
        AlertDialog(
            onDismissRequest = { deleting = false },
            title = { Text("Delete ${edition.title}?") },
            text = {
                Text(
                    when (edition.status) {
                        EditionStatus.READY -> if (detail?.finish != null) "It hasn't been sent, and nothing in it is left for your next edition."
                        else "It hasn't been sent, so its articles go into your next edition."
                        // Read on this device, the copy is the app's own file: deleting takes the book away.
                        EditionStatus.DELIVERED -> if (preferOpen) "Its articles won't come back. This removes the book from this device."
                        else "Its articles won't come back. The copy on your e-reader stays."
                        else -> "The file on this phone is deleted too."
                    },
                )
            },
            confirmButton = { TextButton(onClick = { deleting = false; viewModel.delete() }) { Text("Delete edition") } },
            dismissButton = { TextButton(onClick = { deleting = false }) { Text("Keep") } },
        )
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = { Text("Edition") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") } },
                actions = {
                    val status = detail?.edition?.status
                    // Rare and destructive, so in a menu rather than a button of its own, where a slow
                    // e-ink refresh makes a mis-tap easy. A sent edition's rare actions go here too,
                    // as on Today's card.
                    if (status != null && status != EditionStatus.BUILDING) {
                        var menu by remember { mutableStateOf(false) }
                        Box {
                            IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, contentDescription = "More options") }
                            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                // The same as Today's card's menu, then Delete.
                                choices?.more.orEmpty().forEach { action ->
                                    // One let go waits while an edition is being made, which may be taking its
                                    // articles, as the line under a not-sent one's status does.
                                    val waiting = (action == MoreAction.MARK_SENT || action == MoreAction.SEND) && building && detail?.edition?.let(EditionBuilder::released) == true
                                    DropdownMenuItem(enabled = !waiting, text = {
                                        Column {
                                            Text(action.label)
                                            if (waiting) Text(MARK_SENT_WAITING, style = MaterialTheme.typography.bodySmall)
                                        }
                                    }, onClick = {
                                        menu = false
                                        when (action) {
                                            MoreAction.SEND, MoreAction.SEND_AGAIN -> send()
                                            MoreAction.SEND_ANOTHER_WAY -> sendAnotherWay()
                                            MoreAction.OPEN_HERE, MoreAction.READ -> open()
                                            MoreAction.OPEN_KINDLE_APP -> startKindle(context, kindleApp)
                                            MoreAction.MARK_SENT -> viewModel.markSent()
                                            MoreAction.MARK_NOT_SENT -> markingNotSent = true
                                        }
                                    })
                                }
                                // Android's share sheet often offers no Files target, so Send another way can't keep the book.
                                detail?.takeIf { it.file != null }?.edition?.let { edition ->
                                    DropdownMenuItem(text = { Text("Save a copy…") }, onClick = {
                                        menu = false
                                        // Some e-readers have no save dialog at all.
                                        try {
                                            saveTo.launch(FolderDelivery.fileName(edition.title))
                                        } catch (_: ActivityNotFoundException) {
                                            Toast.makeText(context, "This device has no way to pick where to save a file. Try Send another way.", Toast.LENGTH_LONG).show()
                                        }
                                    })
                                }
                                DropdownMenuItem(text = { Text("Delete edition") }, onClick = { menu = false; deleting = true })
                            }
                        }
                    }
                },
            )
        },
    ) { padding ->
        val current = detail ?: return@Scaffold
        val edition = current.edition
        if (edition == null) {
            Text("This edition has been deleted.", modifier = Modifier.padding(padding).padding(24.dp))
            return@Scaffold
        }
        // Any edition whose book is still here, a ready one, a sent one or one released as not sent:
        // it may have been read aloud part way before a newer one came.
        val readable = edition.status == EditionStatus.READY || edition.status == EditionStatus.DELIVERED ||
            EditionBuilder.released(edition)
        val listenable = listening?.takeIf { current.file != null && current.contents.isNotEmpty() && readable }
        val minutes = current.contents.sortedBy { it.entry.position }.map { it.entry.minutes }
        LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(bottom = 24.dp)) {
            item {
                Header(
                    edition,
                    finish = current.finish,
                    saidBySnackbar = saidBySnackbar,
                    fileMissing = current.file == null,
                    building = building,
                    sentToKindle = sentToKindle,
                    next = choices?.next,
                    preferOpen = preferOpen,
                    onSend = ::send,
                    onOpen = ::open,
                    onSent = viewModel::markSent,
                    folderRetry = edition.folderError?.takeIf { savesToFolder && edition.status == EditionStatus.READY }
                        ?.let { FolderRetry(it, savingToFolder, viewModel::saveToFolderAgain) },
                    listen = listenable?.let { l ->
                        { modifier: Modifier -> ListenButton(l, edition.id, minutes, onOpenPlayer, modifier) }
                    },
                )
            }
            listenable?.podcasts?.let { podcasts ->
                item { PodcastLine(podcasts, edition.id, minutes, Modifier.padding(horizontal = 16.dp).padding(top = 8.dp)) }
            }
            if (current.contents.isNotEmpty()) {
                item {
                    Text("Contents", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 24.dp).semantics { heading() })
                }
                if (current.contents.any(current::canStar)) {
                    item {
                        Text(
                            "Didn't get to one? Tap ☆ to bring it back.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp).semantics {
                                contentDescription = "Didn't get to one? Tap the star to bring it back."
                            },
                        )
                        if (building) {
                            Text(BUILDING_NOTE, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
                        }
                    }
                }
            }
            val anyStar = current.contents.any(current::canStar)
            items(current.contents, key = { it.entry.id }) { content ->
                val articleId = content.entry.articleId
                ContentRow(
                    content,
                    canStar = current.canStar(content),
                    starred = current.isStarred(content),
                    onStar = { if (articleId != null) viewModel.setStarred(articleId, it) },
                    building = building,
                    reserveStar = anyStar,
                    onOpen = if (current.file != null) { { onReadArticle(content.entry.position) } } else null,
                    editionSent = current.edition?.status == EditionStatus.DELIVERED,
                    onToggleDone = if (articleId != null && content.state != null) { { viewModel.toggleDone(articleId) } } else null,
                    place = articleId?.let(places::get),
                )
                HorizontalDivider()
            }
            if (episodes.isNotEmpty() && listenable != null) {
                item {
                    Text("After the edition", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 24.dp).semantics { heading() })
                    Text(
                        "Episodes Listen plays once the edition is over. Tap one to play it now; each keeps its own place.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                }
                items(episodes, key = { "episode-${it.page}" }) { episode ->
                    EpisodeRow(episode, onPlay = { onPlayEpisode(episode) })
                    HorizontalDivider()
                }
            }
        }
    }
}

@Composable
private fun Header(
    edition: EditionEntity,
    finish: EditionFinish?,
    saidBySnackbar: EditionFinish?,
    fileMissing: Boolean,
    building: Boolean,
    sentToKindle: KindleSend?,
    next: NextStep?,
    preferOpen: Boolean,
    onSend: () -> Unit,
    onOpen: () -> Unit,
    onSent: () -> Unit,
    folderRetry: FolderRetry? = null,
    listen: (@Composable (Modifier) -> Unit)? = null,
) {
    val zone = LocalClock.current.zone
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Text(edition.title, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.semantics { heading() })
        Text(dateOf(edition.createdAt, zone), style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 4.dp))
        // The same node whatever it says, so TalkBack says a change made while the page is up:
        // an edition finishing (in Listen, in the article view), or going back to ready to send
        // at a tap further down. Not the words a snackbar says for a tap here, or they'd be said twice.
        val status = statusOf(edition, zone, finish)
        val voice = remember { StatusVoice() }
        val live = voice.says(status, saidBySnackbar?.let(::finishLabel))
        Text(
            status,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(top = 8.dp).testTag(EDITION_STATUS).semantics { if (live) liveRegion = LiveRegionMode.Polite },
        )
        if (edition.status == EditionStatus.FAILED) {
            // One finished on the phone wasn't a failure: its note is a footnote to "Read" or
            // "Skipped", there because unlike a ready one it can't be made ready to send again.
            // Let go as not sent and done since, its stored note is no longer the whole story.
            val note = if (EditionBuilder.finishedWhenReleased(edition) == null) EditionBuilder.DONE_SINCE_NOTE else edition.error.orEmpty()
            if (finish != null) Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            else Text(edition.error ?: "This edition couldn't be made.", color = failureColor(edition.error))
        }
        if (edition.articleCount > 0) {
            Text(articlesAndMinutes(edition.articleCount, edition.minutes), style = MaterialTheme.typography.bodyMedium)
        }
        if (edition.status == EditionStatus.DELIVERED) sentToKindle?.let { KindleNote(it) }
        if (!fileMissing && finish == null) folderRetry?.let { FolderSaveFailed(it, Modifier.padding(top = 12.dp)) }
        // The same button as Today's card; the rest is in the top bar's ⋮.
        next?.let { NextStepButton(it, enabled = !fileMissing, onSend, onOpen, Modifier.padding(top = 12.dp)) }
        if (fileMissing && (edition.status == EditionStatus.READY || edition.status == EditionStatus.DELIVERED || EditionBuilder.released(edition))) {
            Text(
                "This edition's file has been deleted, so it can't be sent or opened.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(top = 8.dp),
            )
        }
        // A ready one, or one released as not sent when a newer one was made: it may have gone out
        // another way. A released one waits while an edition is being made, which may be taking its articles.
        // A finished one, ready or let go, has it in ⋮, with the rest of what it offers.
        val notSent = EditionBuilder.released(edition) && !fileMissing
        if (finish == null && (edition.status == EditionStatus.READY || notSent)) {
            MarkAsSentLine(preferOpen, onSent, Modifier.padding(top = 4.dp), waiting = notSent && building)
        }
        listen?.invoke(Modifier.padding(top = 8.dp))
    }
}

/** An episode after the edition: a tap plays it from where it was left. */
@Composable
private fun EpisodeRow(episode: EpisodeAfter, onPlay: () -> Unit) {
    val length = episode.seconds?.let { minutesLabel(it / 60.0) }
    val progress = when {
        episode.finished -> "Heard"
        episode.heardSeconds != null && episode.seconds != null -> "${minutesLabel(episode.heardSeconds / 60.0)} of ${minutesLabel(episode.seconds / 60.0)} heard"
        episode.heardSeconds != null -> "${minutesLabel(episode.heardSeconds / 60.0)} heard"
        else -> null
    }
    ArticleRowFrame(
        modifier = Modifier.clickable(onClickLabel = "Play", onClick = onPlay),
        title = { Text(episode.title, style = MaterialTheme.typography.bodyLarge, maxLines = 3, overflow = TextOverflow.Ellipsis) },
        details = {
            Column {
                Text(listOfNotNull(episode.source, length.takeIf { progress == null }).joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                progress?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary) }
            }
        },
        // The whole row plays it: a button of its own would be a second stop for TalkBack.
        trailing = { Icon(Icons.Default.PlayArrow, contentDescription = null) },
        reserveTrailing = true,
    )
}

/** @param reserveStar keeps the star's slot on a row without one, so titles line up with those that have it. */
@Composable
private fun ContentRow(
    content: EditionContent,
    canStar: Boolean,
    starred: Boolean,
    onStar: (Boolean) -> Unit,
    building: Boolean,
    reserveStar: Boolean,
    onOpen: (() -> Unit)?,
    editionSent: Boolean = false,
    onToggleDone: (() -> Unit)? = null,
    /** Where it was left part way through, while it's still to read. */
    place: ReadingPlace? = null,
) {
    val entry = content.entry
    val state = content.state
    // Sent, or anything else that keeps it from coming back for another edition.
    val ended = state != null && !state.waiting
    val reached = state != null && ended && reachedReader(state, content.ending)
    // In a sent edition the page already says the articles were sent; only one that wasn't says how it ended.
    val sentWithIt = editionSent && state != null && sentInEdition(state, content.ending)
    // "You starred it": words, not the glyph, so it isn't mistaken for the toggle beside it; past
    // tense, since that toggle is about the next edition and may be off.
    // Part read, and still waiting to be finished: not once it's done or went out with the edition.
    val left = place?.takeIf { state != null && !ended }?.let { minutesLeft(entry.minutes, it) }
    val details = if (state != null && ended && !sentWithIt) {
        endingLine(state, content.ending, content.paidSkipped, sentDay = null)
    } else {
        listOfNotNull(entry.sourceTitle, left ?: minutesLabel(entry.minutes), "You starred it".takeIf { entry.starred }).joinToString(" · ")
    }
    // Dimmed as on a source's page, so what's left stands out. In a sent edition that would be
    // every row, so there only one that didn't go to the reader with it.
    val done = ended && !(editionSent && reached) && content.starredAt == null
    ArticleRowFrame(
        modifier = if (onOpen != null) Modifier.clickable(onClickLabel = "Read", onClick = onOpen) else Modifier,
        leading = if (onToggleDone != null && state != null) { { DoneToggle(entry.title, state, content.ending, content.paidSkipped, wentOut = editionSent, partRead = left != null, onToggle = onToggleDone) } } else null,
        title = {
            Text(
                entry.title,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                fontWeight = if (done) FontWeight.Normal else null,
                color = if (done) MaterialTheme.colorScheme.onSurfaceVariant else Color.Unspecified,
            )
        },
        details = {
            Column {
                Text(details, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (left != null && place != null) ReadSoFar(place.read)
                episodeLabel(content.episodeKind, content.pair)?.let { EpisodeLabelTag(it) }
                if (starred) {
                    Text("Starred for your next edition", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                }
            }
        },
        trailing = if (canStar) {
            { StarToggle(entry.title, starred, onStar, enabled = !(building && starred)) }
        } else null,
        reserveTrailing = canStar || reserveStar,
    )
}

/** How far through a part-read article is, as a line under its row's words: still, so it reads on e-ink. */
@Composable
private fun ReadSoFar(read: Float) {
    val track = MaterialTheme.colorScheme.outlineVariant
    val done = MaterialTheme.colorScheme.primary
    // The words beside it say the minutes; the line adds nothing for TalkBack.
    Canvas(Modifier.padding(top = 6.dp, bottom = 2.dp).width(200.dp).height(3.dp)) {
        drawRect(track)
        drawRect(done, size = size.copy(width = size.width * read.coerceIn(0f, 1f)))
    }
}

private fun dateOf(instant: Instant, zone: ZoneId): String =
    instant.atZone(zone).toLocalDate().format(DateTimeFormatter.ofLocalizedDate(FormatStyle.FULL))

internal const val EDITION_STATUS = "editionStatus"

/**
 * Whether the status line speaks for itself (a live region) or leaves its words to a snackbar
 * that says them. Quiet from the moment it shows the snackbar's words until it says something
 * else, not until the snackbar goes: a node that turns live again with its words unchanged has
 * TalkBack say them then, late and a second time.
 */
private class StatusVoice {
    private var quiet: String? = null

    fun says(status: String, saidBySnackbar: String?): Boolean {
        if (status == saidBySnackbar) quiet = status else if (status != quiet) quiet = null
        return status != quiet
    }
}

/** The status of an edition whose build failed, on its page and in Today's lists. */
internal const val COULD_NOT_BE_MADE = "Couldn't be made"

private fun statusOf(edition: EditionEntity, zone: ZoneId, finish: EditionFinish?): String = when (edition.status) {
    EditionStatus.READY -> finish?.let(::finishLabel) ?: "Ready to send"
    EditionStatus.DELIVERED -> edition.deliveredAt?.takeIf { dateOf(it, zone) != dateOf(edition.createdAt, zone) }?.let { "Sent on ${dateOf(it, zone)}" } ?: "Sent"
    // A build that failed made nothing to send; one let go for a newer edition was made and never sent.
    EditionStatus.FAILED -> finish?.let(::finishLabel) ?: if (EditionBuilder.released(edition)) "Not sent" else COULD_NOT_BE_MADE
    EditionStatus.BUILDING -> "Being made"
    EditionStatus.DELETED -> "Deleted"
}

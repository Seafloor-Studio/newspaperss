package com.app.newspaperss.ui.edition

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.app.newspaperss.data.EditionEntity
import com.app.newspaperss.data.EditionFinish
import com.app.newspaperss.data.EditionStatus
import com.app.newspaperss.delivery.EditionIntents
import com.app.newspaperss.edition.EditionBuilder

/** An edition's one button: what to do with it next. */
enum class NextStep(val label: String) {
    SEND("Send"),
    /**
     * Reading it on this device (a Boox). The first time is how it's delivered; the reader
     * doesn't need to know that, so it's Read before and after.
     */
    READ("Read"),
}

/** The rest, in the ⋮ menu of Today's card and of the edition's page. */
enum class MoreAction(val label: String) {
    SEND("Send"),
    /** [NextStep.READ], once the edition has finished and has no button. */
    READ("Read"),
    /** The share sheet, when Send emails the Kindle. */
    SEND_ANOTHER_WAY("Send another way"),
    OPEN_HERE("Open on this phone"),
    OPEN_KINDLE_APP("Open the Kindle app"),
    SEND_AGAIN("Send again"),
    MARK_NOT_SENT(com.app.newspaperss.ui.edition.MARK_NOT_SENT),
    /** For a finished edition, in place of the line under a ready one's button. */
    MARK_SENT("Mark as sent"),
}

data class EditionChoices(val next: NextStep?, val more: List<MoreAction>)

/**
 * What an edition offers, the same on Today's card and on its page: one button for the next step,
 * the rare rest in a menu. Without its book ([hasFile] false) there's nothing to send or open,
 * so only the Kindle app is left.
 *
 * @param preferOpen the reader reads on this device (a Boox), so reading it here delivers it.
 * @param offerOpen false for a Kindle or Kobo, whose reader gets it by sending it; opening it on
 *   the phone would only look like a way to read it.
 * @param emailsKindle Send opens the mail app to email it to a Kindle.
 * @param finished the edition finished on the phone ([finishShown]). A ready one has no next
 *   step, and everything a ready one offers waits in the menu. One let go for a newer edition
 *   since keeps Mark as sent there while its book is here: read or skipped alike, as for a ready
 *   one, since the book may still have gone out another way.
 * @param released let go as not sent for a newer edition. While its book is here it can still be
 *   sent: the page asks "Sent it another way?", and this is the way.
 */
fun editionChoices(
    status: EditionStatus,
    preferOpen: Boolean,
    offerOpen: Boolean,
    kindleReader: Boolean,
    emailsKindle: Boolean,
    kindleAppInstalled: Boolean,
    hasFile: Boolean,
    finished: Boolean = false,
    released: Boolean = false,
): EditionChoices {
    val kindleApp = kindleReader && kindleAppInstalled
    return when (status) {
        EditionStatus.READY -> if (finished) EditionChoices(
            next = null,
            more = buildList {
                if (hasFile) {
                    if (preferOpen) add(MoreAction.READ)
                    add(MoreAction.SEND)
                    if (offerOpen && !preferOpen) add(MoreAction.OPEN_HERE)
                    if (emailsKindle) add(MoreAction.SEND_ANOTHER_WAY)
                }
                add(MoreAction.MARK_SENT)
            },
        ) else EditionChoices(
            next = if (preferOpen) NextStep.READ else NextStep.SEND,
            more = if (!hasFile) emptyList() else buildList {
                if (preferOpen) add(MoreAction.SEND) else if (offerOpen) add(MoreAction.OPEN_HERE)
                if (emailsKindle) add(MoreAction.SEND_ANOTHER_WAY)
            },
        )
        // Everyone but a Boox reader reads it on their e-reader, so a sent edition's only button is
        // Read on a Boox. Most Kindle readers do too, so the Kindle app waits in the menu.
        EditionStatus.DELIVERED -> {
            EditionChoices(
                next = if (preferOpen && hasFile) NextStep.READ else null,
                more = buildList {
                    if (hasFile) {
                        add(MoreAction.SEND_AGAIN)
                        add(MoreAction.MARK_NOT_SENT)
                        if (offerOpen && !preferOpen) add(MoreAction.OPEN_HERE)
                    }
                    if (kindleApp) add(MoreAction.OPEN_KINDLE_APP)
                },
            )
        }
        EditionStatus.FAILED -> EditionChoices(
            null,
            buildList {
                if (released && hasFile) add(MoreAction.SEND)
                if (finished && hasFile) add(MoreAction.MARK_SENT)
            },
        )
        EditionStatus.BUILDING, EditionStatus.DELETED -> EditionChoices(null, emptyList())
    }
}

/**
 * How an edition finished on the phone, for what it says and offers: a ready one as its articles
 * have it [now] ([com.app.newspaperss.data.finishOf]); one let go for a newer edition since by
 * its note, or, let go as not sent, once the articles it gave back are all done
 * ([com.app.newspaperss.data.finishedSince]).
 */
fun finishShown(edition: EditionEntity, now: EditionFinish?): EditionFinish? =
    if (edition.status == EditionStatus.READY) now else EditionBuilder.finishedWhenReleased(edition) ?: now.takeIf { EditionBuilder.released(edition) }

/**
 * The Kindle app's launch intent, or null without it; checked again whenever the screen comes
 * back, e.g. from installing or removing it.
 */
@Composable
fun rememberKindleApp(): MutableState<Intent?> {
    val context = LocalContext.current
    val launch = remember { mutableStateOf(EditionIntents.openKindle(context)) }
    LifecycleResumeEffect(Unit) {
        launch.value = EditionIntents.openKindle(context)
        onPauseOrDispose {}
    }
    return launch
}

/** Starts the Kindle app; if it was removed since the screen last checked, says so and forgets it. */
fun startKindle(context: Context, app: MutableState<Intent?>) {
    val intent = app.value ?: return
    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        app.value = null
        Toast.makeText(context, "The Kindle app isn't on this phone any more.", Toast.LENGTH_LONG).show()
    }
}

@Composable
fun NextStepButton(
    step: NextStep,
    enabled: Boolean,
    onSend: () -> Unit,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val onClick = when (step) {
        NextStep.SEND -> onSend
        NextStep.READ -> onOpen
    }
    Button(onClick = onClick, enabled = enabled, modifier = modifier) { Text(step.label) }
}

/**
 * What a finished edition says where its status goes, and still says once a newer edition has
 * taken its place: the words its articles use.
 */
fun finishLabel(finish: EditionFinish) = when (finish) {
    EditionFinish.READ -> "Read"
    EditionFinish.SKIPPED -> "Skipped"
}

/** For a send this app can't see: one line, its answer a link-sized button beside it. */
@Composable
fun MarkAsSentLine(preferOpen: Boolean, onSent: () -> Unit, modifier: Modifier = Modifier, waiting: Boolean = false) {
    Column(modifier) {
        FlowRow(itemVerticalAlignment = Alignment.CenterVertically) {
            // Its own TalkBack stop, read just before its button, even inside Today's clickable card.
            Text(
                if (preferOpen) "Read it another way?" else "Sent it another way?",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.semantics(mergeDescendants = true) {},
            )
            // The reason on the button too: moving between controls, TalkBack would only say "disabled".
            TextButton(
                onClick = onSent,
                enabled = !waiting,
                contentPadding = PaddingValues(horizontal = 8.dp),
                modifier = Modifier.semantics { if (waiting) stateDescription = MARK_SENT_WAITING },
            ) { Text("Mark as sent") }
        }
        if (waiting) {
            Text(
                MARK_SENT_WAITING,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.semantics(mergeDescendants = true) {},
            )
        }
    }
}

/** Why a released edition's Mark as sent is greyed out (see EditionRepository.markSentByHand). */
const val MARK_SENT_WAITING = "Unavailable while a new edition is being made"

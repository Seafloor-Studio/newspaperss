package com.app.newspaperss.ui.settings

import androidx.lifecycle.compose.collectAsStateWithLifecycle
import android.text.format.DateFormat
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.app.newspaperss.core.ttrss.TtrssCategory
import com.app.newspaperss.data.SourceEntity
import com.app.newspaperss.data.SourceRepository
import com.app.newspaperss.data.TtrssStatus
import com.app.newspaperss.settings.FeedsFrom
import com.app.newspaperss.ui.components.LocalClock
import com.app.newspaperss.ui.sources.MoveOffer
import com.app.newspaperss.ui.sources.MoveProgress
import com.app.newspaperss.ui.sources.MoveSheetDialog
import com.app.newspaperss.ui.sources.PhoneFeeds
import com.app.newspaperss.ui.sources.lastCheckedLine
import com.app.newspaperss.ui.ttrss.TtrssSignInFields

/** The sign-in form, in place of the page while it's open. */
@Composable
internal fun FeedsFromSignIn(vm: FeedsFromViewModel) {
    val form by vm.form.collectAsStateWithLifecycle()
    val f = form ?: return
    Text(
        "FreshRSS and Miniflux are coming.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(bottom = 8.dp),
    )
    TtrssSignInFields(f, vm::editSignIn, vm::signIn)
    Button(onClick = vm::signIn, enabled = f.canSubmit, modifier = Modifier.padding(top = 8.dp)) { Text("Sign in") }
}

/** The choice as two radio rows and, with tt-rss, the account's own settings. */
@Composable
internal fun FeedsFromSection(vm: FeedsFromViewModel) {
    val state by vm.state.collectAsStateWithLifecycle()
    val s = state ?: return
    val server = s.choice == FeedsFrom.SERVER
    val source = s.ttrss.source
    Text(
        "The reading list and curated lists are always on this phone, whichever you choose.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(bottom = 8.dp),
    )
    // Picking the other one asks first (sign in, or the leaving dialog) rather than switching at once.
    Column(Modifier.selectableGroup()) {
        SetupChoice(!server, "I pick my own sites", "Newspapers, magazines, blogs, newsletters. This phone fetches them.") {
            if (server) vm.usePhone()
        }
        SetupChoice(
            server,
            "On my own RSS server",
            if (server && source != null) {
                "Tiny Tiny RSS · ${SourceRepository.hostOf(source.url)}"
            } else {
                "Tiny Tiny RSS. Your feeds stay there; the paper is made from them."
            },
        ) { if (!server) vm.openSignIn() }
    }
    // Onboarding's third answer, "In another reader app", is this choice plus an import.
    if (!server) {
        Text(
            "Coming from Feedly, Inoreader or another reader app? In Sources, open the menu and choose Import from another reader.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp),
        )
        return
    }
    HorizontalDivider(Modifier.padding(vertical = 12.dp))
    Text("Your tt-rss", style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
    if (source == null) {
        Text(
            "Sign in to your tt-rss. Until you do, your paper has only what's on this phone: your reading list and curated lists.",
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(vertical = 8.dp),
        )
        Button(onClick = vm::openSignIn) { Text("Sign in") }
        return
    }
    Account(source, s.ttrss)
    PhoneFeedsHere(vm)
    if (source.paused) {
        Text("Paused: nothing comes from your tt-rss until you resume it.", modifier = Modifier.padding(bottom = 4.dp))
        OutlinedButton(onClick = vm::resume, modifier = Modifier.padding(vertical = 4.dp)) { Text("Resume") }
    }
    OutlinedButton(onClick = vm::openSignIn, modifier = Modifier.padding(vertical = 4.dp)) { Text("Sign in again") }
    TtrssOptions(source, vm::openCategories, vm::setMarkRead, vm::setMarkExpiredRead, vm::setReadThereIsSkipped, vm::setTakeStars)
    val startingFresh by vm.startingFresh.collectAsStateWithLifecycle()
    StartFresh(source, startingFresh, vm::startFresh)
    val categories by vm.categories.collectAsStateWithLifecycle()
    categories?.let { CategoryDialog(it, source.ttrssCategoryId, vm::chooseCategory, vm::closeCategories) }
    val leaving by vm.leaving.collectAsStateWithLifecycle()
    if (leaving) LeaveDialog(onConfirm = vm::leave, onDismiss = vm::cancelLeaving)
}

/** The offer to move the phone's feeds, straight after signing in, and the move under way. */
@Composable
private fun PhoneFeedsHere(vm: FeedsFromViewModel) {
    val mover = vm.mover ?: return
    val offer by vm.offer.collectAsStateWithLifecycle()
    val status by mover.status.collectAsStateWithLifecycle(initialValue = null)
    when (val st = status) {
        is PhoneFeeds.Offer -> offer?.let { MoveOffer(st, it.found, onMove = vm::moveFromOffer, onNotNow = vm::notNow) }
        is PhoneFeeds.Moving -> Surface(
            color = MaterialTheme.colorScheme.surfaceVariant,
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        ) { Column(Modifier.padding(16.dp)) { MoveProgress(st) } }
        else -> {}
    }
    val sheet by mover.sheet.collectAsStateWithLifecycle()
    sheet?.let { MoveSheetDialog(it, mover) }
}

@Composable
private fun SetupChoice(selected: Boolean, title: String, detail: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().selectable(selected, role = Role.RadioButton, onClick = onClick).heightIn(min = 48.dp).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Column(Modifier.padding(start = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** The server, who's signed in, and what's wrong with the login if anything. */
@Composable
private fun Account(source: SourceEntity, status: TtrssStatus) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val locale = LocalConfiguration.current.locales[0]
    val is24Hour = DateFormat.is24HourFormat(LocalContext.current)
    Column(Modifier.padding(vertical = 8.dp)) {
        Text(SourceRepository.hostOf(source.url), style = MaterialTheme.typography.bodyMedium, color = muted)
        val problem = SettingsSummary.loginProblem(status)
        if (problem != null) {
            Text(problem, color = MaterialTheme.colorScheme.error)
        } else {
            Text(status.user?.takeIf { it.isNotEmpty() }?.let { "Signed in as $it" } ?: "Signed in")
        }
        val clock = LocalClock.current
        lastCheckedLine(source.lastFetchedAt, locale, is24Hour, clock.instant(), clock.zone)?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = muted) }
    }
}

@Composable
private fun LeaveDialog(onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Pick your own sites instead?") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    "Your feeds come along as this phone's feeds, with their settings. Ones you left out come paused.",
                )
                Text(
                    "NewspapeRSS signs out and deletes its tt-rss articles and stars. " +
                        "Past editions stay. Nothing changes in tt-rss itself.",
                    modifier = Modifier.padding(top = 12.dp),
                )
            }
        },
        confirmButton = { TextButton(onClick = onConfirm) { Text("Stop using tt-rss") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun TtrssOptions(
    source: SourceEntity,
    onChangeCategory: () -> Unit,
    onMarkRead: (Boolean) -> Unit,
    onMarkExpiredRead: (Boolean) -> Unit,
    onReadThereIsSkipped: (Boolean) -> Unit,
    onTakeStars: (Boolean) -> Unit,
) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Articles from")
            Text(source.ttrssCategoryTitle ?: "All your unread articles", style = MaterialTheme.typography.bodySmall, color = muted)
        }
        TextButton(onClick = onChangeCategory) { Text("Change") }
    }
    Row(
        Modifier.fillMaxWidth()
            .heightIn(min = 48.dp).toggleable(value = source.markReadOnServer, role = Role.Switch, onValueChange = onMarkRead)
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text("Sync read status with tt-rss")
            Text(
                if (source.markReadOnServer) {
                    "Articles sent, read or heard here are marked read in tt-rss. What you read or mark unread there is done or not done here."
                } else {
                    "tt-rss and this app keep their own read and unread"
                },
                style = MaterialTheme.typography.bodySmall,
                color = muted,
            )
        }
        Switch(checked = source.markReadOnServer, onCheckedChange = null)
    }
    // Only with read sync on: without it, nothing flows either way.
    if (source.markReadOnServer) {
        Text("Read in tt-rss counts as", modifier = Modifier.padding(top = 12.dp).semantics { heading() })
        Text(
            if (source.readThereIsSkipped) "An article you mark read in tt-rss shows here as ○ Skipped" else "An article you mark read in tt-rss shows here as ✓ Read in tt-rss",
            style = MaterialTheme.typography.bodySmall,
            color = muted,
            modifier = Modifier.semantics {
                contentDescription = if (source.readThereIsSkipped) "An article you mark read in tt-rss shows here as skipped" else "An article you mark read in tt-rss shows here as read in tt-rss"
            },
        )
        Row(Modifier.fillMaxWidth().selectableGroup()) {
            ReadThereChoice("Read", "Read in tt-rss counts as read", !source.readThereIsSkipped, Modifier.weight(1f)) { onReadThereIsSkipped(false) }
            ReadThereChoice("Skipped", "Read in tt-rss counts as skipped", source.readThereIsSkipped, Modifier.weight(1f)) { onReadThereIsSkipped(true) }
        }
        Row(
            Modifier.fillMaxWidth()
                .heightIn(min = 48.dp).toggleable(value = source.markExpiredRead, role = Role.Switch, onValueChange = onMarkExpiredRead)
                .padding(vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("Mark skipped and expired articles read in tt-rss")
                Text(
                    if (source.markExpiredRead) {
                        "Articles you skip here, or that wait a week without going in an edition, are marked read in tt-rss too"
                    } else {
                        "Articles you skip here, or that wait a week without going in an edition, stay unread in tt-rss"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = muted,
                )
            }
            Switch(checked = source.markExpiredRead, onCheckedChange = null)
        }
    }
    Row(
        Modifier.fillMaxWidth()
            .heightIn(min = 48.dp).toggleable(value = source.takeTtrssStars, role = Role.Switch, onValueChange = onTakeStars)
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text("Starred in tt-rss goes in the paper")
            Text(
                if (source.takeTtrssStars) {
                    "What you star in tt-rss from now on goes in your next edition, once. The star stays in tt-rss."
                } else {
                    "Starring in tt-rss changes nothing here"
                },
                style = MaterialTheme.typography.bodySmall,
                color = muted,
            )
        }
        Switch(checked = source.takeTtrssStars, onCheckedChange = null)
    }
}

@Composable
private fun StartFresh(source: SourceEntity, working: Boolean, onConfirm: () -> Unit) {
    var confirming by rememberSaveable { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Back after a break?")
            Text(
                "Mark everything older than two weeks as read in tt-rss, and start from what's recent.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        TextButton(onClick = { confirming = true }, enabled = !working) { Text(if (working) "Marking…" else "Start fresh") }
    }
    if (confirming) {
        val scope = source.ttrssCategoryTitle?.let { " in $it" } ?: ""
        AlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text("Start fresh?") },
            text = {
                Text(
                    "Every unread article that reached tt-rss more than two weeks ago$scope will be marked read there. " +
                        "Starred ones too: they stay starred, but read. NewspapeRSS can't undo this.",
                )
            },
            confirmButton = { TextButton(onClick = { confirming = false; onConfirm() }) { Text("Mark as read") } },
            dismissButton = { TextButton(onClick = { confirming = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun CategoryDialog(picker: CategoryPicker, current: Int?, onChoose: (TtrssCategory?) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Articles from") },
        text = {
            when (picker) {
                CategoryPicker.Loading -> Text("Asking tt-rss for your categories…")
                is CategoryPicker.Failed -> Text(picker.message, color = MaterialTheme.colorScheme.error)
                is CategoryPicker.Choosing -> Column(Modifier.selectableGroup().verticalScroll(rememberScrollState())) {
                    CategoryChoice("All your unread articles", current == null) { onChoose(null) }
                    picker.categories.forEach { category -> CategoryChoice(category.title, current == category.id) { onChoose(category) } }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** [spoken] says what it's a choice of: TalkBack lands on "Read" or "Skipped" without having passed the line above them. */
@Composable
private fun ReadThereChoice(label: String, spoken: String, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    Row(
        modifier.heightIn(min = 48.dp).selectable(selected = selected, role = Role.RadioButton, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Text(label, modifier = Modifier.padding(start = 12.dp).semantics { contentDescription = spoken })
    }
}

@Composable
private fun CategoryChoice(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected = selected, role = Role.RadioButton, onClick = onClick).padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Text(label, modifier = Modifier.padding(start = 12.dp))
    }
}

package com.app.newspaperss.ui.settings

import com.app.newspaperss.settings.NotesEpisode
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import android.Manifest
import android.app.TimePickerDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import com.app.newspaperss.work.EditionScheduler
import com.app.newspaperss.core.listen.PodcastPace
import androidx.compose.material3.Surface
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.app.newspaperss.listen.PhoneVoice
import com.app.newspaperss.listen.LISTEN_SPEEDS
import com.app.newspaperss.ui.listen.speedLabel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.app.newspaperss.ui.components.showWhileStarted
import com.app.newspaperss.core.edition.Ordering
import com.app.newspaperss.core.plural
import com.app.newspaperss.settings.PreviewTextSize
import com.app.newspaperss.settings.Settings as AppSettings
import com.app.newspaperss.ui.components.CheckChip
import com.app.newspaperss.ui.sources.LARGE_TEXT
import java.time.DayOfWeek
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.format.TextStyle
import kotlin.math.roundToInt
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.TextButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import com.app.newspaperss.EPISODES
import com.app.newspaperss.settings.Recordings
import com.app.newspaperss.settings.DownloadRecordings
import com.app.newspaperss.settings.ListenVoice
import com.app.newspaperss.listen.KokoroState
import androidx.compose.foundation.selection.selectableGroup
import com.app.newspaperss.settings.KeptEditions
import androidx.compose.material3.AlertDialog
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable

/** Settings: a row per page, each with a line saying how it's set now, so the setup reads at a glance. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(viewModel: SettingsViewModel, onOpen: (SettingsPage) -> Unit) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    Scaffold(topBar = { TopAppBar(title = { Text("Settings") }) }) { padding ->
        val s = settings ?: return@Scaffold
        val locale = LocalConfiguration.current.locales[0]
        val notificationsOn = rememberNotificationsEnabled()
        val folderReachable = rememberReachable(s.folderUri)
        val ttrss by viewModel.ttrssStatus.collectAsStateWithLifecycle()
        val voice = rememberPhoneVoice()
        Column(Modifier.padding(padding).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 8.dp)) {
            SettingsPage.entries.forEach { page ->
                val summary = when (page) {
                    SettingsPage.EDITION -> SettingsSummary.edition(s)
                    SettingsPage.SCHEDULE -> SettingsSummary.schedule(s, notificationsOn, locale)
                    SettingsPage.TEXT_SIZE -> SettingsSummary.textSize(s)
                    SettingsPage.LISTENING -> SettingsSummary.listening(s, hasVoice = voice != null)
                    SettingsPage.DELIVERY -> SettingsSummary.delivery(s, folderReachable)
                    SettingsPage.FEEDS -> SettingsSummary.feedsFrom(s.feedsFrom(hasServer = ttrss.source != null), ttrss)
                }
                SummaryRow(page.title, summary) { onOpen(page) }
                HorizontalDivider()
            }
            val context = LocalContext.current
            val version = remember { context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty() }
            val line = "NewspapeRSS $version"
            val copy = {
                context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("NewspapeRSS version", line))
                // On every version: an e-reader's Android may show no clipboard notice of its own.
                Toast.makeText(context, "Version copied", Toast.LENGTH_SHORT).show()
            }
            Text(
                line,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                // Long press only, for a bug report: a tap does nothing, so it isn't announced as a button.
                modifier = Modifier
                    .pointerInput(line) { detectTapGestures(onLongPress = { copy() }) }
                    .semantics { onLongClick("copy version") { copy(); true } }
                    .padding(vertical = 16.dp),
            )
        }
    }
}

@Composable
private fun SummaryRow(title: String, summary: Summary, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).heightIn(min = 48.dp).padding(vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(summary.text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            summary.problem?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
        }
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/**
 * One Settings page, opened from the summary: the same controls the summary row describes.
 *
 * @param feedsFrom the "Where your feeds live" page's own state; that page is empty without it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsPageScreen(
    viewModel: SettingsViewModel,
    page: SettingsPage,
    onBack: () -> Unit,
    feedsFrom: FeedsFromViewModel? = null,
    onOpenNaturalVoice: () -> Unit = {},
) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val signingIn = page == SettingsPage.FEEDS && feedsFrom != null && feedsFrom.form.collectAsStateWithLifecycle().value != null
    // Signing in takes the page over, as a step of its own: Back returns to the page.
    BackHandler(enabled = signingIn) { feedsFrom?.closeSignIn() }
    val snackbar = remember { SnackbarHostState() }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    if (page == SettingsPage.FEEDS && feedsFrom != null) {
        val notice by feedsFrom.notice.collectAsStateWithLifecycle()
        LaunchedEffect(notice) {
            val text = notice ?: return@LaunchedEffect
            try {
                snackbar.showWhileStarted(lifecycle, text, duration = SnackbarDuration.Long)
            } finally {
                feedsFrom.noticeShown()
            }
        }
    }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (signingIn) "Sign in to your tt-rss" else page.title) },
                navigationIcon = {
                    IconButton(onClick = { if (signingIn) feedsFrom.closeSignIn() else onBack() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        val s = settings ?: return@Scaffold
        Column(Modifier.padding(padding).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 8.dp)) {
            when (page) {
                SettingsPage.EDITION -> EditionSection(s, viewModel)
                SettingsPage.SCHEDULE -> ScheduleSection(s, viewModel)
                SettingsPage.TEXT_SIZE -> TextSizeSection(s, viewModel)
                SettingsPage.LISTENING -> ListeningSection(s, viewModel, onOpenNaturalVoice)
                SettingsPage.DELIVERY -> {
                    ReaderPicker(s, viewModel)
                    DeliverySection(s, viewModel)
                }
                SettingsPage.FEEDS -> when {
                    feedsFrom == null -> {}
                    signingIn -> FeedsFromSignIn(feedsFrom)
                    else -> FeedsFromSection(feedsFrom)
                }
            }
        }
    }
}

@Composable
internal fun SubHeading(text: String, modifier: Modifier = Modifier) {
    Text(text, style = MaterialTheme.typography.titleMedium, modifier = modifier.semantics { heading() })
}

@Composable
private fun EditionSection(s: AppSettings, vm: SettingsViewModel) {
    var minutes by remember(s.edition.minutes) { mutableFloatStateOf(s.edition.minutes.toFloat()) }
    Text("About ${minutes.roundToInt()} minutes of reading")
    Slider(
        value = minutes,
        onValueChange = { minutes = ((it / 5).roundToInt() * 5).toFloat() },
        onValueChangeFinished = { vm.setMinutes(minutes.roundToInt()) },
        valueRange = SettingsViewModel.MIN_MINUTES.toFloat()..SettingsViewModel.MAX_MINUTES.toFloat(),
        // Stops every 5 minutes, so TalkBack's adjust gestures move by 5 and say minutes, not a percentage.
        steps = (SettingsViewModel.MAX_MINUTES - SettingsViewModel.MIN_MINUTES) / 5 - 1,
        modifier = Modifier.semantics { stateDescription = "${minutes.roundToInt()} minutes" },
    )
    val perSource = @Composable { modifier: Modifier ->
        // A live region, so pressing − or + is followed by the new number.
        Text(
            "${plural(s.edition.maxPerSource, "article")} from each source, then more if there's room",
            modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
    val buttons = @Composable {
        OutlinedButton(
            onClick = { vm.setMaxPerSource(s.edition.maxPerSource - 1) },
            enabled = s.edition.maxPerSource > 1,
            modifier = Modifier.semantics { contentDescription = "Fewer from each source" },
        ) { Text("−") }
        OutlinedButton(
            onClick = { vm.setMaxPerSource(s.edition.maxPerSource + 1) },
            enabled = s.edition.maxPerSource < SettingsViewModel.MAX_PER_SOURCE,
            modifier = Modifier.padding(start = 8.dp).semantics { contentDescription = "More from each source" },
        ) { Text("+") }
    }
    // At large text the buttons get their own line, as on a source's page: beside the words they
    // squeezed them to a few words a line.
    if (LocalDensity.current.fontScale >= LARGE_TEXT) {
        perSource(Modifier)
        Row(Modifier.padding(top = 8.dp)) { buttons() }
    } else {
        Row(verticalAlignment = Alignment.CenterVertically) {
            perSource(Modifier.weight(1f))
            buttons()
        }
    }
    Text(
        "A source can have its own number: tap it in Sources.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    SubHeading("Order", Modifier.padding(top = 12.dp))
    Column(Modifier.selectableGroup()) {
        listOf(
            Ordering.TAKE_TURNS to "Take turns between sources",
            Ordering.IN_ORDER to "Source by source, in list order",
            Ordering.SHUFFLE to "Shuffle",
        ).forEach { (ordering, label) ->
            Row(
                Modifier.fillMaxWidth().selectable(s.edition.ordering == ordering, role = Role.RadioButton) { vm.setOrdering(ordering) }.heightIn(min = 48.dp).padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = s.edition.ordering == ordering, onClick = null)
                Text(label, Modifier.padding(start = 12.dp))
            }
        }
    }
    KeepSection(s, vm)
}

/**
 * How many editions keep their files on the phone. A smaller number deletes files, so it says how
 * many editions lose theirs and asks first, unless none would.
 */
@Composable
private fun KeepSection(s: AppSettings, vm: SettingsViewModel) {
    // The smaller number tapped, until it's confirmed or turned down.
    var asking by rememberSaveable { mutableStateOf<Int?>(null) }
    SubHeading("Keep on this phone", Modifier.padding(top = 12.dp))
    Column(Modifier.selectableGroup()) {
        KeptEditions.CHOICES.forEach { keep ->
            Row(
                Modifier.fillMaxWidth().selectable(s.keepEditions == keep, role = Role.RadioButton) {
                    if (keep < s.keepEditions) asking = keep else vm.setKeepEditions(keep)
                }.heightIn(min = 48.dp).padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = s.keepEditions == keep, onClick = null)
                Text("The last $keep editions", Modifier.padding(start = 12.dp))
            }
        }
    }
    Text(
        "Older ones stay in your list, but can't be opened, sent or listened to. One that's still ready to send is always kept.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    val keep = asking ?: return
    // Counted here, not at the tap, so the question comes back right after the app is restored.
    val losing = produceState<Int?>(null, keep) { value = vm.losingFiles(keep) }.value ?: return
    if (losing == 0) {
        LaunchedEffect(keep) {
            vm.setKeepEditions(keep)
            asking = null
        }
        return
    }
    AlertDialog(
        onDismissRequest = { asking = null },
        title = { Text("Keep the last $keep editions?") },
        text = {
            Text(
                if (losing == 1) "1 edition's files will be removed from this phone. It stays in your list."
                else "$losing editions' files will be removed from this phone. They stay in your list.",
            )
        },
        confirmButton = { TextButton(onClick = { asking = null; vm.setKeepEditions(keep) }) { Text("Remove") } },
        dismissButton = { TextButton(onClick = { asking = null }) { Text("Cancel") } },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ScheduleSection(s: AppSettings, vm: SettingsViewModel) {
    val context = LocalContext.current
    val askNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(s.scheduleEnabled, role = Role.Switch) { on ->
            vm.setScheduleEnabled(on)
            if (on && Build.VERSION.SDK_INT >= 33) askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }.heightIn(min = 48.dp).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("Make an edition automatically", Modifier.weight(1f))
        Switch(checked = s.scheduleEnabled, onCheckedChange = null)
    }
    if (!s.scheduleEnabled) return
    NotificationsOffWarning(s.delivery)
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
        Text("Ready by", Modifier.weight(1f))
        OutlinedButton(onClick = {
            TimePickerDialog(context, { _, h, m -> vm.setTime(LocalTime.of(h, m)) }, s.schedule.time.hour, s.schedule.time.minute, android.text.format.DateFormat.is24HourFormat(context)).show()
        }) { Text(s.schedule.time.format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT))) }
    }
    PodcastStart(s)
    val locale = LocalConfiguration.current.locales[0]
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 8.dp)) {
        DayOfWeek.entries.forEach { day ->
            CheckChip(
                selected = day in s.schedule.days,
                onClick = { vm.toggleDay(day) },
                label = day.getDisplayName(TextStyle.SHORT, locale),
            )
        }
    }
    if (s.schedule.days.isEmpty()) {
        Text("Pick at least one day.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
}

/** With the podcast in use, when scheduled editions start, and why, under the time they're ready by. */
@Composable
private fun PodcastStart(s: AppSettings) {
    val at = SettingsSummary.podcastStart(s, LocalConfiguration.current.locales[0]) ?: return
    val pace = s.podcastPace ?: return
    // Counted from the time the paper is ready by, the one the reader set: not from the usual
    // start, half an hour before it, which no screen shows.
    val lead = EditionScheduler.lead(s)
    val before = "${SettingsSummary.span(lead)} before ${s.schedule.time.format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(LocalConfiguration.current.locales[0]))}"
    val minutes = PodcastPace.minutesToMake(s.edition.minutes, pace.toDouble())
    val making = SettingsSummary.aboutTime(minutes)
    Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Starts at $at, for the audio", style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
            Text(
                when {
                    minutes > PodcastPace.MOST_EARLIER ->
                        "Making the audio takes $making on this phone, more than a paper can start early: it starts $before, the earliest it can. " +
                            "The end of it will play in your phone's voice; a shorter paper would fit."
                    lead.minus(EditionScheduler.LEAD).toMinutes() >= PodcastPace.MOST_EARLIER ->
                        "Making the audio takes $making on this phone, so the paper starts $before, the earliest it can, with little room to spare."
                    else -> "Making the audio takes $making on this phone, so the paper starts $before, with room to spare."
                } + " Anything published after $at goes in the next one.",
                style = MaterialTheme.typography.bodyMedium,
            )
            Text("Leave the phone charging from $at.", style = MaterialTheme.typography.bodyMedium)
        }
    }
}

/** The article preview's text size: a sample line drawn at the chosen size, then one row per size. */
@Composable
private fun TextSizeSection(s: AppSettings, vm: SettingsViewModel) {
    Text(
        "How big articles are when you open one in an edition, on top of Android's own font size. " +
            "The rest of the app follows Android's font size, and your e-reader its own settings.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    // In sp, like the preview's zoom: the sample grows with Android's font size as the article does.
    val body = MaterialTheme.typography.bodyLarge
    Text(
        SAMPLE_LINE,
        style = body.copy(fontFamily = FontFamily.Serif, fontSize = body.fontSize * s.previewTextSize.percent / 100, lineHeight = body.lineHeight * s.previewTextSize.percent / 100),
        modifier = Modifier.padding(vertical = 12.dp).fillMaxWidth()
            .border(1.dp, MaterialTheme.colorScheme.outline, MaterialTheme.shapes.medium)
            .padding(16.dp),
    )
    Column(Modifier.selectableGroup()) {
        PreviewTextSize.entries.forEach { size ->
            Row(
                Modifier.fillMaxWidth().selectable(s.previewTextSize == size, role = Role.RadioButton) { vm.setPreviewTextSize(size) }.heightIn(min = 48.dp).padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = s.previewTextSize == size, onClick = null)
                Text(size.label, Modifier.padding(start = 12.dp))
            }
        }
    }
}

private const val SAMPLE_LINE = "The quiet return of the night train"

/**
 * The speed Listen reads at; in debug builds, which recordings play in a post's place; then its
 * voice, the phone's own, with a sample and a link to where Android changes it. The voice is the
 * longest and least often changed, so it comes last.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ListeningSection(s: AppSettings, vm: SettingsViewModel, onOpenNaturalVoice: () -> Unit) {
    val context = LocalContext.current
    val voice = rememberPhoneVoice()
    SubHeading("Speed")
    val speeds = LISTEN_SPEEDS.sorted()
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        speeds.forEachIndexed { i, speed ->
            SegmentedButton(
                selected = s.listenSpeed == speed,
                onClick = { vm.setListenSpeed(speed) },
                shape = SegmentedButtonDefaults.itemShape(i, speeds.size),
                modifier = Modifier.heightIn(min = 48.dp),
            ) { Text(speedLabel(speed), maxLines = 1) }
        }
    }
    val kokoro by vm.kokoro.collectAsStateWithLifecycle()
    if (EPISODES) {
        RecordingsSection(s.recordings, vm::setRecordings)
        // With the natural voice in use, deleting audio is on its own page, Voices and audio.
        // Null is its state not read yet: no button, rather than one that comes and goes.
        val onItsPage = vm.podcast != null && s.listenVoice == ListenVoice.PODCAST && (kokoro == null || kokoro is KokoroState.Ready)
        DownloadsSection(s, vm, deleteHere = !onItsPage)
    }
    SubHeading("Voice", Modifier.padding(top = 24.dp))
    if (vm.podcast != null) {
        val size by vm.kokoroSize.collectAsStateWithLifecycle()
        ListeningVoices(s, vm, kokoro, size, voice, onGetPhoneVoice = { if (!PhoneVoice.get(context)) nothingOpens(context) }, onOpenNaturalVoice = onOpenNaturalVoice)
    } else if (voice != null) {
        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Your phone's voice", style = MaterialTheme.typography.bodyLarge)
                Text(voice, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            OutlinedButton(onClick = vm::hear, modifier = Modifier.padding(start = 8.dp)) { Text("Hear it") }
        }
    } else {
        Text(
            "This phone has no text-to-speech voice, so Listen can't read editions aloud. " +
                "Speech Services by Google is free.",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(vertical = 8.dp),
        )
        OutlinedButton(onClick = { if (!PhoneVoice.get(context)) nothingOpens(context) }) { Text("Get Speech Services by Google") }
    }
    // With the podcast offered, ListeningVoices puts the link under the phone's voice itself.
    if (vm.podcast == null && voice != null) ChangePhoneVoiceLink()
}

/**
 * Which posts' own recordings Listen plays, one tick for each kind of post, named as its banner
 * names it: a transcript's episode and a narrated article's narration in the post's place, and an
 * episode notes post's episode after the edition. None ticked, the voice reads every post. One
 * article can still be turned back to the voice while it plays.
 */
@Composable
private fun RecordingsSection(r: Recordings, change: ((Recordings) -> Recordings) -> Unit) {
    SubHeading("Recordings", Modifier.padding(top = 24.dp))
    Text(
        "Where a post comes with its own audio, play it instead of the voice. One that needs a subscription or a sign-in can't be reached, so the voice reads that post. A change is used from the next edition opened in Listen.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(bottom = 4.dp),
    )
    RecordingRow("Transcripts", "Play the episode in the transcript's place.", r.episodes) { on -> change { it.copy(episodes = on) } }
    RecordingRow("Narrated articles", "Play the narration in the article's place: its own recording, or its audio version's.", r.readings) { on -> change { it.copy(readings = on) } }
    RecordingRow("Episode notes", "Read the notes, then play the episode after the edition.", r.notes == NotesEpisode.AFTER_THE_EDITION) { on ->
        change { it.copy(notes = if (on) NotesEpisode.AFTER_THE_EDITION else NotesEpisode.OFF) }
    }
}

/**
 * Whether the recordings Listen plays are downloaded once an edition is made, which of them, and
 * on which connections. With [deleteHere], the space they take, deleting them and the audio log follow.
 */
@Composable
private fun DownloadsSection(s: AppSettings, vm: SettingsViewModel, deleteHere: Boolean) {
    SubHeading("Download recordings", Modifier.padding(top = 24.dp))
    Text(
        "Once an edition is made, so they play without a connection. Until one is downloaded it plays from the web. Each is deleted with its edition.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(bottom = 4.dp),
    )
    val which = s.downloadRecordings
    // With no kind of recording played there is nothing to download, whatever is chosen here:
    // the choice is kept and shown, greyed, for when one is ticked again.
    val played = s.recordings != Recordings.NONE
    if (!played) Note("No kind of recording is ticked above, so nothing is downloaded.", Modifier.padding(bottom = 4.dp))
    Column(Modifier.selectableGroup()) {
        RadioOption(which == DownloadRecordings.ALL, "All", "Those that replace an article, and the episodes after the edition.", { vm.setDownloadRecordings(DownloadRecordings.ALL) }, sample = null, enabled = played)
        RadioOption(
            which == DownloadRecordings.REPLACING, "Only those that replace an article", "Episodes after the edition play from the web.",
            { vm.setDownloadRecordings(DownloadRecordings.REPLACING) }, sample = null, enabled = played,
        )
        RadioOption(
            which == DownloadRecordings.NEVER, "Never", "Recordings play from the web. Those already downloaded stay until their edition goes.",
            { vm.setDownloadRecordings(DownloadRecordings.NEVER) }, sample = null, enabled = played,
        )
    }
    val downloading = played && which != DownloadRecordings.NEVER
    Row(
        Modifier.fillMaxWidth().toggleable(s.downloadOnMobileData, enabled = downloading, role = Role.Switch, onValueChange = vm::setDownloadOnMobileData)
            .heightIn(min = 48.dp).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text("Download over mobile data", style = MaterialTheme.typography.bodyLarge, color = if (downloading) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                when {
                    !downloading -> "Nothing is downloaded."
                    s.downloadOnMobileData -> "On any connection."
                    else -> "Off, they wait for Wi-Fi."
                },
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = s.downloadOnMobileData, onCheckedChange = null, enabled = downloading)
    }
    if (deleteHere) {
        DeleteAudio(vm)
        PodcastLogButton(vm, onlyWithLines = true)
    }
}

/** One kind of post's recording, ticked or not. */
@Composable
private fun RecordingRow(title: String, body: String, on: Boolean, set: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().toggleable(on, role = Role.Checkbox, onValueChange = set).heightIn(min = 48.dp).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = on, onCheckedChange = null)
        Column(Modifier.weight(1f).padding(start = 8.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(body, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** Opens Android's text-to-speech settings, where the voice, language and engine are changed. */
@Composable
internal fun ChangePhoneVoiceLink() {
    val context = LocalContext.current
    TextButton(
        onClick = { if (!PhoneVoice.openSettings(context)) nothingOpens(context) },
        contentPadding = PaddingValues(vertical = 12.dp),
        modifier = Modifier.semantics { contentDescription = "Change the phone's voice" },
    ) { Text("Change the phone's voice ›") }
}

private fun nothingOpens(context: android.content.Context) =
    Toast.makeText(context, "This phone has nothing that opens it.", Toast.LENGTH_LONG).show()

/** The phone's text-to-speech engine's name, or null without one; checked again on coming back from Android's settings. */
@Composable
private fun rememberPhoneVoice(): String? {
    val context = LocalContext.current
    var voice by remember { mutableStateOf(PhoneVoice.name(context)) }
    LifecycleResumeEffect(Unit) {
        voice = PhoneVoice.name(context)
        onPauseOrDispose {}
    }
    return voice
}

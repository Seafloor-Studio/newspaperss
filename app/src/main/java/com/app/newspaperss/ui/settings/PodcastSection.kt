package com.app.newspaperss.ui.settings

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.rememberCoroutineScope
import androidx.core.content.FileProvider
import kotlinx.coroutines.launch
import android.media.MediaPlayer
import android.net.ConnectivityManager
import androidx.annotation.RawRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.app.newspaperss.R
import com.app.newspaperss.core.listen.PodcastPace
import com.app.newspaperss.core.listen.PodcastPace.Verdict
import com.app.newspaperss.listen.KokoroState
import com.app.newspaperss.settings.ListenVoice
import com.app.newspaperss.settings.PodcastVoice
import com.app.newspaperss.settings.Settings as AppSettings
import com.app.newspaperss.ui.listen.megabytes
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/** Left of the option's text, as the radio rows' text starts. */
private val INDENT = 44.dp

/**
 * Settings › Listening's two voices: live in the phone's voice, or a podcast in Kokoro's, made
 * ahead. Picking the podcast downloads Kokoro (asking first off Wi-Fi) and checks how fast this
 * phone makes speech. Downloaded but not in use, it says what that means for the reader's paper,
 * however long ago the check finished, for them to take or leave.
 */
@Composable
internal fun ListeningVoices(
    s: AppSettings,
    vm: SettingsViewModel,
    kokoro: KokoroState?,
    size: Long?,
    phoneVoice: String?,
    onGetPhoneVoice: () -> Unit,
    onOpenNaturalVoice: () -> Unit,
) {
    val context = LocalContext.current
    var asking by rememberSaveable { mutableStateOf(false) }
    // Choosing to read live puts a failed setup aside for this visit.
    var failureSeen by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(kokoro) {
        // Null is the state not read yet (as after the app is restored), not a reason to drop the question.
        if (kokoro != null && kokoro !is KokoroState.Absent && kokoro !is KokoroState.Failed) asking = false
    }
    val samples = remember { SamplePlayer() }
    DisposableEffect(Unit) { onDispose { samples.release() } }
    val busy = kokoro is KokoroState.Waiting || kokoro is KokoroState.Downloading || kokoro is KokoroState.Checking
    val podcast = s.listenVoice == ListenVoice.PODCAST || asking || busy
    val mb = size?.let { "${it / 1_000_000} MB" } ?: "a few hundred MB"

    fun pickPodcast() {
        when (kokoro) {
            // Too slow, its verdict is already showing, with Remove.
            is KokoroState.Ready -> if (verdict(s, kokoro) != Verdict.TOO_SLOW) vm.useKokoro()
            KokoroState.Absent, is KokoroState.Failed -> {
                failureSeen = false
                if (onWifi(context)) vm.downloadKokoro(mobileData = false) else asking = true
            }
            else -> {}
        }
    }

    Column(Modifier.selectableGroup()) {
        RadioOption(
            selected = !podcast,
            title = "Your phone's voice",
            detail = phoneVoice?.let { "Starts now · $it" } ?: "No voice on this phone",
            onSelect = {
                asking = false
                failureSeen = true
                // Choosing to read live while Kokoro downloads stops it; what's arrived is kept.
                if (busy) vm.cancelKokoro()
                vm.listenLive()
            },
            sample = if (phoneVoice != null) vm::hear else null,
        )
        if (phoneVoice == null && !podcast) {
            Column(Modifier.padding(start = INDENT, bottom = 8.dp)) {
                Text("Listen can't read aloud without one. Speech Services by Google is free.", style = MaterialTheme.typography.bodyMedium)
                OutlinedButton(onClick = onGetPhoneVoice) { Text("Get Speech Services by Google") }
            }
        }
        if (phoneVoice != null) Box(Modifier.padding(start = INDENT)) { ChangePhoneVoiceLink() }
        val unsupported = (kokoro as? KokoroState.Unsupported)?.why
        RadioOption(
            selected = podcast,
            title = "A natural voice",
            detail = unsupported ?: "Kokoro · made ahead while your phone charges · $mb",
            enabled = unsupported == null,
            onSelect = ::pickPodcast,
            sample = if (unsupported != null) null else ({ samples.play(context, sampleOf(s.podcastVoice)) }),
        )
    }

    when {
        asking && (kokoro == KokoroState.Absent || kokoro is KokoroState.Failed) -> Step("You're not on Wi-Fi") {
            Text("Kokoro is a one-time $mb download. Use mobile data for it, or wait and download it when you're on Wi-Fi?")
            Buttons {
                OutlinedButton(onClick = { asking = false; vm.downloadKokoro(mobileData = false) }) { Text("Wait for Wi-Fi") }
                Button(onClick = { asking = false; vm.downloadKokoro(mobileData = true) }) { Text("Use mobile data") }
            }
        }
        kokoro is KokoroState.Waiting -> Step(
            when {
                kokoro.retrying -> "Trying again shortly"
                kokoro.wifi -> "Waiting for Wi-Fi"
                else -> "Waiting for a connection"
            },
        ) {
            Text(
                if (kokoro.retrying) {
                    "The download stopped part way. It carries on by itself in a few minutes${if (kokoro.wifi) ", on Wi-Fi" else ""}, keeping what's arrived."
                } else {
                    "Kokoro ($mb) will download by itself${if (kokoro.wifi) " on the next Wi-Fi" else " once the phone is online"}."
                },
            )
            Buttons {
                if (kokoro.wifi) OutlinedButton(onClick = { vm.downloadKokoro(mobileData = true) }) { Text("Use mobile data") }
                TextButton(onClick = vm::cancelKokoro) { Text("Cancel") }
            }
        }
        kokoro is KokoroState.Downloading -> Step("Downloading Kokoro") {
            LinearProgressIndicator(progress = { if (kokoro.total > 0) kokoro.got.toFloat() / kokoro.total else 0f }, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp))
            Text("${kokoro.got / 1_000_000} of ${kokoro.total / 1_000_000} MB. Then about 20 seconds to see how fast this phone makes speech.")
            TextButton(onClick = vm::cancelKokoro) { Text("Cancel") }
        }
        kokoro is KokoroState.Checking -> Step("Seeing how fast this phone is…") {
            Text("About 20 seconds. Kokoro is making a short paragraph.")
        }
        kokoro is KokoroState.Failed && !failureSeen -> Step("Kokoro isn't set up") {
            Text(kokoro.message)
            Buttons { OutlinedButton(onClick = ::pickPodcast) { Text("Try again") } }
        }
        kokoro is KokoroState.Ready && s.listenVoice == ListenVoice.PODCAST -> NaturalVoiceLink(s, vm, onOpenNaturalVoice)
        kokoro is KokoroState.Ready -> CheckResult(s, kokoro, mb, onUse = vm::useKokoro, onRemove = vm::removeKokoro)
    }
    // A download cancelled or failed keeps what arrived, so the next one carries on from it:
    // without this nothing on the screen frees that space.
    val leftover by vm.kokoroLeftover.collectAsStateWithLifecycle()
    if (leftover > 0 && !asking) {
        Column(Modifier.padding(start = INDENT)) {
            TextButton(onClick = vm::removeKokoro) { Text("Remove what's downloaded") }
            Note("${megabytes(leftover)} of Kokoro is on this phone. A new download carries on from it.")
        }
    }
}

@Composable
internal fun RadioOption(selected: Boolean, title: String, detail: String, onSelect: () -> Unit, sample: (() -> Unit)?, enabled: Boolean = true) {
    Row(
        Modifier.fillMaxWidth().selectable(selected, enabled = enabled, role = Role.RadioButton, onClick = onSelect).heightIn(min = 48.dp).padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (sample != null) OutlinedButton(onClick = sample, modifier = Modifier.padding(start = 8.dp)) { Text("Hear it") }
    }
}

/** A step under the podcast option: what's happening, and what can be done about it. */
@Composable
private fun Step(title: String, content: @Composable () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth().padding(start = INDENT, top = 4.dp, bottom = 8.dp),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            // Only the step is announced as it changes, not each megabyte under it.
            Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            content()
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Buttons(content: @Composable () -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { content() }
}

/** What the check found, in this reader's terms: how long their paper takes to make here. */
@Composable
private fun CheckResult(s: AppSettings, kokoro: KokoroState.Ready, size: String, onUse: () -> Unit, onRemove: () -> Unit) {
    val paper = s.edition.minutes
    val time = SettingsSummary.aboutTime(PodcastPace.minutesToMake(paper, kokoro.pace))
    when (val verdict = verdict(s, kokoro)) {
        Verdict.CAN, Verdict.SLOW -> Step(if (verdict == Verdict.CAN) "This phone can do it" else "This phone is slow at it, but it can") {
            Text(
                if (verdict == Verdict.CAN) {
                    "Your $paper-minute paper takes $time to make here, while charging." + earlier(s, kokoro)
                } else {
                    "Your $paper-minute paper takes $time to make here." + earlier(s, kokoro) + " Leave the phone charging overnight."
                },
            )
            Buttons {
                Button(onClick = onUse) { Text("Use it") }
                OutlinedButton(onClick = onRemove) { Text("Remove it") }
            }
        }
        Verdict.TOO_SLOW -> Step("Too slow on this phone") {
            Text("Your $paper-minute paper would take $time to make here, more than a night can give it. Listen keeps using your phone's voice.")
            val fits = PodcastPace.longestPaper(kokoro.pace)
            if (fits >= MIN_PAPER) {
                Text("A shorter paper might fit: $fits minutes would take ${SettingsSummary.aboutTime(PodcastPace.minutesToMake(fits, kokoro.pace))}.")
            }
            Buttons { Button(onClick = onRemove) { Text("Remove Kokoro ($size)") } }
        }
    }
}

/** How much earlier scheduled editions would start for the podcast, if any are scheduled. */
private fun earlier(s: AppSettings, kokoro: KokoroState.Ready): String {
    if (!s.scheduleEnabled) return ""
    val minutes = PodcastPace.earlier(s.edition.minutes, kokoro.pace, s.podcastPaceMeasured)
    val ready = s.schedule.time.format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT))
    return " Scheduled editions will start $minutes minutes earlier, so the audio is ready by $ready."
}

/**
 * Under the natural voice in use, the way to its own page: the voice picked, and the space its
 * audio takes. Its voices and the rest are kept there, so Listening stays one screen.
 */
@Composable
private fun NaturalVoiceLink(s: AppSettings, vm: SettingsViewModel, onOpen: () -> Unit) {
    val made by vm.podcastBytes.collectAsStateWithLifecycle()
    val downloaded by vm.recordingBytes.collectAsStateWithLifecycle()
    val audio = ((made ?: 0L) + (downloaded ?: 0L)).takeIf { it > 0 }?.let { " · ${megabytes(it)} of audio" }.orEmpty()
    Row(
        Modifier.fillMaxWidth().padding(start = INDENT).clickable(role = Role.Button, onClick = onOpen).heightIn(min = 48.dp).padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text("Voices and audio", style = MaterialTheme.typography.bodyLarge)
            Text("${s.podcastVoice.label}$audio", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/**
 * Settings › Listening › Voices and audio: the natural voice in use, its voices, what a paper
 * costs on this phone, its audio and log, and removing it. Once it's no longer in use (removed,
 * say), there's nothing here, and the page goes back to Listening.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NaturalVoiceScreen(vm: SettingsViewModel, onBack: () -> Unit, onGone: () -> Unit = onBack) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val kokoro by vm.kokoro.collectAsStateWithLifecycle()
    val size by vm.kokoroSize.collectAsStateWithLifecycle()
    val s = settings
    val ready = kokoro as? KokoroState.Ready
    val inUse = s != null && ready != null && s.listenVoice == ListenVoice.PODCAST
    // Null is a state not read yet, as after the app is restored: not a reason to leave.
    val gone = s != null && kokoro != null && !inUse
    LaunchedEffect(gone) { if (gone) onGone() }
    val samples = remember { SamplePlayer() }
    DisposableEffect(Unit) { onDispose { samples.release() } }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Voices and audio") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") } },
            )
        },
    ) { padding ->
        if (!inUse || s == null || ready == null) return@Scaffold
        Column(Modifier.padding(padding).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 8.dp)) {
            Podcast(s, vm, ready, size?.let { "${it / 1_000_000} MB" } ?: "a few hundred MB", samples)
        }
    }
}

/** Kokoro in use: its voices, what a paper costs on this phone, and removing it. */
@Composable
private fun Podcast(s: AppSettings, vm: SettingsViewModel, kokoro: KokoroState.Ready, size: String, samples: SamplePlayer) {
    val context = LocalContext.current
    Column(Modifier.selectableGroup()) {
        PodcastVoice.entries.forEach { voice ->
            RadioOption(
                selected = s.podcastVoice == voice,
                title = voice.label,
                detail = voice.accent,
                onSelect = { vm.setPodcastVoice(voice) },
                sample = { samples.play(context, sampleOf(voice)) },
            )
        }
        Note(
            "On this phone, your ${s.edition.minutes}-minute paper takes ${SettingsSummary.aboutTime(PodcastPace.minutesToMake(s.edition.minutes, kokoro.pace))} to make.",
            Modifier.padding(top = 4.dp),
        )
        Note("Listen plays an article in the natural voice once its audio is made, and in your phone's voice until then.", Modifier.padding(top = 4.dp))
        DeleteAudio(vm)
        TextButton(onClick = vm::removeKokoro, modifier = Modifier.padding(top = 4.dp)) { Text("Remove Kokoro") }
        Note("Frees $size. Listen goes back to your phone's voice.")
        PodcastLogButton(vm)
    }
}

/**
 * The space Listen's audio takes, the natural voice's and the recordings downloaded, and deleting
 * all of it while keeping Kokoro. Hidden with none of either. With only downloads it says so: on
 * a phone without the natural voice "all audio" would name something it has never had.
 */
@Composable
internal fun DeleteAudio(vm: SettingsViewModel) {
    val made = vm.podcastBytes.collectAsStateWithLifecycle().value ?: 0L
    val downloaded = vm.recordingBytes.collectAsStateWithLifecycle().value ?: 0L
    val bytes = made + downloaded
    if (bytes == 0L) return
    var asking by rememberSaveable { mutableStateOf(false) }
    val what = if (made > 0) "Delete all audio" else "Delete downloaded recordings"
    TextButton(onClick = { asking = true }, modifier = Modifier.padding(top = 4.dp)) { Text(what) }
    Note(
        when {
            downloaded == 0L -> "Audio takes ${megabytes(made)}. Each edition's can also be deleted on its page."
            made == 0L -> "Downloaded recordings take ${megabytes(downloaded)}. Each goes with its edition."
            else -> "Audio takes ${megabytes(bytes)}: ${megabytes(made)} made in the natural voice, and ${megabytes(downloaded)} of downloaded recordings. " +
                "Each edition's made audio can also be deleted on its page."
        },
    )
    if (asking) {
        AlertDialog(
            onDismissRequest = { asking = false },
            title = { Text("$what?") },
            text = {
                Text(
                    "It frees ${megabytes(bytes)}." +
                        (if (made > 0) " Editions play in your phone's voice, and Kokoro stays, so the audio can be made again." else "") +
                        (if (downloaded > 0) " Recordings play from the web: the ones deleted aren't downloaded again, later editions' are." else ""),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    asking = false
                    vm.deleteAudio()
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { asking = false }) { Text("Cancel") } },
        )
    }
}

/**
 * What the making and the recordings did, run by run, to share with whoever's fixing it.
 * [onlyWithLines] on Listening, where it stands in for the Voices and audio page: an empty log
 * isn't offered. Read once, so a first line written while the page is open shows on the next visit.
 */
@Composable
internal fun PodcastLogButton(vm: SettingsViewModel, onlyWithLines: Boolean = false) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var lines by remember { mutableStateOf<List<String>?>(null) }
    var open by rememberSaveable { mutableStateOf(false) }
    val any by produceState(initialValue = !onlyWithLines) { if (onlyWithLines) value = vm.podcastLog().isNotEmpty() }
    if (!any) return
    LaunchedEffect(open) { lines = if (open) vm.podcastLog() else null }
    TextButton(onClick = { open = true }, modifier = Modifier.padding(top = 4.dp)) { Text("Audio log") }
    if (!open) return
    val text = lines?.joinToString("\n")
    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text("Audio log") },
        text = {
            Text(
                when {
                    text == null -> "Reading…"
                    text.isEmpty() -> "Nothing made yet."
                    else -> text
                },
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                modifier = Modifier.verticalScroll(rememberScrollState()),
            )
        },
        confirmButton = {
            TextButton(
                onClick = {
                    // The file, not the text: the screen shows a couple of nights and the log keeps a
                    // fortnight, which is more than an intent carries as an extra.
                    scope.launch {
                        // A log outside the folder file_paths declares has no content:// uri: the
                        // text on the screen is less than the file, but better than a crash.
                        val uri = vm.podcastLogFile()?.let {
                            runCatching { FileProvider.getUriForFile(context, "${context.packageName}.files", it) }.getOrNull()
                        }
                        val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                        if (uri == null) {
                            send.putExtra(Intent.EXTRA_TEXT, text)
                        } else {
                            send.putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        // E-reader firmware may lack the chooser.
                        runCatching { context.startActivity(Intent.createChooser(send, "Share the audio log")) }
                    }
                },
                enabled = !text.isNullOrEmpty(),
            ) { Text("Share") }
        },
        dismissButton = { TextButton(onClick = { open = false }) { Text("Close") } },
    )
}

@Composable
internal fun Note(text: String, modifier: Modifier = Modifier) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = modifier)
}

private fun verdict(s: AppSettings, kokoro: KokoroState.Ready) = PodcastPace.verdict(s.edition.minutes, kokoro.pace)

/** Too short a paper to suggest: Your edition's smallest size. */
private const val MIN_PAPER = SettingsViewModel.MIN_MINUTES

/** Off Wi-Fi (or offline), a big download asks first. */
private fun onWifi(context: Context): Boolean = context.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered == false

@RawRes
private fun sampleOf(voice: PodcastVoice): Int = when (voice) {
    PodcastVoice.HEART -> R.raw.kokoro_sample_heart
    PodcastVoice.MICHAEL -> R.raw.kokoro_sample_michael
    PodcastVoice.EMMA -> R.raw.kokoro_sample_emma
    PodcastVoice.GEORGE -> R.raw.kokoro_sample_george
}

/**
 * Clips made with Kokoro and shipped with the app, so a voice can be heard before downloading it.
 * One at a time, and held while it plays: a MediaPlayer nothing refers to can be collected mid-word.
 */
private class SamplePlayer {
    private var player: MediaPlayer? = null

    fun play(context: Context, @RawRes sample: Int) {
        release()
        player = MediaPlayer.create(context, sample)?.apply {
            setOnCompletionListener { done -> if (player === done) release() }
            start()
        }
    }

    fun release() {
        player?.release()
        player = null
    }
}

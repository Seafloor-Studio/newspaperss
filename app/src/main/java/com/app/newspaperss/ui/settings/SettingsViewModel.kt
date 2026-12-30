package com.app.newspaperss.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.app.newspaperss.core.edition.Ordering
import com.app.newspaperss.data.TtrssStatus
import com.app.newspaperss.listen.KokoroState
import com.app.newspaperss.listen.PodcastSetup
import com.app.newspaperss.listen.RecordingDownloads
import com.app.newspaperss.settings.DeliveryMethod
import com.app.newspaperss.settings.KeptEditions
import com.app.newspaperss.settings.ListenVoice
import com.app.newspaperss.settings.PodcastVoice
import com.app.newspaperss.settings.Device
import com.app.newspaperss.settings.DownloadRecordings
import com.app.newspaperss.settings.PreviewTextSize
import com.app.newspaperss.settings.Recordings
import com.app.newspaperss.settings.Settings
import com.app.newspaperss.settings.SettingsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.DayOfWeek
import java.time.LocalTime

class SettingsViewModel(
    private val store: SettingsStore,
    /** The tt-rss account, for the "Where your feeds live" row. */
    ttrss: Flow<TtrssStatus> = flowOf(TtrssStatus.NONE),
    /** Says a line in the phone's voice at a speed: Settings › Listening's sample. */
    private val hear: (text: String, speed: Float) -> Unit = { _, _ -> },
    /** The podcast's voice; null hides the podcast, as release builds do until it's been tried on a real phone. */
    val podcast: PodcastSetup? = null,
    /** Downloading the recordings Listen plays; null where it plays none, as in release builds. */
    private val downloads: RecordingDownloads? = null,
    /** How many editions would lose their files if only the newest [keep] kept theirs. */
    private val losingFiles: suspend (keep: Int) -> Int = { 0 },
    /** Clears out the files of all but the newest [keep] editions now, on work that outlives this screen. */
    private val clearOut: (keep: Int) -> Unit = {},
    /** Called after every change so the edition timer follows the schedule. */
    private val onChanged: (Settings) -> Unit,
) : ViewModel() {
    val settings: StateFlow<Settings?> = store.settings.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** Kokoro's download size, from its manifest: read off the main thread. */
    val kokoroSize: StateFlow<Long?> = (podcast?.let { setup -> flow { emit(setup.size) }.flowOn(Dispatchers.IO) } ?: flowOf(null))
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val kokoro: StateFlow<KokoroState?> = (podcast?.state ?: flowOf(null)).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private val kokoroRemoved = MutableStateFlow(0)

    /**
     * What a download that stopped or failed left on the phone, in bytes: zero while Kokoro is
     * set up or on its way. Counted on a phone Kokoro no longer supports too, where nothing else
     * would free it. Removing it changes no setup state, hence the count.
     */
    val kokoroLeftover: StateFlow<Long> = combine(kokoro, kokoroRemoved) { state, _ ->
        if (state == KokoroState.Absent || state is KokoroState.Failed || state is KokoroState.Unsupported) podcast?.onDisk() ?: 0L else 0L
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0L)

    val ttrssStatus: StateFlow<TtrssStatus> = ttrss.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), TtrssStatus.NONE)

    private fun update(transform: (Settings) -> Settings) {
        viewModelScope.launch {
            store.update(transform)
            onChanged(store.current())
        }
    }

    fun setMinutes(minutes: Int) = update { it.copy(edition = it.edition.copy(minutes = minutes.coerceIn(MIN_MINUTES, MAX_MINUTES))) }
    fun setMaxPerSource(max: Int) = update { it.copy(edition = it.edition.copy(maxPerSource = max.coerceIn(1, MAX_PER_SOURCE))) }
    fun setOrdering(ordering: Ordering) = update { it.copy(edition = it.edition.copy(ordering = ordering)) }
    fun setScheduleEnabled(enabled: Boolean) = update { it.copy(scheduleEnabled = enabled) }
    fun setTime(time: LocalTime) = update { it.copy(schedule = it.schedule.copy(time = time)) }
    fun toggleDay(day: DayOfWeek) = update {
        val days = it.schedule.days.let { d -> if (day in d) d - day else d + day }
        it.copy(schedule = it.schedule.copy(days = days))
    }
    fun useShare() = update { it.copy(delivery = DeliveryMethod.SHARE) }
    fun useKindleEmail() = update { it.copy(delivery = DeliveryMethod.KINDLE_EMAIL) }

    // Saved without telling the timer: none of these change when editions are made.
    fun setKindleEmail(address: String) {
        viewModelScope.launch { store.update { it.copy(kindleEmail = address.trim().ifEmpty { null }) } }
    }

    fun setPreviewTextSize(size: PreviewTextSize) {
        viewModelScope.launch { store.update { it.copy(previewTextSize = size) } }
    }

    /** What choosing to keep [keep] editions would remove: asked before a smaller number is saved. */
    suspend fun losingFiles(keep: Int): Int = losingFiles.invoke(keep)

    /**
     * A smaller number frees its space now rather than after the next edition; a larger one
     * can't bring files back, and holds from here on.
     */
    fun setKeepEditions(keep: Int) {
        if (keep !in KeptEditions.CHOICES) return
        viewModelScope.launch {
            // To the end even if the page is left meanwhile: the reader was told the files would go,
            // and a number saved without them going would wait for the next edition to be true.
            withContext(NonCancellable) {
                var fewer = false
                store.update {
                    fewer = keep < it.keepEditions
                    it.copy(keepEditions = keep)
                }
                if (fewer) clearOut(keep)
            }
        }
    }

    fun setListenSpeed(speed: Float) {
        viewModelScope.launch { store.update { it.copy(listenSpeed = speed) } }
    }

    fun setRecordings(change: (Recordings) -> Recordings) {
        viewModelScope.launch {
            var lastOneOff = false
            store.update {
                val now = change(it.recordings)
                lastOneOff = now == Recordings.NONE && it.recordings != Recordings.NONE
                it.copy(recordings = now)
            }
            // A kind ticked has recordings to download that weren't wanted before. The last one
            // unticked takes the place of a run under way, which would fetch the rest of its
            // edition's list while the screen says nothing is downloaded.
            downloads?.request(changed = lastOneOff)
        }
    }

    fun setDownloadRecordings(which: DownloadRecordings) {
        viewModelScope.launch {
            // To the end though Settings is left meanwhile: Never stops the work first, then clears
            // out what had part arrived, and stopped half way that would wait for the next edition.
            withContext(NonCancellable) {
                var changed = false
                store.update {
                    changed = it.downloadRecordings != which
                    it.copy(downloadRecordings = which)
                }
                // The choice it already was, tapped again: asking would start a download under way over.
                if (changed) downloads?.request(changed = true)
            }
        }
    }

    fun setDownloadOnMobileData(on: Boolean) {
        viewModelScope.launch {
            var changed = false
            store.update {
                changed = it.downloadOnMobileData != on
                it.copy(downloadOnMobileData = on)
            }
            if (changed) downloads?.request(changed = true)
        }
    }

    fun listenLive() {
        // Tapped while it's already chosen (as when stopping a download): nothing to save.
        if (settings.value?.listenVoice == ListenVoice.PHONE) return
        viewModelScope.launch { store.update { it.copy(listenVoice = ListenVoice.PHONE) } }
    }

    fun setPodcastVoice(voice: PodcastVoice) {
        viewModelScope.launch { store.update { it.copy(podcastVoice = voice) } }
    }

    fun downloadKokoro(mobileData: Boolean) = podcast?.download(mobileData)

    fun cancelKokoro() = podcast?.cancel()

    fun useKokoro() {
        viewModelScope.launch { podcast?.use() }
    }

    /** What the podcast's making did, newest first: the screen's worth, not every day kept. */
    suspend fun podcastLog(): List<String> = withContext(Dispatchers.IO) { podcast?.log?.read().orEmpty().asReversed() }

    /** Every day kept, in one file to share: weeks of it is more than an intent will carry as text. */
    suspend fun podcastLogFile(): File? = withContext(Dispatchers.IO) { podcast?.log?.export() }

    /** The space podcasts take, in bytes; null without the podcast. */
    val podcastBytes: StateFlow<Long?> = (podcast?.podcastBytes ?: flowOf(null)).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** The space downloaded recordings take, in bytes; null without them. */
    val recordingBytes: StateFlow<Long?> = (downloads?.bytes ?: flowOf(null)).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** Deletes the audio made in the natural voice and the recordings downloaded. */
    fun deleteAudio() {
        viewModelScope.launch {
            podcast?.deletePodcasts()
            downloads?.deleteAll()
        }
    }

    fun removeKokoro() {
        viewModelScope.launch {
            podcast?.remove()
            kokoroRemoved.update { it + 1 }
        }
    }

    fun hear() {
        val s = settings.value ?: return
        hear(SAMPLE, s.listenSpeed)
    }

    fun setMailApp(packageName: String?) {
        viewModelScope.launch { store.update { it.copy(mailApp = packageName) } }
    }
    fun useFolder(uri: String, name: String) = update { it.copy(delivery = DeliveryMethod.FOLDER, folderUri = uri, folderName = name) }
    fun setDevice(device: Device) = update { it.copy(device = device) }

    companion object {
        const val MIN_MINUTES = 5
        const val MAX_MINUTES = 120
        const val MAX_PER_SOURCE = 10
        const val SAMPLE = "This is how your paper sounds, read aloud in your phone's voice."
    }
}

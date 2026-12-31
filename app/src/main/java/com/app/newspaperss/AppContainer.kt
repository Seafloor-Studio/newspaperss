package com.app.newspaperss

import android.content.Context
import androidx.annotation.OptIn
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import com.app.newspaperss.data.feedMovesData
import com.app.newspaperss.data.ttrssData
import com.app.newspaperss.settings.settingsData
import com.app.newspaperss.core.extract.ArticleExtractor
import com.app.newspaperss.core.feed.FeedFinder
import com.app.newspaperss.core.net.HttpClient
import com.app.newspaperss.core.net.OkHttpHttpClient
import com.app.newspaperss.data.AesGcmCipher
import com.app.newspaperss.data.AppDatabase
import com.app.newspaperss.data.EditionRepository
import com.app.newspaperss.data.FeedMoves
import com.app.newspaperss.data.FeedSync
import com.app.newspaperss.data.ReadingListRepository
import com.app.newspaperss.data.ReadingListTitles
import com.app.newspaperss.data.ReadingTimes
import com.app.newspaperss.data.SecretCipher
import com.app.newspaperss.data.SourceKind
import com.app.newspaperss.data.SourceRepository
import com.app.newspaperss.data.TtrssAccountStore
import com.app.newspaperss.data.TtrssRepository
import com.app.newspaperss.data.TtrssSubscriptions
import com.app.newspaperss.edition.AndroidImageEncoder
import com.app.newspaperss.edition.BlockedAnswers
import com.app.newspaperss.edition.FetchTally
import com.app.newspaperss.edition.CoverRenderer
import com.app.newspaperss.edition.EditionBuilder
import com.app.newspaperss.edition.EditionRun
import com.app.newspaperss.delivery.FolderDelivery
import com.app.newspaperss.delivery.KindleSends
import com.app.newspaperss.notify.Notifier
import com.app.newspaperss.settings.SettingsStore
import com.app.newspaperss.edition.ExtractorContentProvider
import com.app.newspaperss.listen.ClipSpeaker
import com.app.newspaperss.listen.ListenBook
import com.app.newspaperss.listen.ListenPlayer
import com.app.newspaperss.listen.ListenState
import com.app.newspaperss.listen.ListenService
import com.app.newspaperss.listen.Listening
import com.app.newspaperss.listen.Speaker
import com.app.newspaperss.listen.StoredListenProgress
import com.app.newspaperss.ui.edition.ReadingPlaces
import kotlinx.coroutines.flow.first
import com.app.newspaperss.ui.edition.followTheVoice
import com.app.newspaperss.ui.edition.placeKey
import com.app.newspaperss.ui.edition.untimed
import com.app.newspaperss.ui.edition.StoredReadingPlaces
import com.app.newspaperss.listen.SystemSpeaker
import com.app.newspaperss.listen.AudioLengths
import com.app.newspaperss.listen.KokoroDownload
import com.app.newspaperss.listen.ListenPosition
import com.app.newspaperss.listen.ReadingSpeaker
import com.app.newspaperss.listen.RecordingDownloads
import com.app.newspaperss.listen.RecordingStore
import com.app.newspaperss.listen.Outcome
import com.app.newspaperss.listen.Readings
import com.app.newspaperss.listen.StoredReadingChoices
import com.app.newspaperss.listen.StreamAudio
import com.app.newspaperss.listen.kokoroEngine
import com.app.newspaperss.listen.KokoroInstall
import com.app.newspaperss.listen.KokoroSupport
import com.app.newspaperss.listen.KokoroTrial
import com.app.newspaperss.listen.PodcastSetup
import com.app.newspaperss.listen.PodcastLog
import com.app.newspaperss.listen.PodcastMaker
import com.app.newspaperss.listen.PodcastStore
import com.app.newspaperss.listen.ProcessDeaths
import com.app.newspaperss.listen.Podcasts
import com.app.newspaperss.listen.AacEncoder
import com.app.newspaperss.work.PodcastWorker
import com.app.newspaperss.work.RecordingWorker
import com.app.newspaperss.settings.PodcastVoice
import com.app.newspaperss.work.KokoroWorker
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import com.app.newspaperss.work.MoveFeedsWorker
import com.app.newspaperss.work.ReadingListTitleWorker
import com.app.newspaperss.work.TtrssMarkReadWorker
import java.io.File
import android.util.Log
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import com.app.newspaperss.listen.EpisodeAfter
import com.app.newspaperss.listen.EpisodesAfter
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.SharingStarted
import com.app.newspaperss.settings.ListenVoice
import com.app.newspaperss.listen.Media3Audio
import com.app.newspaperss.listen.MediaPlayerChime
import com.app.newspaperss.listen.PodcastSpeaker

/** Manual dependency injection: one instance of each service for the app's lifetime. */
class AppContainer(
    context: Context,
    val http: HttpClient = OkHttpHttpClient(OkHttpHttpClient.defaultClient(File(context.cacheDir, "http"))),
    val db: AppDatabase = AppDatabase.open(context),
    cipher: SecretCipher = AesGcmCipher.androidKeystore(),
    markTtrssRead: (editionId: Long) -> Unit = { TtrssMarkReadWorker.enqueue(context, it) },
    markTtrssArticleRead: (articleId: Long) -> Unit = { TtrssMarkReadWorker.enqueueArticle(context, it) },
    fetchReadingListTitles: (articleIds: List<Long>) -> Unit = { ReadingListTitleWorker.enqueue(context, it) },
    moveFeeds: () -> Unit = { MoveFeedsWorker.enqueue(context) },
    speaker: () -> Speaker = { SystemSpeaker(context) },
    private val connectListening: () -> Unit = { ListenService.connect(context) },
    private val kokoroInstall: KokoroInstall = KokoroInstall.of(context),
    // Its own client: the shared one's cache would try to keep a 325 MB model. A test passes one
    // pointed at its own server, since the real files are 325 MB and come from Hugging Face.
    private val newKokoroDownload: (KokoroInstall) -> KokoroDownload =
        { KokoroDownload(OkHttpClient.Builder().readTimeout(1, TimeUnit.MINUTES).build(), it) },
    downloadRecordings: (mobileData: Boolean, replace: Boolean) -> Unit = { mobileData, replace -> RecordingWorker.enqueue(context, mobileData, replace) },
    stopDownloadingRecordings: () -> Unit = { RecordingWorker.cancel(context) },
    installedBuild: Int? = DebugUpdates.buildOf(runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull()),
    // Process-wide, made once from the first context: a test passes its own so nothing it stores
    // reaches the next test, or writes into a folder that test has already deleted.
    settingsData: DataStore<Preferences> = context.settingsData,
    ttrssData: DataStore<Preferences> = context.ttrssData,
    feedMovesData: DataStore<Preferences> = context.feedMovesData,
) {
    private val editionsDir = File(context.filesDir, "editions")
    /** Which articles the reader turned back to the voice; cleared with their edition's book. */
    private val readingChoices = StoredReadingChoices(context)
    /** For work that must outlive the screen that started it, like saving a shared link. */
    val appScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main +
            // Nothing waits on these launches: a failure (a full disk, a database error) is logged
            // rather than crashing the app in the background.
            CoroutineExceptionHandler { _, e -> Log.w("newspaperss", "Background work failed: ${e.javaClass.name}") },
    )
    val sources = SourceRepository(db)
    val readingList = ReadingListRepository(db, onUntitled = fetchReadingListTitles)
    val readingListTitles = ReadingListTitles(db, http)
    val readingTimes = ReadingTimes(db, readingListTitles, context.getSharedPreferences("reading-times", Context.MODE_PRIVATE))
    val notifier = Notifier(context)
    val kindleSends = KindleSends()
    // A sent edition's Ready notification comes down: its Send would offer an edition already sent.
    val editions = EditionRepository(db, editionsDir, retiring = { feedMoves.retiringIds() }, onDelivered = notifier::dismissFor, onTtrssChanged = markTtrssRead, onTtrssArticleChanged = markTtrssArticleRead, kindleSends = kindleSends,
        // Only if Listen has started: it isn't made just to be told.
        onFileGone = { id ->
            if (listenMade.isInitialized()) appScope.launch { listen.forget(id) }
            appScope.launch(Dispatchers.IO) {
                podcastStore.delete(id)
                recordingStore.delete(id)
                readingChoices.forget(id)
            }
        },
    )
    /**
     * Clears out the files of all but the newest [keep] editions now, when the reader asks for
     * fewer in Settings: the space is freed then, not after the next edition.
     */
    fun clearOutEditions(keep: Int): Job = appScope.launch(Dispatchers.IO) { editions.pruneFiles(keep) }

    /**
     * Takes down the Ready notification of an edition that finishes on the phone, as a sent one's
     * comes down: its Send would nag for a paper with nothing left to send. Watched rather than
     * done where a mark is tapped: an edition finishes from its contents, a source's page, the
     * article view, Listen and a sync alike.
     */
    fun dismissFinished(): Job = appScope.launch {
        editions.observeFinished().collect { finished -> finished.keys.forEach(notifier::dismissFor) }
    }

    val feedFinder = FeedFinder(http)
    private val ttrssAccounts = TtrssAccountStore(ttrssData, cipher)
    val ttrss = TtrssRepository(db, http, ttrssAccounts, sources)
    val ttrssSubscriptions = TtrssSubscriptions(ttrss, appScope)
    val feedMoves = FeedMoves(feedMovesData, db, ttrss, schedule = moveFeeds)
    val feedSync = FeedSync(db, http, ttrssAccounts = ttrssAccounts, onUntitled = fetchReadingListTitles, episodesOn = EPISODES)
    /** What sites answered when they turned the app away, for Send for a look; kept in debug builds only. */
    private val blockedAnswers: BlockedAnswers? = if (EPISODES) BlockedAnswers(File(context.filesDir, "blocked-answers.json")) else null
    private val fetchTally: FetchTally? = if (EPISODES) FetchTally(File(context.filesDir, "fetch-tally.json")) else null

    /** What Send for a look adds for an article its site turned the app away from: the answer, and how often that site does. */
    fun blockedReport(url: String): String? = blockedAnswers?.find(url)?.let { answer -> listOfNotNull(answer, fetchTally?.line(url)).joinToString("\n") }
    private val content = ExtractorContentProvider(
        ArticleExtractor(http), http, AndroidImageEncoder(), onPaidOnly = sources::markPaidOnly, onUnreadable = db.articles()::setUnreadable,
        onBlocked = { url, answer -> blockedAnswers?.record(url, answer) },
        onPageAnswer = { url, turnedAway -> fetchTally?.record(url, turnedAway) },
    ) { sourceId, originId, evidence, text ->
        sources.recordFullText(sourceId, originId, evidence, text.check, text.day)
    }
    private val audioLengths = AudioLengths(db, http)
    val editionBuilder = EditionBuilder(
        db, content, editionsDir, cover = CoverRenderer()::render, retiring = feedMoves::retiringIds, onReleased = notifier::dismissFor,
    )
    val settings = SettingsStore(settingsData)
    /** A live build fetching and installing newer builds; nothing in a release build. */
    val selfUpdates = selfUpdater(context, installedBuild, appScope) { listenMade.isInitialized() && listen.state.value.playing }
    val debugUpdates = DebugUpdates(http, context.getSharedPreferences("debug-updates", Context.MODE_PRIVATE), installedBuild, onNewer = selfUpdates::newerBuild)
    private val folderDelivery = FolderDelivery(context.contentResolver)
    val editionRun = EditionRun(settings, feedSync, editionBuilder, editions, folderDelivery, notifier,
        // Scheduled editions only: one made by hand gets its podcast when asked.
        onBuilt = { id, scheduled ->
            // After delivery: the paper doesn't wait for something only Listen uses. Before the
            // podcast: what's said before an episode says its length, which its clip must match.
            if (EPISODES) audioLengths.measureEdition(id)
            if (scheduled) podcasts.request(id)
            // After the lengths: which recordings play is decided by them.
            if (EPISODES) recordingDownloads.request()
        },
    )

    private val listenProgress = StoredListenProgress(context)

    /** Where each article being read was left. */
    val readingPlaces: ReadingPlaces = StoredReadingPlaces(context)
    private val listenSettings by lazy { settings.settings.stateIn(appScope, SharingStarted.Eagerly, null) }

    /**
     * Playback's entries in the podcast log, written off the main thread (the maker may hold the
     * log's lock), one at a time so they stay in order.
     */
    private val logWriter = Dispatchers.IO.limitedParallelism(1)
    private val logPlaying: (String) -> Unit = { message -> appScope.launch(logWriter) { podcastLog.add(message) } }

    /** The recordings that play in an article's place (debug builds; see [ReadingSpeaker]). */
    private val readings = Readings(db, choices = { settings.current().recordings }, log = logPlaying)

    /** Plays a recording, from the web or its download. Focus is [ListenService]'s, as for the phone's voice. */
    private val readingPlayer: () -> Player = { newReadingPlayer(context) }

    /** Listen's voice, with an article's recording in its place where it has one. */
    private val readingSpeaker by lazy {
        // What's said around a recording in the natural voice too, where it's made.
        val voice = ClipSpeaker(listenSpeaker, Media3Audio(podcastPlayer)) { editionId, text -> podcastStore.clip(editionId, text)?.takeIf { podcastInUse() } }
        ReadingSpeaker(voice, StreamAudio(readingPlayer), { id, page -> readings.of(id)?.at(page) }, readingChoices, log = logPlaying, preludeAt = { id, page -> readings.of(id)?.preludeAt(page) }, downloaded = recordingStore::file)
    }

    /**
     * The article whose recording plays, or was turned back to the voice, while it's the one
     * playing. Never made in a release build: it takes over the voice's listener, which the
     * player there has.
     */
    val readingNow: StateFlow<ReadingSpeaker.Now?> get() = if (EPISODES) readingSpeaker.now else MutableStateFlow(null)

    /** Turns the article Listen is on back to the voice, or to its recording, and plays on from where it is. */
    fun useVoiceInstead(instead: Boolean) {
        if (!EPISODES) return
        val state = listen.state.value
        val editionId = state.editionId ?: return
        readingSpeaker.setVoiceInstead(editionId, state.at.page, instead, state.at.line)
        // Paused, the choice waits for Play, which asks the speaker afresh: a seek would start it.
        if (state.playing) listen.seek(state.at)
        // After the seek, and off this thread: the voice reads on at once, and asking for the page's
        // audio waits for the store, which the maker can hold for as long as a file takes to copy.
        if (instead) appScope.launch { runCatching { podcasts.voiceChosen(editionId, state.at.page) } }
    }

    /** Listen's voice: a made podcast where there is one, the phone's elsewhere. */
    private val listenSpeaker by lazy {
        PodcastSpeaker(speaker(), podcastStore, Media3Audio(podcastPlayer), log = logPlaying, voiceInstead = readingChoices::voiceInstead, inUse = podcastInUse)
    }

    /** Listen is to play the natural voice's audio where it's made. */
    private val podcastInUse: () -> Boolean = {
        // Just after the app starts, before the store's first value: read it, or a made article
        // would play in the phone's voice.
        (listenSettings.value ?: runCatching { runBlocking { settings.current() } }.getOrNull())?.listenVoice == ListenVoice.PODCAST
    }

    /** Plays a podcast's pieces as speech. Focus is [ListenService]'s, as for the phone's voice. */
    private val podcastPlayer: () -> Player = {
        ExoPlayer.Builder(context)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build(), false)
            // It decodes in this app's process, which may sleep with the screen off.
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()
    }

    /** The podcast's voice while an article plays from it; null in the phone's voice. */
    val podcastPlaying: StateFlow<PodcastVoice?> get() = listenSpeaker.voice

    /** Why an article plays in the phone's voice in an edition that has a podcast. */
    val podcastInstead: StateFlow<PodcastSpeaker.Instead?> get() = listenSpeaker.instead

    /** The article at [page] of an edition, while it's still to be read: the one whose place is kept. */
    private suspend fun toRead(editionId: Long, page: Int): Long? =
        editions.observeContents(editionId).first().firstOrNull { it.entry.position == page }?.let(::placeKey)

    /**
     * The article at [page] of an edition was read to its end, or with [heard] heard to it: marked
     * so, [with] the pages whose recording played on it, and its place forgotten, since there's
     * nowhere to come back to. Forgotten once it's marked: not when the mark has to wait for an
     * edition being made.
     */
    fun finished(editionId: Long, page: Int, heard: Boolean = false, with: List<Int> = emptyList()) {
        appScope.launch {
            val kept = toRead(editionId, page)
            (listOf(page) + with).forEach { at ->
                if (editions.markFinished(editionId, at, heard = heard) && at == page) kept?.let { readingPlaces.set(it, null) }
            }
        }
    }

    private val listenMade: Lazy<ListenPlayer> = lazy {
        ListenPlayer(
            if (EPISODES) readingSpeaker else listenSpeaker, listenProgress,
            open = { id ->
                ListenBook.open(editions, id, readings.takeIf { EPISODES }).also { book ->
                    // Audio made when a page played a recording it no longer does: wanted after all. Best effort.
                    // Null when they can't be found: the rest is still settled.
                    val recorded = if (EPISODES) readings.of(id)?.leftToRecordings()?.keys else emptySet()
                    // The book's own pages are what the maker makes: not the episodes after its end.
                    if (book != null) runCatching { podcasts.settleRecordings(id, book.pages.count { !it.episode }, recorded) }
                }
            },
            appScope,
            savedSpeed = settings.settings.map { it.listenSpeed }.distinctUntilChanged(),
            saveSpeed = { speed -> settings.update { it.copy(listenSpeed = speed) } },
            chime = MediaPlayerChime(context),
            onHeard = { id, page ->
                // An audio version passed over is heard with the post that played its recording.
                val alsoHeard = if (EPISODES) readings.of(id)?.passedOverWith(page).orEmpty() else emptyList()
                finished(id, page, heard = true, with = alsoHeard)
            },
        ).also { player ->
            // A recording that won't play: on from where it got, in the voice.
            if (EPISODES) readingSpeaker.restart = { line -> if (player.state.value.editionId == line.editionId) player.seek(ListenPosition(line.page, line.line)) }
            // Only from the page it's about: a skip asked for there mustn't skip the next one.
            if (EPISODES) readingSpeaker.skip = { line -> player.state.value.takeIf { it.editionId == line.editionId && it.at.page == line.page }?.let { player.next() } }
            appScope.launch { player.state.collect { _listenNow.value = it } }
            appScope.launch {
                followTheVoice(
                    player.state, readingPlaces,
                    guessed = { id, at -> readingNow.value?.takeIf { it.editionId == id && it.page == at.page && untimed(it) }?.let { at.line >= it.reading.bodyLine } == true },
                    toRead = ::toRead,
                )
            }
            // Whatever starts it (the bar, the article view's player, a seek), playing needs the
            // service for its notification and focus, and the service may have gone while paused.
            appScope.launch { player.state.map { it.playing }.distinctUntilChanged().collect { if (it) connectListening() } }
        }
    }
    /** Reading editions aloud. Made on first use: the voice takes a moment to start. */
    val listen: ListenPlayer by listenMade

    private val _listenNow = MutableStateFlow<ListenState?>(null)

    /** The episodes Listen plays after an edition (debug builds), for its page. */
    private val episodesAfter by lazy {
        EpisodesAfter(editions, db, listenProgress, choices = { settings.current().recordings }, moves = _listenNow.map { it?.at to it?.finished })
    }

    fun episodesAfter(editionId: Long): Flow<List<EpisodeAfter>> = if (EPISODES) episodesAfter.of(editionId) else flowOf(emptyList())

    /**
     * What Listen is doing, once it has been used since the app started; null before. For the
     * screens that only show it: reading [listen] makes the player, which starts the phone's voice.
     */
    val listenNow: StateFlow<ListenState?> = _listenNow.asStateFlow()
    val listening: Listening by lazy {
        Listening(
            listen, listenProgress, editions, podcasts,
            podcastVoice = podcastPlaying, instead = podcastInstead, reading = readingNow, voiceInstead = ::useVoiceInstead,
        ) { connectListening() }
    }

    /** Getting the podcast's voice onto the phone. */
    val podcastSetup: PodcastSetup by lazy {
        PodcastSetup(
            kokoroInstall, settings, KokoroWorker.observe(context),
            start = { KokoroWorker.enqueue(context, it) },
            stop = { KokoroWorker.cancel(context) },
            unsupported = { installed -> KokoroSupport.why(context, installed) },
            engine = podcastEngine,
            podcasts = podcasts,
            log = podcastLog,
        )
    }

    /** What the podcast's making and playing did, shown in Settings › Listening while the podcast is debug-only. */
    val podcastLog = PodcastLog(File(context.filesDir, "podcast-logs"))
    private val podcastEngine = { voice: PodcastVoice -> kokoroEngine(kokoroInstall, voice) }

    /** The maker's, taking the thread count too, so [KokoroTrial] can try two against four. */
    private val podcastMakerEngine = { voice: PodcastVoice, threads: Int -> kokoroEngine(kokoroInstall, voice, threads) }
    internal val podcastStore = PodcastStore(File(context.filesDir, "podcasts"))
    private val podcasts = Podcasts(
        podcastStore, settings, kokoroInstall, log = podcastLog, battery = { PodcastWorker.batteryNow(context) },
        voiceInstead = readingChoices::voiceInstead, takeMade = { podcastMaker.takeMadeNow() }, start = { PodcastWorker.enqueue(context) },
    )

    internal val recordingStore = RecordingStore(File(context.filesDir, "recordings"))

    /** Downloading the recordings Listen plays (debug builds, which are the ones that play them). */
    val recordingDownloads = RecordingDownloads(
        editions, db, http, recordingStore, settings, log = logPlaying,
        schedule = downloadRecordings, cancel = stopDownloadingRecordings,
    )

    /** The notification's Stop: no more podcasts are made, until one is asked for. */
    fun stopMakingPodcasts() = podcasts.stopAll()

    val podcastMaker: PodcastMaker by lazy {
        PodcastMaker(
            editions, podcastStore, kokoroInstall, settings, podcastMakerEngine, AacEncoder,
            lastExit = { ProcessDeaths.last(context) },
            // Release builds never get here: their kokoroEngine() throws rather than making anything.
            threads = KokoroTrial::threadsFor,
            log = podcastLog,
            spokenAround = { editionId ->
                // Its own Readings: Listen's has the edition being heard, which may be another.
                if (!EPISODES) emptyList()
                else ListenBook.open(editions, editionId, Readings(db, choices = { settings.current().recordings }))?.use { book -> book.readings?.spokenAround { book.script(it) } }.orEmpty()
            },
            leftToRecordings = { editionId ->
                // A release build plays no recordings. Where they can't be found this throws, and the
                // maker makes the pages and says so: no page goes without audio on a guess.
                if (!EPISODES) emptyMap() else Readings(db, choices = { settings.current().recordings }).leftToRecordings(editions, editionId)
            },
            voiceInstead = readingChoices::voiceInstead,
        )
    }

    fun kokoroDownload() = newKokoroDownload(kokoroInstall)

    /**
     * What Listen would do with each page of [editionId] that has a recording, as it would open
     * it now: for the article view's banners. Its own Readings: Listen's has the edition being
     * heard, which may be another. Empty in a release build, which plays none; null when the
     * edition's book won't open, so nothing is known.
     */
    suspend fun listenOutcomes(editionId: Long): Map<Int, Outcome>? = withContext(Dispatchers.Default) {
        if (!EPISODES) return@withContext emptyMap()
        // Null if the recordings couldn't be found: the banners then say only what the detector does.
        ListenBook.open(editions, editionId, Readings(db, choices = { settings.current().recordings }))?.use { it.readings?.outcomes }
    }

    /** See [SettingsStore.settleFeedsFrom]: a tt-rss source from before the choice means the server setup. */
    suspend fun settleFeedsFrom() = settings.settleFeedsFrom { db.sources().ofKind(SourceKind.TTRSS).isNotEmpty() }
}

/** Plays a recording; streaming one, the network is kept awake while the screen is off. */
@OptIn(UnstableApi::class)
private fun newReadingPlayer(context: Context): Player =
    ExoPlayer.Builder(context)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build(), false)
        .setWakeMode(C.WAKE_MODE_NETWORK)
        // An hour-long MP3 without a seek table could otherwise only play from its start: a
        // tap on a line, or resuming, would start the episode over.
        .setMediaSourceFactory(DefaultMediaSourceFactory(context, DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true)))
        .build()

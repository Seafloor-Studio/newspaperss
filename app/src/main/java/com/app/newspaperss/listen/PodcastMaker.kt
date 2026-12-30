package com.app.newspaperss.listen

import com.app.newspaperss.core.listen.ListenScript
import com.app.newspaperss.core.listen.PodcastPace
import com.app.newspaperss.core.listen.SpeechCheck
import com.app.newspaperss.core.plural
import com.app.newspaperss.data.EditionRepository
import com.app.newspaperss.settings.ListenVoice
import com.app.newspaperss.settings.PodcastVoice
import com.app.newspaperss.settings.SettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.util.Locale

/**
 * Makes podcasts in Kokoro's voice from editions' books, a page at a time, newest edition first.
 * Run by [com.app.newspaperss.work.PodcastWorker] while the phone charges: stopped (unplugged, or
 * Android's time limit), it keeps what's made and carries on from there when it runs again.
 */
class PodcastMaker(
    private val editions: EditionRepository,
    private val store: PodcastStore,
    private val install: KokoroInstall,
    private val settings: SettingsStore,
    private val engine: (voice: PodcastVoice, threads: Int) -> PodcastEngine,
    private val encoder: AudioEncoder,
    /** Seconds of audio in a piece: kept that often, so a stop loses at most that much work. */
    private val pieceSeconds: Double = PIECE_SECONDS,
    /**
     * Seconds of work in a piece, whatever audio came of them. A cool phone takes about 190s over
     * [pieceSeconds]; a throttled one has taken 700s, and lost all of it when Android stopped the
     * run. This bounds what a stop costs in the time the phone actually spent.
     */
    private val pieceWorkSeconds: Double = PIECE_WORK_SECONDS,
    /**
     * The same, in the background: Android stops a background run within 10 minutes, which at
     * background speed is about 30s of audio for every [PIECE_WORK_SECONDS] of work.
     */
    /**
     * What ended the last process, asked only when a line was in flight when it ended. Null means
     * Android doesn't say, which is below Android 11: then a death counts against the line, as it
     * did before anything could tell the difference.
     */
    private val lastExit: () -> LastExit? = { null },
    /**
     * Threads Kokoro is given for an edition. [KokoroTrial] gives two or four, to find out which
     * finishes a night; anything else here would give every edition the same.
     */
    private val threads: (editionId: Long) -> Int = { KOKORO_THREADS },
    private val now: () -> Long = System::nanoTime,
    private val log: PodcastLog = PodcastLog(null),
    /** What the voice says around an edition's recordings (see [Readings.spokenAround]), made as clips once its pages are. */
    private val spokenAround: suspend (editionId: Long) -> List<String> = { emptyList() },
    /**
     * The pages of an edition whose body Listen doesn't ask the voice for, as Listen would find
     * them now ([Readings.leftToRecordings]): they aren't made. Null, or thrown, if it can't be
     * told: then the pages are made, all but those an earlier run left to a recording.
     */
    private val leftToRecordings: suspend (editionId: Long) -> Map<Int, LeftToRecording>? = { emptyMap() },
    /** Whether the reader has the voice read a page instead of its recording ([ReadingChoices]): then it's made whole. */
    private val voiceInstead: (editionId: Long, page: Int) -> Boolean = { _, _ -> false },
    /** How long a stopped run waits for its piece to be kept: milliseconds, usually. Within Android's grace after a stop. */
    private val keepOnStopMs: Long = KEEP_ON_STOP_MS,
) {
    /**
     * Makes every podcast asked for, until they're all finished, Kokoro is turned off, or it's
     * stopped. [secondsLeft] is how long the run has before it's stopped, or null with no limit
     * (in the foreground). True if it stopped itself short of that, with more to make.
     */
    suspend fun makeAll(secondsLeft: () -> Double? = { null }): Boolean = withContext(Dispatchers.Default) {
        // A run stopped mid-sentence goes on in native code until the sentence ends; a new run waits
        // for it, rather than loading Kokoro twice and writing the same piece.
        val asked = now()
        // A sentence that never ends would hold every run here: this, and no "Kokoro loaded", says so.
        if (kokoroLock.isLocked) log.add("Waiting for Kokoro: the last run finishing its sentence, the speed check, or pages being taken from another edition")
        kokoroLock.withLock {
            val waited = seconds(now() - asked)
            if (waited >= 1) log.add("Waited ${waited}s for the last run's sentence to end")
            // A piece a stopped run left keeping is in scratch, under the name this run would give it.
            stillKeeping?.let {
                if (it.isActive) log.add("Waiting for the last run to keep its piece")
                it.join()
            }
            store.dropScratch()
            // Left behind by an app that died between an edition's book going and its audio. One
            // still to make is dropped as the run reaches it; a finished or stopped one never is.
            // Best effort: left for the next run, the space is all that's lost.
            try {
                for (id in store.editions()) {
                    if (editions.byId(id)?.let(editions::fileOf) != null) continue
                    store.delete(id)
                    log.add("Edition $id's audio removed: its book is gone")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.add("Couldn't look for audio whose book is gone: ${e.javaClass.simpleName}")
            }
            // Best effort: without it, a made page whose key is missing is only made again.
            try {
                noteMissingKeys()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.add("Couldn't note what earlier audio says: ${e.javaClass.simpleName}")
            }
            Run(secondsLeft).also { makeUnderLock(it) }.outOfTime
        }
    }

    /** One run's limit, and how long its lines have taken, to tell when the next may not fit. */
    private inner class Run(private val secondsLeft: () -> Double?) {
        /** Seconds the last lines took, newest last. */
        private val recent = ArrayDeque<Double>()
        var outOfTime = false
        val background get() = secondsLeft() != null

        fun took(seconds: Double) {
            recent.addLast(seconds)
            if (recent.size > RECENT_LINES) recent.removeFirst()
        }

        /**
         * Why the next line shouldn't start, or null: it may not end, and be kept, before the run
         * is stopped. A line in flight then is lost whole, and one has taken 178s, which took the
         * run past Android's limit and had it killed. So the next line is given the slowest of
         * late, and never less than [SLOWEST_LINE_SECONDS], with keeping's [keepOnStopMs] on top.
         */
        fun tooLate(): String? {
            val left = secondsLeft() ?: return null
            val slowest = recent.maxOrNull() ?: 0.0
            if (left >= maxOf(slowest, SLOWEST_LINE_SECONDS) + keepOnStopMs / 1000.0) return null
            return "${left.toInt()}s left in the background, the slowest of the last ${recent.size} lines ${slowest.toInt()}s"
        }
    }

    /**
     * Keeps this phone's pace from what a finished podcast cost, over all the runs it took, so
     * scheduled editions start as early as it needs. One run alone may be cut off (unplugged,
     * or Android's limits on background work), and is mostly a cool phone's.
     */
    private suspend fun learnPace(editionId: Long) {
        val (nanos, speech) = store.cost(editionId)
        if (speech < PodcastPace.LEARN_FROM_SECONDS) return
        settings.update { s ->
            val last = s.podcastPace ?: return@update s
            s.copy(podcastPace = PodcastPace.learn(last.toDouble(), s.podcastPaceMeasured, nanos / 1e9, speech).toFloat(), podcastPaceMeasured = true)
        }
    }

    /**
     * Notes the key of each made page that has none, from its edition's book, so a later edition
     * can reuse it: a page too large to read when its key was due ([takeMade]) can still be made
     * later in the run, with no key. Only where its audio covers the page's lines as they're read
     * today. A page that can't be keyed, or is still too large to read, is marked so and not tried
     * again, or every run would end on it; one edition's book failing doesn't stop the rest.
     */
    private suspend fun noteMissingKeys() {
        for ((editionId, pages) in store.unkeyed()) {
            try {
                val voice = store.voice(editionId)
                val book = voice?.let { ListenBook.open(editions, editionId) }
                if (book == null) {
                    pages.forEach { store.saidKey(editionId, it, PodcastStore.NO_KEY) }
                    continue
                }
                book.use {
                    for (page in pages) {
                        val lines = try {
                            script(book, page)?.lines?.takeIf { it.isNotEmpty() && store.linesMade(editionId, page) == it.size }
                        } catch (e: OutOfMemoryError) {
                            null
                        }
                        store.saidKey(editionId, page, lines?.let { saidKey(voice, it) } ?: PodcastStore.NO_KEY)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.add("Couldn't note what edition $editionId's audio says: ${e.javaClass.simpleName}")
            }
        }
    }

    /**
     * Notes [page]'s key and, if another edition has made a page that says the same, takes its
     * audio: before Kokoro is loaded, so an edition whose articles are all reused never loads it.
     * Only another edition's pages count, so nothing this edition makes later in the run changes
     * what this finds. [elsewhere] is [PodcastStore.madeKeys] for the edition. True if the page is now made.
     */
    private fun reused(editionId: Long, asked: String?, page: Int, script: ListenScript?, voice: PodcastVoice, elsewhere: Map<String, Pair<Long, Int>>): Boolean {
        if (script == null || script.lines.isEmpty() || !english(script.language)) return false
        val key = saidKey(voice, script.lines)
        store.saidKey(editionId, page, key)
        if (store.linesMade(editionId, page) > 0) return false
        val (other, otherPage) = elsewhere[key] ?: return false
        return try {
            store.reuse(other, otherPage, editionId, page, asked).also {
                if (it) log.add("Edition $editionId page $page: the same as edition $other page $otherPage, its audio reused")
            }
        } catch (e: IOException) {
            // A full disk, most likely: Kokoro makes the page instead, and meets the same.
            log.add("Edition $editionId page $page: couldn't reuse edition $other's audio (${e.javaClass.simpleName}), made instead")
            false
        }
    }

    /**
     * The pages of [editionId] Listen plays a recording for, or passes over, as it would find them
     * now; null if that can't be told. Not found, a page is made unless an earlier run left it to
     * its recording: audio nobody may hear, rather than a page with none because of a guess. Looked
     * for again each time the edition comes up, so a page not yet made can still be left.
     */
    private suspend fun recordedPages(editionId: Long): Map<Int, LeftToRecording>? {
        var notFound: String? = null
        val recorded = try {
            leftToRecordings(editionId).also { if (it == null) notFound = "its book wouldn't open" }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            notFound = e.javaClass.simpleName
            null
        }
        notFound?.let {
            log.add("Edition $editionId: couldn't find which pages play a recording ($it), so each is made as any other page, unless already left to its recording; looked for again the next time this edition comes up")
        }
        return recorded
    }

    /**
     * Whether [page] is left to the recording that plays in its place, marking it so: an episode of
     * two hours has cost Kokoro more than that to make a transcript nobody hears. Its heading is
     * among the clips. Asked each time the edition comes up, as Listen decides each time it opens
     * one: a page whose recording no longer plays, or that the reader turned back to the voice, is
     * made after all. [recorded] is [recordedPages] for the edition.
     */
    private fun leftToRecording(editionId: Long, page: Int, recorded: Map<Int, LeftToRecording>?): Boolean {
        val was = store.leftToRecording(editionId, page)
        val recording = (recorded ?: return was)[page]
        if (recording == null || voiceInstead(editionId, page)) {
            val why = if (recording == null) "no longer plays a recording" else "the voice was chosen instead of its recording"
            if (store.wantWhole(editionId, page)) log.add("Edition $editionId page $page: $why, so its body is made after all")
            return false
        }
        if (!was) {
            store.leaveToRecording(editionId, page)
            val kept = store.linesMade(editionId, page)
            log.add(
                "Edition $editionId page $page: ${recording.why}, so " +
                    (if (recording.heading > 0) "only its heading (${plural(recording.heading, "line")}) is made, with the clips" else "none of it is made") +
                    if (kept > 0) "; the ${plural(kept, "line")} already made are kept" else "",
            )
        }
        return true
    }

    /**
     * Takes each page of [editionId] still to be made that another edition has made, and gives
     * back the scripts of the rest as read here (null where one couldn't be read). Null if the
     * podcast stopped being wanted meanwhile, or Kokoro was turned off: the pages after that
     * weren't looked at. Needs no Kokoro loaded. Under [kokoroLock].
     */
    private suspend fun takeMade(editionId: Long, asked: String?, book: ListenBook, voice: PodcastVoice, recorded: Map<Int, LeftToRecording>?): MutableMap<Int, ListenScript?>? {
        val scripts = HashMap<Int, ListenScript?>()
        val elsewhere = store.madeKeys(except = editionId)
        for (page in book.pages.indices) {
            if (store.made(editionId, page) || store.live(editionId, page) || leftToRecording(editionId, page, recorded)) continue
            if (!inUse() || !store.wanted(editionId, asked)) return null
            val script = try {
                script(book, page)
            } catch (e: OutOfMemoryError) {
                // Left for its turn in a run, where it fails as it would have; the pages after it are still found.
                log.add("Edition $editionId page $page: too large to read for reuse")
                continue
            }
            if (!reused(editionId, asked, page, script, voice, elsewhere)) scripts[page] = script
        }
        return scripts
    }

    /**
     * Takes, for every podcast asked for, the pages another edition has already made: at once,
     * off the charger, since linking audio that exists needs no Kokoro and next to no power. The
     * pages still to make wait for [makeAll]. While a run is under way this does nothing: the run
     * has the pages' files to itself, and takes them as each edition comes up.
     */
    suspend fun takeMadeNow() = withContext(Dispatchers.Default) {
        // One at a time, each waiting for the last: an edition asked for while another's pages
        // are taken isn't among those, and would otherwise find the lock held and wait for the charger.
        takingLock.withLock { takeMadeUnlessBusy() }
    }

    private suspend fun takeMadeUnlessBusy() {
        if (!kokoroLock.tryLock()) {
            log.add("Audio already made isn't looked for now (a run or the speed check is under way); it is as the run comes to each edition")
            return
        }
        try {
            // A piece a stopped run is still keeping has its page's files.
            if (stillKeeping?.isActive == true) {
                log.add("Audio already made isn't looked for now (the last run is keeping its piece); it is when the phone charges")
                return
            }
            for (editionId in store.waiting()) {
                if (!inUse()) return
                try {
                    val voice = store.voice(editionId) ?: continue
                    val asked = store.asked(editionId)
                    ListenBook.open(editions, editionId)?.use { takeMade(editionId, asked, it, voice, recordedPages(editionId)) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.add("Edition $editionId: couldn't look for audio already made (${e.javaClass.simpleName}); looked for again when the phone charges")
                }
            }
        } finally {
            kokoroLock.unlock()
        }
    }

    private suspend fun makeUnderLock(run: Run) {
        // Loaded once, and again only for a podcast in another voice: loading takes seconds.
        var kokoro: Triple<PodcastVoice, Int, PodcastEngine>? = null
        fun kokoroFor(editionId: Long, voice: PodcastVoice): PodcastEngine {
            val threads = threads(editionId)
            if (kokoro?.first != voice || kokoro?.second != threads) {
                kokoro?.third?.release()
                kokoro = null
                // Loading is part of what a podcast costs: each of Android's stops means another.
                val began = now()
                kokoro = Triple(voice, threads, engine(voice, threads))
                store.addCost(editionId, now() - began, 0.0)
                log.add("Kokoro loaded (${voice.label}, $threads threads) in ${seconds(now() - began)}s")
            }
            return kokoro!!.third
        }
        // How often each edition came up again in this run for a page wanted while it was made.
        val again = HashMap<Long, Int>()
        try {
            while (true) {
                val editionId = store.waiting().firstOrNull()
                if (editionId == null) {
                    log.add("Nothing left to make")
                    break
                }
                if (!inUse()) {
                    log.add("Stopped: Kokoro turned off or removed")
                    break
                }
                store.making(editionId)
                val book = ListenBook.open(editions, editionId)
                if (book == null) {
                    // Its book is gone, so is the podcast's reason to be.
                    store.delete(editionId)
                    continue
                }
                val voice = store.voice(editionId) ?: continue
                val asked = store.asked(editionId)
                book.use {
                    // Every page another edition has made is taken before any is made: a page that
                    // fails, or takes the app down, every run would otherwise keep those after it
                    // from their audio. Done each time the edition comes up, so a page made since
                    // in a newer edition, which went first, is found too. The scripts read there
                    // are kept for the pages still to make, so none is read twice.
                    val recorded = recordedPages(editionId)
                    fun leftToRecording(page: Int) = leftToRecording(editionId, page, recorded)
                    val scripts = takeMade(editionId, asked, book, voice, recorded) ?: return@use
                    for (page in book.pages.indices) {
                        if (store.made(editionId, page) || store.live(editionId, page) || leftToRecording(page)) continue
                        if (!inUse()) {
                            log.add("Stopped: Kokoro turned off or removed")
                            return
                        }
                        // A newer edition asked for since: it goes first, and this one carries on after.
                        if (store.waiting().firstOrNull() != editionId || !store.wanted(editionId, asked)) return@use
                        val script = if (scripts.containsKey(page)) scripts.remove(page) else script(book, page)
                        makePage(editionId, asked, page, script, kokoroFor(editionId, voice), run)
                        if (run.outOfTime) return
                    }
                    // Best effort: without its clips, what's said around a recording is the phone's voice.
                    val around = try {
                        spokenAround(editionId)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        log.add("Couldn't find what's said around the recordings: ${e.javaClass.simpleName}")
                        emptyList()
                    }
                    for (text in around) {
                        if (store.clip(editionId, text) != null) continue
                        // As a line's: the mark says the clip was in flight when the app ended, not
                        // that it ended it. Taken by Android, it's tried again; having taken the
                        // app down [CRASHES] times, it's the phone's from then on.
                        val death = clipDeath(editionId, text)
                        if (death > CRASHES) {
                            // Kept on the mark, as a page given up is kept: a later look mustn't
                            // read some other exit as this clip's reprieve.
                            store.tryingClip(editionId, text, true, death)
                            continue
                        }
                        currentCoroutineContext().ensureActive()
                        if (!inUse() || !store.wanted(editionId, asked)) return@use
                        run.tooLate()?.let {
                            log.add("Stopped before a clip: $it")
                            run.outOfTime = true
                            return
                        }
                        makeClip(editionId, asked, text, kokoroFor(editionId, voice), death)
                    }
                    // Stopped during its last page: not finished, so Make the rest can carry on.
                    if (!store.wanted(editionId, asked)) return@use
                    // A page left to its recording that was wanted after all (the reader chose the
                    // voice, Listen found it plays none now) once the loop was past it: the edition
                    // comes up again, its recordings looked for afresh, and the page is made.
                    if (!store.finish(editionId, book.pages.size)) {
                        val passes = (again[editionId] ?: 0) + 1
                        again[editionId] = passes
                        if (passes > PASSES) {
                            log.add("Edition $editionId: a page is still to be made after $passes passes; left for the next run")
                            return
                        }
                        log.add("Edition $editionId: not finished yet (a page was wanted after all, or its audio was removed meanwhile); looked at again")
                        return@use
                    }
                    log.add("Edition $editionId: audio finished")
                    // Failing to keep the pace mustn't stop the podcasts behind this one.
                    runCatching { learnPace(editionId) }
                }
            }
        } finally {
            store.making(null)
            kokoro?.third?.release()
        }
    }

    // Asked before each page, so turning Kokoro off or removing it stops the making within a page.
    private suspend fun inUse() = install.complete && settings.current().listenVoice == ListenVoice.PODCAST

    /** The page's script, or null if it can't be read: the phone's voice will make what it can of it. */
    private suspend fun script(book: ListenBook, page: Int): ListenScript? = try {
        book.script(page)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    } catch (e: StackOverflowError) {
        // An article nested deeper than the parser's stack.
        null
    }

    /** Which death in a row making a clip of [text] now would be, if the app ended making it: 1 unless the last try took the app down. */
    private fun clipDeath(editionId: Long, text: String): Int {
        val (deaths, since) = store.clipDeaths(editionId, text) ?: return 1
        if (deaths > CRASHES) return deaths
        // Only a record of a death after the try began is that try's: an older one is another process's.
        val exit = lastExit()?.takeIf { since == null || it.atMs >= since }
        if (exit != null && !exit.crash) {
            log.add("A clip was in flight when the app ended (${exit.name}); not counted against it")
            return 1
        }
        log.add("A clip took the app down ${times(deaths)} (${exit?.name ?: "Android doesn't say why"})")
        return deaths + 1
    }

    /** A clip of [text], in one go: a sentence or two, so nothing to keep part way. A failure leaves it to the phone's voice. */
    private fun makeClip(editionId: Long, asked: String?, text: String, kokoro: PodcastEngine, death: Int) {
        val file = store.clipScratch(editionId, text)
        store.tryingClip(editionId, text, true, death)
        try {
            val speech = kokoro.speak(text)
            val sink = encoder.open(file, speech.sampleRate)
            try {
                // An encoder given no audio at all can't finish its file.
                sink.write(speech.samples.takeIf { it.isNotEmpty() } ?: FloatArray(speech.sampleRate / 10))
            } catch (e: Exception) {
                // Closing a sink that failed fails too, and mustn't hide why.
                runCatching { sink.close() }
                throw e
            }
            sink.close()
            store.keepClip(editionId, asked, text, file)
            store.encoderKept(editionId, CLIPS)
        } catch (e: EncoderLost) {
            file.delete()
            // As on a page: the edition would otherwise be finished without the clip, for good.
            val losses = store.encoderLost(editionId, CLIPS)
            if (losses > ENCODER_LOSSES) {
                log.add("A clip wasn't made: ${e.javaClass.name}")
                return
            }
            log.add("A clip's encoder was lost (${e.why}: ${e.cause?.javaClass?.name}); not counted against it ($losses of $ENCODER_LOSSES)")
            throw e
        } catch (e: Exception) {
            file.delete()
            log.add("A clip wasn't made: ${e.javaClass.name}")
        } finally {
            store.tryingClip(editionId, text, false)
        }
    }

    private suspend fun makePage(editionId: Long, asked: String?, page: Int, script: ListenScript?, kokoro: PodcastEngine, run: Run) {
        if (script == null || script.lines.isEmpty() || !english(script.language)) {
            store.leaveLive(editionId, page)
            return
        }
        val lines = script.lines
        store.lines(editionId, page, lines.size)
        val (died, deaths) = store.deaths(editionId, page)
        // The marker says which line was in flight when the process ended, not that the line
        // ended it. Android taking the app for memory doesn't make a line unsayable, and two of
        // those would otherwise hand the page to the phone's voice for good. Only a record of a
        // death after the line began is this death's: an older one is another process's.
        val since = store.sayingSince(editionId, page)
        val record = if (died >= 0) lastExit() else null
        val exit = record?.takeIf { since == null || it.atMs >= since }
        val unknown = if (record != null) "Android's last record is older than the line" else "Android doesn't say why"
        val taken = exit != null && !exit.crash
        val deadAt = if (taken) -1 else died
        val from = store.linesMade(editionId, page)
        log.add(
            "Edition $editionId page $page: from line $from of ${lines.size}" + when {
                died < 0 -> ""
                taken -> ", line $died was in flight when the app ended (${exit?.name}); not counted against it"
                else -> ", line $died took the app down ${times(deaths)} (${exit?.name ?: unknown})" +
                    (lines.getOrNull(died)?.let { "; it has ${shape(it.spoken)}" } ?: "")
            },
        )
        var piece: Piece? = null
        var next = from
        try {
            for (i in from until lines.size) {
                // Native code can't be stopped mid-sentence: between sentences is the soonest.
                currentCoroutineContext().ensureActive()
                if (!store.wanted(editionId, asked)) {
                    // Stopped by the reader: what's made is kept. Deleted, the piece is dropped,
                    // even if it's been asked for again since: that one starts afresh.
                    piece?.keep(editionId, page, asked)
                    piece = null
                    log.add("Edition $editionId stopped or deleted on page $page before line $i")
                    return
                }
                run.tooLate()?.let {
                    piece?.keep(editionId, page, asked)
                    piece = null
                    run.outOfTime = true
                    log.add("Stopped on page $page before line $i: $it")
                    return
                }
                val death = if (i == deadAt) deaths + 1 else 1
                if (death > CRASHES) throw Unsayable(IllegalStateException("line $i took the app down ${times(deaths)} (${exit?.name ?: unknown})"))
                val began = now()
                store.saying(editionId, page, i, death)
                val speech = try {
                    kokoro.speak(lines[i].spoken)
                } catch (e: Exception) {
                    throw Unsayable(e)
                }
                val current = piece ?: Piece(i, store.scratch(editionId, page, i), speech.sampleRate).also { piece = it }
                if (i > 0 && lines[i - 1].block != lines[i].block) current.write(FloatArray((current.rate * PAUSE).toInt()))
                current.starts += current.seconds
                SpeechCheck.problems(speech.samples, speech.sampleRate, lines[i].spoken.length)?.let {
                    log.add("Page $page line $i, ${"%.1f".format(Locale.ROOT, current.seconds)}s into piece ${current.firstLine}: $it; Kokoro was given: ${SpeechCheck.exactly(lines[i].spoken)}")
                }
                current.write(speech.samples)
                current.spoken += speech.samples.size
                current.work += now() - began
                val took = seconds(now() - began)
                run.took((now() - began) / 1e9)
                if (took >= SLOW_LINE_SECONDS) log.add("Page $page line $i took ${took}s (${lines[i].spoken.length} characters)")
                next = i + 1
                val workBound = if (run.background) minOf(pieceWorkSeconds, BACKGROUND_PIECE_WORK_SECONDS) else pieceWorkSeconds
                if ((current.seconds >= pieceSeconds || current.workSeconds >= workBound) && i < lines.lastIndex) {
                    current.keep(editionId, page, asked)
                    piece = null
                }
            }
            piece?.keep(editionId, page, asked)
            piece = null
            // Stopped or deleted while its last line was said.
            if (!store.wanted(editionId, asked)) return
            store.complete(editionId, page)
            log.add("Page $page made")
        } catch (e: Unsayable) {
            // Something in this page Kokoro couldn't say: the phone's voice reads it, rather than
            // the podcast stopping at it every time.
            log.add("Page $page left to the phone's voice: ${e.cause?.message ?: e.cause?.javaClass?.name}")
            store.leaveLive(editionId, page)
        } catch (e: CancellationException) {
            // Every line in the piece is whole, the one in flight at the stop included: Kokoro
            // finished it before the stop could be seen.
            val stopped = piece
            piece = null
            val resumes = if (stopped == null) "resumes at line $next" else when (keepOnStop(stopped, editionId, page, asked)) {
                Kept.KEPT -> "resumes at line $next"
                Kept.DROPPED -> "the podcast deleted or asked for again since, its piece dropped"
                Kept.FAILED -> "${stopped.seconds.toInt()}s of audio couldn't be kept, resumes at line ${stopped.firstLine}"
                Kept.LATE -> "still keeping lines ${stopped.firstLine}–${next - 1} after ${keepOnStopMs}ms; resumes at line $next if they're kept"
            }
            log.add("Stopped on page $page before line $next; $resumes")
            throw e
        } catch (e: IOException) {
            // A full disk, most likely: tried again later, as it is.
            log.add("Page $page: ${e.javaClass.simpleName}, tried again next run")
            throw e
        } catch (e: EncoderLost) {
            // Android takes encoders back from apps in the background: the piece in it is lost,
            // but the page isn't at fault. Past a few on one page, it counts as the page failing,
            // in case it was no reclaim at all and would otherwise be tried again for good.
            val losses = store.encoderLost(editionId, page)
            if (losses > ENCODER_LOSSES) return failed(editionId, page, e)
            log.add("Page $page: the encoder was lost (${e.why}: ${e.cause?.javaClass?.name}); resumes at line ${piece?.firstLine ?: next}; not counted against the page ($losses of $ENCODER_LOSSES)")
            throw e
        } catch (e: Exception) {
            failed(editionId, page, e)
        } finally {
            piece?.drop()
            store.said(editionId, page)
        }
    }

    /**
     * Counts a run failing on [page]: the encoder, say, failing the same way each time. Given up
     * after a few runs, so the pages after it, and older podcasts, aren't held up for good.
     */
    private fun failed(editionId: Long, page: Int, e: Exception) {
        val failures = store.failed(editionId, page)
        log.add("Page $page failed ($failures of $FAILURES): ${e.javaClass.name}")
        if (failures < FAILURES) throw PageFailed(e)
        log.add("Page $page left to the phone's voice")
        store.leaveLive(editionId, page)
    }

    private enum class Kept { KEPT, DROPPED, FAILED, LATE }

    /**
     * Keeps [piece] as the run is stopped, whatever the stop: closing the file and the one write
     * that keeps it can't be cut short part way. Waited for only [keepOnStopMs], so the run
     * ends within Android's grace after a stop; one still keeping then finishes on its own, and the
     * next run waits for it ([stillKeeping]).
     */
    private suspend fun keepOnStop(piece: Piece, editionId: Long, page: Int, asked: String?): Kept = withContext(NonCancellable) {
        val keeping = keepers.async {
            runCatching { if (piece.keep(editionId, page, asked)) Kept.KEPT else Kept.DROPPED }.getOrElse {
                piece.drop()
                log.add("Couldn't keep page $page lines from ${piece.firstLine} as the run stopped: ${it.javaClass.simpleName}")
                Kept.FAILED
            }
        }
        stillKeeping = keeping
        withTimeoutOrNull(keepOnStopMs) { keeping.await() } ?: Kept.LATE
    }

    /** A piece being written: opened on its first line, kept once it's long enough or the page ends. */
    private inner class Piece(val firstLine: Int, val file: File, val rate: Int) {
        /** Time spent making this piece: Kokoro, the encoder and the files. */
        var work = 0L
        /** Samples of speech, not counting the breaths between paragraphs: what the check timed too. */
        var spoken = 0L
        private val sink = encoder.open(file, rate)
        val starts = mutableListOf<Double>()
        private var samples = 0L
        val seconds: Double get() = samples.toDouble() / rate
        val workSeconds: Double get() = work / 1e9

        fun write(audio: FloatArray) {
            sink.write(audio)
            samples += audio.size
        }

        /** Keeps it, unless the podcast was deleted (and maybe asked for again) since [asked]: then it's dropped, and false. */
        fun keep(editionId: Long, page: Int, asked: String?): Boolean {
            val lines = "page $page lines $firstLine–${firstLine + starts.size - 1}"
            if (store.asked(editionId) != asked) {
                drop()
                log.add("Dropped $lines: the podcast deleted or asked for again since")
                return false
            }
            // Lines Kokoro made nothing of (a row of symbols): an encoder given no audio at all
            // can't finish its file.
            if (samples == 0L) write(FloatArray(rate / 10))
            val began = now()
            sink.close()
            if (!store.keep(editionId, asked, page, firstLine, file, starts)) {
                log.add("Dropped $lines: the podcast deleted or asked for again since")
                return false
            }
            store.encoderKept(editionId, page)
            store.addCost(editionId, work + now() - began, spoken.toDouble() / rate)
            log.add("Kept $lines: ${seconds.toInt()}s of audio in ${seconds(work + now() - began)}s")
            return true
        }

        fun drop() {
            runCatching { sink.close() }
            file.delete()
        }
    }

    /** Kokoro failed on a line, as opposed to the phone (a full disk, the encoder) failing around it. */
    private class Unsayable(cause: Exception) : Exception(cause)

    /** A page failed, and counted against it: the next run tries it again, until [FAILURES]. */
    class PageFailed(cause: Exception) : Exception(cause)

    companion object {
        /** Seconds of quiet between paragraphs, as a reader takes a breath. */
        private const val PAUSE = 0.35

        const val PIECE_SECONDS = 120.0

        /** Rather over what [PIECE_SECONDS] costs a cool phone, so only a throttled one meets it first. */
        const val PIECE_WORK_SECONDS = 240.0

        /** Rather over what a phone at background speed takes for a line or two, so a stop loses at most this much work. */
        const val BACKGROUND_PIECE_WORK_SECONDS = 75.0

        /** Rather over the slowest line seen (178s): in the background, no line starts without this left. */
        const val SLOWEST_LINE_SECONDS = 180.0

        /** Lines whose time says how long the next may take. */
        private const val RECENT_LINES = 20

        internal const val KEEP_ON_STOP_MS = 5_000L

        /** Where a stopped run keeps its piece, outside the run, so it isn't cancelled with it. */
        private val keepers = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        /** The last piece kept as a run stopped, which may outlast the run. */
        @Volatile
        private var stillKeeping: Job? = null

        /** Held while [takeMadeNow] looks for pages, so two asked for at once take turns. */
        private val takingLock = Mutex()

        /** A line taking this long is logged: one too long for a run would never be made. */
        private const val SLOW_LINE_SECONDS = 30

        private fun seconds(nanos: Long) = nanos / 1_000_000_000

        /** Times saying the same line took the app down before the page is left to the phone's voice. */
        private const val CRASHES = 2

        /**
         * Times in one run an edition comes up again for a page wanted while it was made, before
         * it's left to the next run: each takes a tap or a change in Settings, so more means
         * something else keeps a page from being settled, and the run would never end.
         */
        private const val PASSES = 5

        /** Runs failing on the same page before it's left to the phone's voice. */
        internal const val FAILURES = 3

        /**
         * Encoders lost on the same page, with nothing of it kept between, before a loss counts as
         * the page failing ([FAILURES]).
         */
        internal const val ENCODER_LOSSES = 10

        /** Where an edition's clips count their lost encoders, as a page would. */
        internal const val CLIPS = -1

        private fun times(n: Int) = when (n) {
            1 -> "once"
            2 -> "twice"
            else -> "$n times"
        }

        /**
         * A line's length and the characters in it beyond printable ASCII, as code points, for
         * the log: what might have upset Kokoro, without the article's words in a shared log.
         */
        internal fun shape(text: String): String {
            val unusual = text.codePoints().filter { it !in 0x20..0x7e }.distinct().limit(UNUSUAL_SHOWN + 1L).toArray()
            val listed = unusual.take(UNUSUAL_SHOWN).joinToString(" ") { "U+%04X".format(Locale.ROOT, it) } + if (unusual.size > UNUSUAL_SHOWN) " …" else ""
            return "${text.length} character${if (text.length == 1) "" else "s"}, " + if (unusual.isEmpty()) "all plain ASCII" else "beyond plain ASCII: $listed"
        }

        private const val UNUSUAL_SHOWN = 12

        /**
         * What a page's audio says and how: the voice, each line, and where the breath between
         * paragraphs falls. Pages with the same key have the same audio, whatever edition they're in.
         * [SAID_VERSION] goes up when what's said changes in a way the lines don't show.
         */
        fun saidKey(voice: PodcastVoice, lines: List<ListenScript.Line>): String {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            digest.update("$SAID_VERSION\n${voice.name}\n".toByteArray())
            lines.forEachIndexed { i, line ->
                val pause = i > 0 && lines[i - 1].block != line.block
                digest.update("${if (pause) "¶" else ""}${line.spoken}\n".toByteArray())
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        private const val SAID_VERSION = 1

        /** Kokoro's voices here are English ones; a page with no language is taken to be English. */
        fun english(language: String?): Boolean = language == null || Locale.forLanguageTag(language).language == "en"
    }
}

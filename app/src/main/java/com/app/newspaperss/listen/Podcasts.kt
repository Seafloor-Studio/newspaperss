package com.app.newspaperss.listen

import com.app.newspaperss.settings.ListenVoice
import com.app.newspaperss.settings.SettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/**
 * An edition's podcast as its page shows it.
 *
 * @param made for each article, in book order, whether it plays from the podcast, or is left to
 *   the recording that plays in its place: nothing more is to be made for it.
 * @param leftOut for each article, whether the podcast left it to the phone's voice: not in
 *   English, or something Kokoro couldn't say.
 * @param share for each article, how much of it is made, 0 to 1.
 * @param makingNow whether it's being made right now (the phone is charging).
 * @param makingOther whether another edition's podcast is being made right now, this one after it.
 * @param asked whether a podcast was asked for: made with a scheduled edition, or by hand.
 * @param pace this phone's, to say how long making one would take.
 * @param stopped whether the reader stopped its making; what's made stays.
 * @param bytes the space it takes.
 */
data class PodcastProgress(
    val asked: Boolean,
    val made: List<Boolean>,
    val finished: Boolean,
    val pace: Double,
    val leftOut: List<Boolean>,
    val share: List<Double>,
    val makingNow: Boolean,
    val makingOther: Boolean,
    val stopped: Boolean = false,
    val bytes: Long = 0,
    /** What deleting it gives back: less than [bytes] when another edition links to the same audio. */
    val frees: Long = 0,
)

/** Podcasts as the rest of the app sees them: what's made of each, asking for one, and deleting them. */
class Podcasts(
    private val store: PodcastStore,
    private val settings: SettingsStore,
    private val install: KokoroInstall,
    private val log: PodcastLog = PodcastLog(null),
    /** The battery now, for the log ("plugged in, charging, 64%"), or null if Android won't say. */
    private val battery: () -> String? = { null },
    /** Whether the reader has the voice read a page instead of its recording ([ReadingChoices]). */
    private val voiceInstead: (editionId: Long, page: Int) -> Boolean = { _, _ -> false },
    /** Takes the pages another edition has already made ([PodcastMaker.takeMadeNow]): now, charging or not. */
    private val takeMade: suspend () -> Unit = {},
    /** Starts [PodcastMaker] once the phone charges. */
    private val start: () -> Unit,
) {
    /** [editionId]'s podcast, with [articles] articles; null while Kokoro isn't in use. */
    fun observe(editionId: Long, articles: Int): Flow<PodcastProgress?> = combine(store.changes, store.making, settings.settings) { _, making, s ->
        val pace = s.podcastPace
        if (s.listenVoice != ListenVoice.PODCAST || pace == null || !install.complete) return@combine null
        PodcastProgress(
            asked = store.voice(editionId) != null,
            made = (0 until articles).map { store.made(editionId, it) || store.leftToRecording(editionId, it) },
            leftOut = (0 until articles).map { store.live(editionId, it) },
            finished = store.finished(editionId),
            pace = pace.toDouble(),
            share = (0 until articles).map { store.share(editionId, it) },
            makingNow = making == editionId,
            makingOther = making != null && making != editionId,
            stopped = store.stopped(editionId),
            bytes = store.bytes(editionId),
            frees = store.frees(editionId),
        )
    }.flowOn(Dispatchers.IO)

    /**
     * Asks for [editionId]'s podcast if Kokoro is in use, takes at once the pages another edition
     * has made, and starts making the rest once the phone charges. The voice is the one chosen now: a podcast keeps the voice it started in.
     */
    suspend fun request(editionId: Long) {
        val s = settings.current()
        if (s.listenVoice != ListenVoice.PODCAST || !withContext(Dispatchers.IO) { install.complete }) return
        withContext(Dispatchers.IO) {
            store.want(editionId, s.podcastVoice)
            wantChosen(editionId)
        }
        // While it waits for the charger, Android holds the work and nothing is logged: a morning
        // with no run says nothing of why, unless the battery as it was asked for is here.
        log.add("Edition $editionId's audio asked for, in ${s.podcastVoice.label}; made once the phone charges" + (runCatching { battery() }.getOrNull()?.let { " (now $it)" } ?: ""))
        // Before the run is queued: on a charger it starts at once, and would only wait for this.
        try {
            takeMade()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.add("Couldn't look for audio already made: ${e.javaClass.simpleName}")
        } finally {
            start()
        }
    }

    /**
     * Kokoro is in use again: what was asked for before carries on, and so does a page the reader
     * turned back to the voice while it was off, which nothing asked for then.
     */
    suspend fun resume() {
        val waiting = withContext(Dispatchers.IO) {
            store.editions().forEach(::wantChosen)
            store.waiting().isNotEmpty()
        }
        if (waiting) start()
    }

    /**
     * The reader has the voice read [page] instead of its recording: if its audio was left to the
     * recording, it's wanted after all, and made the next time the phone charges. The phone's
     * voice reads it until then. Not while Kokoro isn't in use: [resume] asks then.
     *
     * Off the main thread, though it's a tap: [PodcastMaker] holds the store's lock while it
     * copies a page's audio from another edition, and the log's while it writes.
     */
    suspend fun voiceChosen(editionId: Long, page: Int) = withContext(Dispatchers.IO) {
        if (inUse() && wantWhole(editionId, page, CHOSEN)) startIfWaiting(editionId)
    }

    /**
     * As Listen opens [editionId], whose book has [pages] pages: [recorded] are the pages it plays
     * a recording for now, or passes over, null when that couldn't be found. A page left to a recording when its audio was made that
     * isn't one of them any more (its kind unticked in Settings, its source's recordings switched
     * off), or that the reader turned back to the voice, is wanted after all. So is one of a
     * podcast said to be finished that's neither made nor left out, as a page un-marked while its
     * edition was made once came to be. Not while Kokoro isn't in use: nothing would make it, and
     * it's asked again when Kokoro is turned on, or the edition next opened.
     */
    suspend fun settleRecordings(editionId: Long, pages: Int, recorded: Set<Int>?) = withContext(Dispatchers.IO) {
        if (!inUse()) return@withContext
        var wanted = recorded != null && store.leftToRecordings(editionId).filter { it !in recorded }.count { wantWhole(editionId, it, "no longer plays a recording") } > 0
        if (wantChosen(editionId)) wanted = true
        if (store.unfinishUnsettled(editionId, pages)) {
            log.add("Edition $editionId: its audio was said to be finished with a page neither made nor left out, so that's made the next time the phone charges")
            wanted = true
        }
        if (wanted) startIfWaiting(editionId)
    }

    private suspend fun inUse() = settings.current().listenVoice == ListenVoice.PODCAST && install.complete

    /** Wants each page of [editionId] left to its recording that the reader has the voice read instead: true if any was. */
    private fun wantChosen(editionId: Long): Boolean =
        store.leftToRecordings(editionId).filter { voiceInstead(editionId, it) }.count { wantWhole(editionId, it, CHOSEN) } > 0

    private fun wantWhole(editionId: Long, page: Int, why: String): Boolean {
        if (!store.wantWhole(editionId, page)) return false
        log.add("Edition $editionId page $page: $why, so its body is made the next time the phone charges")
        return true
    }

    // One the reader stopped waits for Make the rest.
    private fun startIfWaiting(editionId: Long) {
        if (editionId in store.waiting()) start()
    }

    /** Stops making [editionId]'s podcast between sentences, keeping what's made; [request] carries on. */
    fun stop(editionId: Long) {
        store.stop(editionId)
        log.add("Edition $editionId's audio stopped")
    }

    /**
     * Stops every podcast waiting to be made, the one being made too, keeping what's made. Each
     * page's Make the rest, or a new edition's podcast, starts the making again.
     */
    fun stopAll() = store.waiting().forEach(::stop)

    /** Deletes [editionId]'s podcast: it plays in the phone's voice, and can be made again. */
    fun delete(editionId: Long) {
        store.delete(editionId)
        log.add("Edition $editionId's audio deleted")
    }

    /** The space all podcasts take, in bytes, following [PodcastStore.changes]. */
    val bytes: Flow<Long> = store.changes.map { store.bytes() }.flowOn(Dispatchers.IO)

    fun deleteAll() = store.deleteAll()

    private companion object {
        const val CHOSEN = "the voice was chosen instead of its recording"
    }
}

package com.app.newspaperss.listen

import com.app.newspaperss.core.feed.isWebAddress
import com.app.newspaperss.core.net.HttpClient
import com.app.newspaperss.data.AppDatabase
import com.app.newspaperss.data.EditionRepository
import com.app.newspaperss.data.EditionStatus
import com.app.newspaperss.settings.DownloadRecordings
import com.app.newspaperss.settings.SettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * Downloads the recordings Listen plays for an edition, so they play without a connection: those
 * in an article's place and, unless the reader left them out, the episodes after its end. Found
 * as Listen finds them, with the kinds ticked now. A recording is kept as long as its edition's
 * book and goes with it; until it's here, Listen plays it from the web.
 *
 * [request] asks for the work whenever there may be something to fetch; [run] is the work, for
 * every edition that still has its book, newest first.
 */
class RecordingDownloads(
    private val editions: EditionRepository,
    private val db: AppDatabase,
    private val http: HttpClient,
    private val store: RecordingStore,
    private val settings: SettingsStore,
    private val log: (String) -> Unit = {},
    /** Free space on the downloads' disk, in bytes. */
    private val freeBytes: () -> Long = { generateSequence(store.dir) { it.parentFile }.first { it.exists() }.usableSpace },
    /** The most one recording may take. */
    private val maxBytes: Long = MAX_BYTES,
    /** Queues [run]: on any connection if [mobileData], else one that isn't metered; [replace] a run already queued or under way. */
    private val schedule: (mobileData: Boolean, replace: Boolean) -> Unit,
    private val cancel: () -> Unit,
) {
    /** One at a time: a run stopped while blocked in a read can still be writing when the next starts. */
    private val running = Mutex()

    /**
     * Asks for the downloads: after an edition is made, or with [changed] after the reader changed
     * how they're downloaded, which takes the place of a run waiting under the old choice. Set to
     * Never, a run waiting or under way is stopped; what's downloaded whole stays, and is still
     * played, and what had only part arrived goes.
     */
    suspend fun request(changed: Boolean = false) {
        val s = settings.current()
        // Off the main thread: queueing looks at the work already there.
        withContext(Dispatchers.IO) {
            if (s.downloadRecordings != DownloadRecordings.NEVER) return@withContext schedule(s.downloadOnMobileData, changed)
            cancel()
            // Once the run under way has stopped, or it would write one again.
            running.withLock { dropParts() }
        }
    }

    private fun dropParts() = store.editions().forEach { store.dropParts(it) }

    /**
     * Downloads what's wanted and not here yet. True if something failed in a way worth another
     * try later (the connection dropped, the server was out); each recording is tried [MAX_TRIES]
     * times at most, so that ends.
     */
    suspend fun run(): Boolean = running.withLock {
        withContext(Dispatchers.IO) {
            val withBooks = db.editions().withFiles().filter { it.status != EditionStatus.BUILDING && editions.fileOf(it) != null }
            // Left behind by an app that died between an edition's book going and its downloads.
            store.editions().filter { id -> withBooks.none { it.id == id } }.forEach(store::delete)
            val mode = settings.current().downloadRecordings
            if (mode == DownloadRecordings.NEVER) {
                dropParts()
                return@withContext false
            }
            val removedThrough = store.removedThrough()
            var again = false
            for (edition in withBooks) {
                if (edition.id <= removedThrough) continue
                val wanted = (wanted(edition.id) ?: continue).filter { mode == DownloadRecordings.ALL || !it.atTheEnd }.map { it.url }.distinct()
                // Part of a recording no longer wanted would sit here, taking space, as long as its edition does.
                store.dropParts(edition.id, keep = wanted)
                for (url in wanted) {
                    ensureActive()
                    if (fetch(edition.id, url) == Fetched.TRY_AGAIN) again = true
                }
            }
            again
        }
    }

    /** The recordings Listen would play for [editionId] if it opened it now; null if they can't be found. */
    private suspend fun wanted(editionId: Long): List<Reading>? = try {
        // Its own Readings: Listen's has the edition being heard, which may be another.
        val readings = Readings(db, choices = { settings.current().recordings })
        ListenBook.open(editions, editionId, readings)?.use { readings.recordings(editionId) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log("Downloads: edition $editionId's recordings couldn't be found (${e.javaClass.simpleName})")
        null
    }

    private enum class Fetched { SETTLED, TRY_AGAIN }

    private suspend fun fetch(editionId: Long, url: String): Fetched {
        if (store.file(editionId, url) != null || store.skipped(editionId, url) != null) return Fetched.SETTLED
        if (!store.open(editionId) { db.editions().byId(editionId)?.let(editions::fileOf) != null }) return Fetched.SETTLED
        val name = "edition $editionId's ${forLog(url)}"
        // A feed can name anything as its audio: only the web is fetched.
        if (!isWebAddress(url)) return skip(editionId, url, "not a web address", name)
        if (store.reuse(editionId, url)) {
            log("Downloads: $name is the one another edition has")
            return Fetched.SETTLED
        }
        val tries = store.tries(editionId, url)
        if (tries >= MAX_TRIES) return skip(editionId, url, "failed $tries times", name)
        // Counted before it starts: an app that dies part way has tried all the same.
        store.setTries(editionId, url, tries + 1)
        val part = store.part(editionId, url)
        val validator = store.validator(editionId, url)
        // Without one, what's arrived can't be carried on from.
        if (validator == null) part.delete()
        val had = part.length()
        val room = freeBytes() - SPARE
        if (room <= 0) return noRoom(editionId, url, tries, name)
        val limit = minOf(maxBytes, had + room)
        var resumable = validator
        var refused: String? = null
        // A try that left more of the file to carry on from got somewhere: it isn't counted.
        fun progressed() = resumable != null && part.length() > had
        try {
            val result = http.download(url, part, validator, limit) { head ->
                resumable = head.validator
                store.setValidator(editionId, url, head.validator)
                isAudio(head.contentType).also { audio -> if (!audio) refused = head.contentType?.substringBefore(';')?.take(40) }
            }
            return when {
                result.saved -> {
                    val bytes = part.length()
                    if (store.keep(editionId, url)) log("Downloads: $name downloaded, ${bytes / 1_000_000} MB") else log("Downloads: $name arrived after its edition went, and was dropped")
                    Fetched.SETTLED
                }
                result.tooLarge && limit < maxBytes -> noRoom(editionId, url, tries, name)
                result.tooLarge -> skip(editionId, url, "over ${maxBytes / 1_000_000} MB", name)
                refused != null -> skip(editionId, url, "not audio ($refused)", name)
                // Asked for more of the file than the server has, or answered with something that isn't
                // the rest of it: asked the same way it would be answered the same way, so from its start next time.
                result.code == 416 || result.startOver -> {
                    store.setValidator(editionId, url, null)
                    part.delete()
                    Fetched.TRY_AGAIN
                }
                result.code in 400..499 && result.code !in WORTH_ANOTHER_TRY -> skip(editionId, url, "the server answered ${result.code}", name)
                else -> {
                    log("Downloads: $name: the server answered ${result.code}; tried again later")
                    Fetched.TRY_AGAIN
                }
            }
        } catch (e: CancellationException) {
            if (progressed()) store.setTries(editionId, url, tries)
            throw e
        } catch (e: IOException) {
            if (!store.has(editionId)) {
                log("Downloads: $name stopped: its edition went, or the downloads were deleted")
                return Fetched.SETTLED
            }
            if (progressed()) store.setTries(editionId, url, tries)
            log("Downloads: $name stopped part way (${e.javaClass.simpleName}); tried again later")
            return Fetched.TRY_AGAIN
        }
    }

    private fun skip(editionId: Long, url: String, why: String, name: String): Fetched {
        store.skip(editionId, url, why)
        log("Downloads: $name isn't downloaded ($why): it plays from the web")
        return Fetched.SETTLED
    }

    /**
     * Not enough room is nobody's failure: it isn't counted, and waits for the next run asked for.
     * What had arrived goes: a phone this full needs the space more.
     */
    private fun noRoom(editionId: Long, url: String, tries: Int, name: String): Fetched {
        store.setTries(editionId, url, tries)
        store.part(editionId, url).delete()
        store.setValidator(editionId, url, null)
        log("Downloads: no room for $name")
        return Fetched.SETTLED
    }

    /** The space the downloads take, in bytes, following [RecordingStore.changes]. */
    val bytes: Flow<Long> = store.changes.map { store.bytes() }.flowOn(Dispatchers.IO)

    /**
     * Deletes every download, one arriving now included. The editions here now aren't downloaded
     * again, or a delete would only last until the next run; Listen plays theirs from the web.
     */
    suspend fun deleteAll() = withContext(Dispatchers.IO) {
        store.deleteAll(through = db.editions().withFiles().maxOfOrNull { it.id } ?: 0L)
        log("Downloads: all deleted")
    }

    companion object {
        /** Tries without getting anywhere before a recording is left to the web. */
        const val MAX_TRIES = 4

        /** Four hours at 192 kbps is 350 MB: more than this is a video, or not what the feed said. */
        const val MAX_BYTES = 500_000_000L

        /** Room left over: a full phone misbehaves in other ways. */
        const val SPARE = 100_000_000L

        // Timed out, too early, too many requests.
        private val WORTH_ANOTHER_TRY = setOf(408, 425, 429)

        /**
         * Whether a file the server calls [contentType] may be a recording. Hosts are loose about
         * it (MP3s as octet-stream, force-download, even text/plain), so only what's plainly
         * something else is refused: a web page where the file was, a sign-in, an API's or a
         * feed's answer, a picture. A playlist isn't the audio either: it names files that would
         * still be fetched as it plays.
         */
        internal fun isAudio(contentType: String?): Boolean {
            val type = contentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
            return type != "text/html" && !type.startsWith("image/") && NOT_AUDIO.none { it in type }
        }

        private val NOT_AUDIO = listOf("xml", "json", "mpegurl", "scpls")
    }
}

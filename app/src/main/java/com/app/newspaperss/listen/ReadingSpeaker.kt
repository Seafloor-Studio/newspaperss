package com.app.newspaperss.listen

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import android.net.Uri
import java.io.File
import java.util.Locale

/**
 * Which articles the reader has turned back to Listen's voice from their recording, by edition
 * and page. Kept, so the choice holds across restarts.
 */
interface ReadingChoices {
    fun voiceInstead(editionId: Long, page: Int): Boolean

    fun setVoiceInstead(editionId: Long, page: Int, instead: Boolean)
}

class StoredReadingChoices(context: Context) : ReadingChoices {
    private val prefs = context.getSharedPreferences("reading-choices", Context.MODE_PRIVATE)

    override fun voiceInstead(editionId: Long, page: Int) = prefs.getBoolean("$editionId:$page", false)

    override fun setVoiceInstead(editionId: Long, page: Int, instead: Boolean) {
        prefs.edit().apply { if (instead) putBoolean("$editionId:$page", true) else remove("$editionId:$page") }.apply()
    }

    /** Drops an edition's choices once its book is gone, when Listen can't play it again. */
    fun forget(editionId: Long) {
        val keys = prefs.all.keys.filter { it.startsWith("$editionId:") }
        if (keys.isNotEmpty()) prefs.edit().apply { keys.forEach(::remove) }.apply()
    }
}

/**
 * Listen's voice, with an article's recording in its place where it has one ([Reading]): the voice
 * reads the article's heading, says what's coming ("Now its recorded reading, 12 minutes.", or for
 * a transcript "Now the episode itself, 1 hour 27 minutes."), and
 * the recording plays the rest, from its download if it has one and else from the web. The reader can turn an article back to the voice
 * ([setVoiceInstead]), and a recording that won't play hands back to the voice from where it got.
 *
 * Playing a recording, it reports each line's start as the recording reaches its share of the
 * article, by how long the voice would take over the lines before it, so the player tints, saves
 * and moves on as it does for the voice. It's only near: a reading isn't timed sentence by
 * sentence, and an author strays from the text.
 *
 */
class ReadingSpeaker(
    private val voice: Speaker,
    private val audio: ReadingAudio,
    private val readingAt: (editionId: Long, page: Int) -> Reading?,
    private val choices: ReadingChoices,
    private val log: (String) -> Unit = {},
    /** Said after the title of a page read by the voice, once (see [Readings.preludeAt]). */
    private val preludeAt: (editionId: Long, page: Int) -> Readings.Prelude? = { _, _ -> null },
    /** An edition's recording on the phone, once all of it is downloaded ([RecordingStore.file]): played rather than streamed. */
    private val downloaded: (editionId: Long, url: String) -> File? = { _, _ -> null },
) : Speaker {
    override var listener: Speaker.Listener? = null

    /** Plays on from a line, as a tap on it does: the voice takes over there when a recording fails. */
    var restart: (LineId) -> Unit = {}

    /**
     * Moves on from the page of a line, as ⏭ does: an episode after the edition that won't play
     * has nothing for the voice to read instead, only its time in marks.
     */
    var skip: (LineId) -> Unit = {}

    /** The article that has a recording, while it's the one playing: shown, with the switch. */
    data class Now(val editionId: Long, val page: Int, val reading: Reading, val voiceInstead: Boolean)

    private val _now = MutableStateFlow<Now?>(null)
    val now: StateFlow<Now?> = _now.asStateFlow()

    private var article: Pair<Long, Int>? = null
    /** The recording the current article plays, or null in the voice. */
    private var reading: Reading? = null
    private val failed = mutableSetOf<Pair<Long, Int>>()

    /** The body's first line, queued behind the heading: the handover starts once the heading's said. */
    private var waiting: LineId? = null
    /** The handover being said, for the line the recording starts from. */
    private var handingOver: LineId? = null
    private var rate = 1f
    /** Articles whose recording has been announced: once is enough. */
    private val announced = mutableSetOf<Pair<Long, Int>>()
    /** Pages whose prelude has been said, as for [announced]. */
    private val preluded = mutableSetOf<Pair<Long, Int>>()
    /**
     * A page read by the voice, held behind its prelude: the prelude's id, and the lines asked for
     * meanwhile. They go on once it's said, the first as a fresh start: a podcast voice only
     * starts a page from one, and queued behind it, it would never play.
     */
    private var preluding: String? = null
    private val held = mutableListOf<Held>()
    /** A page whose heading is said apart, up to its title, then its prelude: started at or before the title's end. */
    private var introducing: Pair<Pair<Long, Int>, Readings.Prelude>? = null
    /** A page whose next line starts afresh: released from behind a prelude before it was asked for. */
    private var afresh: Pair<Long, Int>? = null

    private class Held(val id: String, val text: String, val language: String?, val rate: Float)

    /** How long each recording is, as the player found: by address. */
    private val lengths = mutableMapOf<String, Long>()
    /** A share of the recording to seek to once its length is known: asked for before it was. */
    private var seekWhenKnown: Double? = null

    /** Where the recording playing comes from: its address, or its download's. Places and lengths are kept by its address either way. */
    private var source: String? = null
    /** Downloads that wouldn't play: streamed from then on, where the same file may yet play. */
    private val unplayable = mutableSetOf<File>()

    /** What's playing: the line it started from, and the last line reported. */
    private var playing: LineId? = null
    private var reported = -1
    /** How far into the recording it last was, for the log when it stops. */
    private var atMs = 0L
    /**
     * The line a paused recording had reached, and how far into it it was: played again from that
     * line, it plays on from there rather than the line's start, which for an episode's marks or
     * a reading without them can be minutes back.
     */
    private var left: Pair<LineId, Long>? = null
    /** The voice saying an episode won't play: only its own end moves on, not one said before a seek. */
    private var skipping: String? = null

    init {
        voice.listener = object : Speaker.Listener {
            override fun onStart(id: String) {
                if (!id.startsWith(HANDOVER) && !id.startsWith(SKIPPING) && !id.startsWith(PRELUDE)) listener?.onStart(id.removePrefix(HEADING))
            }

            override fun onDone(id: String) {
                // Said: not again. One stopped part way is said again from the page's start.
                if (id.startsWith(PRELUDE)) {
                    LineId.parse(id.removePrefix(PRELUDE))?.let { preluded += it.editionId to it.page }
                    return preludeOver(id)
                }
                if (id.startsWith(HANDOVER)) return handedOver(id)
                if (id.startsWith(SKIPPING)) return skipped(id)
                val own = id.removePrefix(HEADING)
                // The title's last line is over once its prelude is: on a page with nothing after
                // it, the player would move on and cut the prelude off.
                if (preluding == "$PRELUDE$own") return
                listener?.onDone(own)
                headingSaid(own)
            }

            override fun onError(id: String) {
                // A handover or prelude the voice can't say is skipped: the recording plays anyway.
                if (id.startsWith(PRELUDE)) return preludeOver(id)
                if (id.startsWith(HANDOVER)) return handedOver(id)
                if (id.startsWith(SKIPPING)) return skipped(id)
                val own = id.removePrefix(HEADING)
                // The title's last line won't say: nor its prelude, and the lines after go on.
                if (preluding == "$PRELUDE$own") releaseHeld()
                listener?.onError(own)
                // A heading line the voice couldn't say is past too: the recording mustn't wait for it.
                headingSaid(own)
            }
        }
        audio.listener = object : ReadingAudio.Listener {
            override fun onPosition(ms: Long, durationMs: Long) = reach(ms, durationMs)
            override fun onEnded() = ended()
            override fun onError(code: String) = failedToPlay(code)
        }
    }

    override fun speak(id: String, text: String, language: String?, rate: Float, flush: Boolean): Boolean {
        val line = LineId.parse(id)
        if (line == null) {
            // Not a line of an edition (Settings' sample): the voice, the recording stopped.
            stopRecording()
            return voice.speak(id, text, language, rate, flush)
        }
        val here = line.editionId to line.page
        if (flush) skipping = null
        if (here != article || flush) choose(here)
        if (flush) stopRecording()
        if (flush) {
            preluding = null
            held.clear()
        }
        val reading = reading ?: return byTheVoice(line, here, id, text, language, rate, flush)
        // The heading, as plain speech rather than a line of the edition: a podcast voice given
        // the article's line would play the whole article from its own audio.
        if (line.line < reading.bodyLine) {
            // Once, before the first episode after the edition: the closing page sounds like the end.
            val prelude = reading.prelude?.takeIf { line.line == 0 && here !in preluded }
            if (prelude != null) {
                voice.speak("$PRELUDE$id", prelude, null, rate, flush)
                return voice.speak("$HEADING$id", text, language, rate, flush = false)
            }
            return voice.speak("$HEADING$id", text, language, rate, flush)
        }
        this.rate = rate
        if (!flush) {
            // The recording carries on through it, or the handover's on its way.
            if (playing == null && handingOver == null) waiting = line
            return true
        }
        voice.stop()
        // Announced once an article: not again on every pause and play.
        if (line.line == reading.bodyLine && here !in announced) handOver(line) else play(line)
        return true
    }

    /** A line with no recording: the voice's, with the page's prelude after its title if it has one not yet said. */
    private fun byTheVoice(line: LineId, here: Pair<Long, Int>, id: String, text: String, language: String?, rate: Float, flush: Boolean): Boolean {
        if (preluding != null) {
            held += Held(id, text, language, rate)
            return true
        }
        // Queued behind a prelude, a podcast voice would never play it.
        if (afresh == here && !flush) {
            afresh = null
            return voice.speak(id, text, language, rate, flush = true)
        }
        if (flush) {
            afresh = null
            introducing = preludeAt(line.editionId, line.page)?.takeIf { here !in preluded && line.line <= it.afterLine }?.let { here to it }
        }
        val prelude = introducing?.takeIf { it.first == here && line.line <= it.second.afterLine }?.second
            ?: return voice.speak(id, text, language, rate, flush)
        // The heading up to the title, then the prelude, as plain speech: a podcast voice given
        // a line of the page would play on through it. The lines after wait for the prelude.
        val spoken = voice.speak("$HEADING$id", text, language, rate, flush)
        if (line.line < prelude.afterLine) return spoken
        introducing = null
        preluding = "$PRELUDE$id"
        voice.speak("$PRELUDE$id", prelude.text, null, rate, flush = false)
        return spoken
    }

    /** The prelude is over, said or not: so is the title's last line, and the lines held behind it go on. */
    private fun preludeOver(preludeId: String) {
        if (preludeId != preluding) return
        listener?.onDone(preludeId.removePrefix(PRELUDE))
        // Moved on by the player on that line's end (the page's last): nothing to go on with.
        if (preludeId == preluding) releaseHeld()
    }

    private fun releaseHeld() {
        val page = preluding?.let { LineId.parse(it.removePrefix(PRELUDE)) }
        afresh = page?.takeIf { held.isEmpty() }?.let { it.editionId to it.page }
        preluding = null
        val lines = held.toList()
        held.clear()
        lines.forEachIndexed { i, it -> voice.speak(it.id, it.text, it.language, it.rate, flush = i == 0) }
    }

    /** Turns [page] of [editionId] back to the voice, or to its recording again; the player then plays on from [line]. */
    fun setVoiceInstead(editionId: Long, page: Int, instead: Boolean, line: Int) {
        choices.setVoiceInstead(editionId, page, instead)
        // Asked for again after it failed: worth another try, the connection may be back.
        if (!instead) failed -= editionId to page
        val reading = readingAt(editionId, page)
        log("Reading: edition $editionId page $page ${if (instead) "switched to the voice" else "back to its recording"} at line $line (${what(reading)}, ${forLog(reading?.url)})")
        _now.value = _now.value?.takeIf { it.editionId == editionId && it.page == page }?.copy(voiceInstead = instead)
        article = null
    }

    private fun choose(here: Pair<Long, Int>) {
        article = here
        waiting = null
        handingOver = null
        val (editionId, page) = here
        val found = readingAt(editionId, page)
        // One that failed to play is the voice's too, until the reader asks for it again. Not an
        // episode after the edition: the voice has nothing to read for it, so it's tried again.
        val instead = found != null && !found.atTheEnd && (choices.voiceInstead(editionId, page) || here in failed)
        _now.value = found?.let { Now(editionId, page, it, instead) }
        reading = found?.takeIf { !instead }
    }

    /** The heading's last line is over, with the body queued behind it: time to hand over. */
    private fun headingSaid(id: String) {
        val line = LineId.parse(id) ?: return
        waiting?.takeIf { it.copy(line = it.line - 1) == line }?.let(::handOver)
    }

    private fun handOver(line: LineId) {
        val reading = reading ?: return
        waiting = null
        handingOver = line
        article?.let { announced += it }
        voice.speak("$HANDOVER$line", announcement(reading), null, rate, flush = true)
    }

    private fun handedOver(id: String) {
        val line = handingOver?.takeIf { "$HANDOVER$it" == id } ?: return
        handingOver = null
        play(line)
    }

    private fun play(from: LineId) {
        val reading = reading ?: return
        stopRecording()
        playing = from
        reported = from.line - 1
        // By the length the player found, as reach() reaches lines by, else the feed's. Without
        // either, it starts from the beginning and seeks once the player knows the length.
        val total = markedMs(reading) ?: lengths[reading.url] ?: reading.seconds?.let { it * 1000L }
        val share = reading.shareAt(from.line)
        // By place: every pause and play is a new generation of the player's lines.
        val resume = left?.takeIf { (line, _) -> line.copy(generation = from.generation) == from }?.second
        left = null
        val ms = resume ?: total?.let { (share * it).toLong() } ?: 0L
        seekWhenKnown = share.takeIf { resume == null && total == null && it > 0 }
        atMs = ms
        val file = downloaded(from.editionId, reading.url)?.takeIf { it !in unplayable }
        source = file?.let { Uri.fromFile(it).toString() } ?: reading.url
        log("Reading: edition ${from.editionId} page ${from.page} from line ${from.line}: ${forLog(reading.url)}${if (file != null) ", downloaded," else ""} at ${ms / 1000}s, speed ${"%.1f".format(Locale.ROOT, rate)}")
        audio.play(source!!, ms, rate)
    }

    /** Reports every line the recording has reached, [ms] into it. */
    private fun reach(ms: Long, durationMs: Long) {
        val at = playing ?: return
        val reading = reading ?: return
        if (durationMs > 0) lengths[reading.url] = durationMs
        seekWhenKnown?.let { share ->
            if (durationMs <= 0) return
            seekWhenKnown = null
            atMs = (share * durationMs).toLong()
            audio.play(source ?: reading.url, atMs, rate)
            return
        }
        atMs = ms
        val total = markedMs(reading) ?: durationMs.takeIf { it > 0 } ?: reading.seconds?.let { it * 1000L } ?: return
        val share = (ms + Media3Audio.TICK_MS).toDouble() / total
        val upTo = reading.bodyLine + reading.starts.indexOfLast { it <= share }
        while (reported < upTo.coerceAtMost(at.lines - 1)) {
            reported++
            if (reported >= at.line) listener?.onStart(at.copy(line = reported).toString())
        }
    }

    private fun ended() {
        val at = playing ?: return
        // The rest of the lines, however far the ticks got: not through reach(), which would
        // learn a length from it.
        while (reported < at.lines - 1) {
            reported++
            if (reported >= at.line) listener?.onStart(at.copy(line = reported).toString())
        }
        reading?.let { r -> (lengths[r.url] ?: r.seconds?.let { it * 1000L })?.let { atMs = it } }
        stopRecording("played to the end")
        left = null
        listener?.onDone(at.copy(line = at.lines - 1).toString())
    }

    /** The recording won't play (no connection, gone): the voice reads on from where it got to, and keeps this article. */
    private fun failedToPlay(code: String) {
        val at = playing ?: return
        val url = reading?.url
        if (url != null && source != url) {
            // The download, not the recording: what the server sent may not have been it. From the web, from where it got.
            downloaded(at.editionId, url)?.let { unplayable += it }
            log("Reading: ${forLog(url)}'s download failed ($code); from the web instead")
            source = url
            audio.play(url, atMs, rate)
            return
        }
        if (reading?.atTheEnd == true) {
            log("Reading: ${forLog(reading?.url)} failed ($code); an episode after the edition, so on to the next page")
            stopRecording()
            skipping = "$SKIPPING$at"
            voice.speak(skipping!!, "The episode won't play right now.", null, rate, flush = true)
            return
        }
        article?.let { failed += it }
        val line = maxOf(reported, at.line)
        log("Reading: ${forLog(reading?.url)} failed ($code); the voice from line $line")
        stopRecording()
        reading = null
        _now.value = _now.value?.copy(voiceInstead = true)
        restart(at.copy(line = line))
    }

    /**
     * Stops the recording, logging how far it got when there's a [why]: whether readings are
     * listened to or left. Every pause, skip and tap stops it, so a stop followed by the same
     * page playing on is a pause.
     */
    private fun stopRecording(why: String? = null) {
        handingOver = null
        seekWhenKnown = null
        val at = playing ?: return
        playing = null
        audio.stop()
        if (why == null) return
        val total = reading?.let { r -> lengths[r.url] ?: r.seconds?.let { it * 1000L } }
        val of = total?.takeIf { it > 0 }?.let { " of ${clock(it)} (${(100 * atMs / it).coerceIn(0, 100)}%)" } ?: ""
        log("Reading: edition ${at.editionId} page ${at.page} $why at ${clock(atMs)}$of")
    }

    /** An episode after the edition is placed by the length its marks were made from, so "1:30:00" plays from 1:30:00. */
    private fun markedMs(reading: Reading): Long? = reading.seconds?.takeIf { reading.atTheEnd }?.let { it * 1000L }

    private fun skipped(id: String) {
        if (id != skipping) return
        skipping = null
        LineId.parse(id.removePrefix(SKIPPING))?.let { skip(it) }
    }

    override fun stop() {
        left = null
        waiting = null
        skipping = null
        preluding = null
        held.clear()
        introducing = null
        afresh = null
        stopRecording("stopped")
        voice.stop()
    }

    override fun pause() {
        // Nothing playing (play, after a pause, pauses first): the place stays. Still waiting to
        // seek, it isn't where atMs says yet.
        val place = when (val at = playing) {
            null -> left
            else -> (at.copy(line = maxOf(reported, at.line)) to atMs).takeIf { seekWhenKnown == null }
        }
        stop()
        left = place
    }

    override fun release() {
        stopRecording()
        audio.release()
        voice.release()
    }

    private companion object {
        /** Ids of the voice's announcement before a recording: not a line of the page. */
        const val HANDOVER = "reading:"

        /** Ids of the heading lines of an article with a recording, said as plain speech. */
        const val HEADING = "heading:"

        /** Ids of the voice saying an episode won't play, before moving on. */
        const val SKIPPING = "skipping:"

        /** Ids of the voice saying that episodes follow the edition, before the first one's heading. */
        const val PRELUDE = "prelude:"

        fun what(reading: Reading?) = when {
            reading?.episode == true -> "its episode"
            reading?.own == true -> "its own audio"
            else -> "its audio version"
        }

        fun clock(ms: Long) = (ms / 1000).let { "%d:%02d".format(Locale.ROOT, it / 60, it % 60) }

    }
}

/**
 * A recording's address as the audio log shows it: no query, fragment or sign-in. A private
 * feed's episodes carry the subscriber's key in the query (Substack's `?token=`), and the log is
 * something the reader shares.
 */
internal fun forLog(url: String?): String? =
    // Sign-in first: a password can hold a "?" that would otherwise cut it in half.
    url?.replace(Regex("^([a-zA-Z][a-zA-Z0-9+.-]*://)[^/@]*@"), "$1")?.substringBefore('#')?.substringBefore('?')

package com.app.newspaperss.listen

import com.app.newspaperss.core.listen.ListenScript
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.IOException
import kotlin.math.abs

/** The speeds Listen reads at, in the order its speed button steps through them. */
val LISTEN_SPEEDS = listOf(1f, 1.2f, 1.5f, 0.8f)

data class ListenState(
    val editionId: Long? = null,
    val editionTitle: String = "",
    val pages: List<ListenPage> = emptyList(),
    val at: ListenPosition = ListenPosition(),
    /** The page at [at], once it's read out of the book. */
    val script: ListenScript? = null,
    val playing: Boolean = false,
    val loading: Boolean = false,
    /** Heard to its closing page. */
    val finished: Boolean = false,
    val speed: Float = 1f,
    /** The page's language, when the phone has no voice for it and reads it in its own. */
    val missingLanguage: String? = null,
    val error: String? = null,
    /** In the pause between one article and the next: [at] is already the next one's start. */
    val between: Boolean = false,
) {
    /**
     * About how far in, and how long the whole edition takes, in seconds at normal speed. The
     * episodes after it aren't the edition's: on one, the whole edition is behind.
     */
    val secondsIn: Double get() =
        pages.take(at.page).filter { !it.episode }.sumOf { it.minutes * 60 } + if (pages.getOrNull(at.page)?.episode == true) 0.0 else secondsInPage

    /**
     * How far into the page being read: the share of its sentences heard, of the page's time.
     * The page's time comes from its reading time, as on the edition page, so the two agree.
     */
    val secondsInPage: Double
        get() {
            val script = script ?: return 0.0
            if (script.seconds <= 0.0) return 0.0
            val page = pages.getOrNull(at.page) ?: return 0.0
            // An episode's page is its heading, then its marks: only the marks are its time.
            val from = if (page.episode) script.secondsBefore(script.lines.indexOfFirst { (script.blocks[it.block] as? ListenScript.Block.Text)?.kind == ListenScript.Kind.PARAGRAPH }.coerceAtLeast(0)) else 0.0
            val of = script.seconds - from
            if (of <= 0.0) return 0.0
            return ((script.secondsBefore(at.line) - from) / of).coerceIn(0.0, 1.0) * page.minutes * 60
        }
    val secondsTotal: Double get() = pages.filter { !it.episode }.sumOf { it.minutes * 60 }
}

/**
 * Reads an edition aloud, a line at a time, from where it was left: the one player behind the
 * edition's Listen button, the article view's player and the lock screen's controls. Call it from the
 * main thread.
 *
 * The voice is given the line being read and the one after, so there's no gap between them, and
 * each line's start moves the position: that's what the screen tints and what's saved. Lines
 * carry a generation number, so the end of a line from before a pause or a jump can't move it.
 *
 * The speed is kept in Settings: the player follows [savedSpeed], and [setSpeed] saves to it.
 */
class ListenPlayer(
    private val speaker: Speaker,
    private val progress: ListenProgress,
    private val open: suspend (editionId: Long) -> ListenBook?,
    private val scope: CoroutineScope,
    private val savedSpeed: Flow<Float> = emptyFlow(),
    private val saveSpeed: suspend (Float) -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
    /** Played between articles when one runs into the next, not when the listener skips. */
    private val chime: Chime = Chime.NONE,
    /** An article heard to its end, not skipped: its page, which is its place in the edition. */
    private val onHeard: (editionId: Long, page: Int) -> Unit = { _, _ -> },
) : Speaker.Listener {
    private val _state = MutableStateFlow(ListenState())
    val state: StateFlow<ListenState> = _state.asStateFlow()

    private var book: ListenBook? = null
    private var job: Job? = null
    private var generation = 0
    private var queued = -1
    private var lineStartedAt = 0L
    private var errors = 0
    /** A line of the page on now that the voice couldn't say, so it wasn't heard to its end. */
    private var unsaid = false
    /** A page is being read out of the book: until it is, the script and position are the old page's. */
    private var turning = false
    private var turns = 0
    /** The pause between articles is playing: the position is already the next article's start. */
    private val chiming get() = _state.value.between
    /** The page the pause came after, for ↶: empty pages may lie between it and [ListenState.at]. */
    private var pausedAfter = 0
    private var savingSpeed = 0
    /**
     * On the closing page, come back to from an episode (⏮, or the contents) rather than reached
     * from the last article: an episode played on its own from the edition's page says nothing
     * of whether the edition was heard, so neither the closing page nor its end is kept for it.
     */
    private var endOutOfOrder = false

    init {
        speaker.listener = this
        scope.launch {
            // Until a speed set here is saved, the store still hands back the one before it.
            savedSpeed.collect { if (savingSpeed == 0) applySpeed(it) }
        }
    }

    /**
     * Starts [editionId] at [from], or where it was left (from the top once it was finished).
     * [from] at an episode's start is the episode picked, so it plays from its own place.
     * With [episode], at that episode's page (by its audio, as which episodes follow the
     * edition can change) from its own place; where it would otherwise start if it isn't there.
     */
    fun start(editionId: Long, from: ListenPosition? = null, episode: String? = null) {
        if (_state.value.editionId == editionId && book != null) {
            val current = _state.value
            // Left on an episode played on its own, a plain start is the edition's Resume, as its button says.
            val resume = progress.get(editionId)?.takeUnless { progress.finished(editionId) }
                ?.takeIf { current.pages.getOrNull(current.at.page)?.episode == true }
            val at = episode?.let { episodeStart(editionId, current.pages, it) } ?: from?.let { ownPlace(editionId, current.pages, it) } ?: resume
            if (at != null) seek(at) else play()
            return
        }
        endOutOfOrder = false
        unsaid = false
        silence()
        job?.cancel()
        // A turn cancelled before it ran never reaches its finally.
        turning = false
        book?.close()
        book = null
        _state.value = ListenState(editionId = editionId, loading = true, playing = true, speed = _state.value.speed)
        job = scope.launch {
            val opened = open(editionId)
            if (opened == null) {
                _state.update { it.copy(loading = false, playing = false, error = "This edition's file is gone, so it can't be read aloud.") }
                return@launch
            }
            book = opened
            _state.update { it.copy(editionTitle = opened.title, pages = opened.pages, loading = false) }
            // The store's first value can come after the book opens, and the first line would restart at it.
            if (savingSpeed == 0) savedSpeed.firstOrNull()?.let { speed -> _state.update { it.copy(speed = speed) } }
            val at = episode?.let { episodeStart(editionId, opened.pages, it) } ?: from?.let { ownPlace(editionId, opened.pages, it) } ?: progress.get(editionId)?.takeUnless { progress.finished(editionId) } ?: ListenPosition()
            goTo(at)
        }
    }

    fun play() {
        val current = _state.value
        if (book == null || current.loading) return
        if (current.finished) {
            move(ListenPosition(), play = true)
            return
        }
        if (current.script == null) {
            move(current.at, play = true)
            return
        }
        _state.update { it.copy(playing = true, error = null) }
        // Mid-turn, the new page starts itself once it's read; mid-pause, once the pause ends.
        if (!turning && !chiming) speakFrom(current.at.line, keepPlace = true)
    }

    fun pause() {
        silence(keepPlace = true)
        _state.update { it.copy(playing = false) }
    }

    fun toggle() = if (_state.value.playing) pause() else play()

    /**
     * ↶: while playing, back to the start of the sentence being read, or to the one before if
     * it has only just started (so a second tap goes further back). Paused, the one before.
     */
    fun back() {
        val current = _state.value
        if (turning) return
        // In the pause, the last thing heard is the article before's end.
        if (chiming) return move(ListenPosition(pausedAfter, Int.MAX_VALUE), play = true)
        val script = current.script ?: return
        val restart = current.playing && now() - lineStartedAt >= BACK_GRACE_MS
        val line = if (restart) current.at.line else current.at.line - 1
        when {
            line >= 0 -> goToLine(line, script)
            current.at.page > 0 -> move(ListenPosition(current.at.page - 1, Int.MAX_VALUE), current.playing, back = true)
            else -> goToLine(0, script)
        }
    }

    /** ↷: the next sentence. */
    fun forward() {
        val current = _state.value
        if (turning) return
        // In the pause, on to the next article's first sentence, not past it.
        if (chiming) return speakFrom(current.at.line)
        val script = current.script ?: return
        if (current.at.line < script.lines.lastIndex) goToLine(current.at.line + 1, script) else nextPage(current.playing)
    }

    /** ⏭: the next article. */
    fun next() = nextPage(_state.value.playing)

    /** ⏮: back to the start of this article, or the one before from its first few sentences. */
    fun previous() {
        val current = _state.value
        val page = if (current.at.line >= RESTART_AFTER_LINES || current.at.page == 0) current.at.page else current.at.page - 1
        move(ListenPosition(page, 0), current.playing, back = page < current.at.page)
    }

    /** Plays from [position]: a tapped sentence, or an article picked from the contents. */
    fun seek(position: ListenPosition) = move(position, play = true)

    /** Plays [page] from its start, or an episode from its own place: picked from the contents, a swipe, a car's list. */
    fun playPage(page: Int) {
        val current = _state.value
        seek(ownPlace(current.editionId ?: return, current.pages, ListenPosition(page, 0)))
    }

    /** Sets and saves the speed: one of [LISTEN_SPEEDS], the nearest to what a car or watch asks for. */
    fun setSpeed(speed: Float) {
        val listed = LISTEN_SPEEDS.minBy { abs(it - speed) }
        applySpeed(listed)
        savingSpeed++
        scope.launch {
            try {
                saveSpeed(listed)
            } catch (_: IOException) {
                // Not kept (a full disk, say): the catch-up below goes back to the kept speed rather than crash.
            } finally {
                savingSpeed--
            }
            // A change made elsewhere while this was saving was passed over: catch up with the store.
            if (savingSpeed == 0) savedSpeed.firstOrNull()?.let(::applySpeed)
        }
    }

    /** Says [text] at [speed] in the phone's own voice, pausing the edition: Settings' sample. */
    fun sample(text: String, speed: Float) {
        if (_state.value.playing) pause() else silence()
        // Its id names no line, so its start and end move nothing.
        speaker.speak(SAMPLE_ID, text, null, speed, flush = true)
    }

    /** Lets [editionId] go if it's the one loaded: its book was deleted. */
    fun forget(editionId: Long) {
        if (_state.value.editionId == editionId) stop()
    }

    /** Stops and lets the edition go, closing its book. */
    fun stop() {
        silence()
        job?.cancel()
        turning = false
        book?.close()
        book = null
        _state.value = ListenState(speed = _state.value.speed)
    }

    fun release() {
        stop()
        chime.release()
        speaker.release()
    }

    private fun applySpeed(speed: Float) {
        if (speed == _state.value.speed) return
        _state.update { it.copy(speed = speed) }
        // Mid-pause, the next article starts at the new speed when the pause ends.
        if (_state.value.playing && !turning && !chiming) speakFrom(_state.value.at.line, keepPlace = true)
    }

    private fun nextPage(play: Boolean, chimeFirst: Boolean = false) {
        val current = _state.value
        if (chimeFirst) pausedAfter = current.at.page
        // Past its closing page, into the episodes after it, the edition is heard: Resume and
        // "Finish it first?" are about the paper, not an hour's episode left part way.
        if (current.pages.getOrNull(current.at.page)?.end == true && !endOutOfOrder) current.editionId?.let(progress::finish)
        // Run to its end, not skipped with ⏭: heard.
        if (chimeFirst) {
            heardEpisode()
            val page = current.pages.getOrNull(current.at.page)
            if (page != null && !page.end && !page.episode && !unsaid) current.editionId?.let { onHeard(it, current.at.page) }
        }
        // An episode carries on from its own place, played part way on its own before.
        val next = current.at.page + 1
        val from = current.editionId?.let { ownPlace(it, current.pages, ListenPosition(next, 0)) } ?: ListenPosition(next, 0)
        if (current.at.page < current.pages.lastIndex) move(from, play, chimeFirst) else finish()
    }

    private fun goToLine(line: Int, script: ListenScript) {
        val current = _state.value
        val at = ListenPosition(current.at.page, line.coerceIn(0, script.lines.lastIndex))
        _state.update { it.copy(at = at) }
        save(at)
        // Paused, ↶ or ↷ forgets where a recording was paused: played, it's from the line's start.
        if (current.playing) speakFrom(at.line) else speaker.stop()
    }

    /** @param back going back with ⏮ or ↶: a page with nothing to say is passed over backwards. */
    private fun move(position: ListenPosition, play: Boolean, chimeFirst: Boolean = false, back: Boolean = false) {
        val current = _state.value
        endOutOfOrder = current.pages.getOrNull(current.at.page)?.episode == true || (endOutOfOrder && position.page == current.at.page)
        silence()
        job?.cancel()
        // Playing or not is decided now, so a pause while the page is read out of the book holds.
        _state.update { it.copy(playing = play) }
        turning = true
        val turn = ++turns
        job = scope.launch {
            try {
                goTo(position, chimeFirst, back)
            } finally {
                // A cancelled turn ends after the one that replaced it began.
                if (turn == turns) turning = false
            }
        }
    }

    private suspend fun goTo(position: ListenPosition, chimeFirst: Boolean = false, back: Boolean = false) {
        val opened = book ?: return
        val page = position.page.coerceIn(0, opened.pages.lastIndex)
        val current = _state.value
        val script = if (page == current.at.page && current.script != null) current.script else opened.script(page)
        if (script == null) {
            // The book can't be read (deleted or pruned before it was opened, or broken): say so,
            // and keep the place, rather than pass over every page to "the end".
            silence()
            _state.update { it.copy(playing = false, error = "This edition's file can't be read, so it can't be read aloud.") }
            return
        }
        if (script.lines.isEmpty()) {
            // A page with nothing to say, like an article that's only a video, is passed over for the
            // nearest that has something: forwards, or backwards for ⏮ and ↶ (on to the line they
            // asked for there), and forwards after all with none before it. One that won't read is
            // gone to, to say so.
            val ahead = (page + 1..opened.pages.lastIndex).toList()
            val order = if (back) (page - 1 downTo 0).toList() + ahead else ahead
            val to = order.firstOrNull { i -> opened.script(i)?.lines?.isNotEmpty() != false }
            if (to == null) finish() else goTo(ListenPosition(to, if (to < page) position.line else 0), chimeFirst)
            return
        }
        val at = ListenPosition(page, position.line.coerceIn(0, script.lines.lastIndex))
        if (page != current.at.page) unsaid = false
        _state.update { it.copy(at = at, script = script, finished = false, missingLanguage = null, error = null) }
        save(at)
        if (!_state.value.playing) return
        if (!chimeFirst) {
            speakFrom(at.line)
            return
        }
        // A pause, skip or stop during the chime moves the generation on, and the chime with it.
        val chimed = generation
        _state.update { it.copy(between = true) }
        chime.play {
            if (generation != chimed || !_state.value.playing) return@play
            speakFrom(at.line)
        }
    }

    /** [audio]'s page in [pages], from its own place unless it was heard to its end. */
    private fun episodeStart(editionId: Long, pages: List<ListenPage>, audio: String): ListenPosition? {
        val page = pages.indexOfFirst { it.audio == audio }.takeIf { it >= 0 } ?: return null
        return ownPlace(editionId, pages, ListenPosition(page, 0))
    }

    /** [at], or for an episode's start, its own place unless it was heard to its end. */
    private fun ownPlace(editionId: Long, pages: List<ListenPage>, at: ListenPosition): ListenPosition {
        val audio = pages.getOrNull(at.page)?.audio?.takeIf { at.line == 0 } ?: return at
        return ListenPosition(at.page, progress.episode(editionId, audio)?.takeUnless { it.finished }?.line ?: 0)
    }

    /** The episode playing was heard to its end: listed as heard, and played again from its start. */
    private fun heardEpisode() {
        val current = _state.value
        val audio = current.pages.getOrNull(current.at.page)?.audio ?: return
        progress.setEpisode(current.editionId ?: return, audio, EpisodePlace(0, finished = true))
    }

    private fun finish() {
        silence()
        val current = _state.value
        // The last episode's end says nothing of the edition, which may not have been heard.
        if (current.pages.getOrNull(current.at.page)?.episode != true && !endOutOfOrder) current.editionId?.let(progress::finish)
        _state.update { it.copy(playing = false, finished = true) }
    }

    /** [keepPlace] for a pause or a change of speed, so a recording plays on from where it got (see [Speaker.pause]). */
    private fun silence(keepPlace: Boolean = false) {
        generation++
        queued = -1
        if (_state.value.between) _state.update { it.copy(between = false) }
        chime.stop()
        if (keepPlace) speaker.pause() else speaker.stop()
    }

    private fun speakFrom(line: Int, keepPlace: Boolean = false) {
        silence(keepPlace)
        queued = line
        say(line, flush = true)
        queueNext()
    }

    private fun queueNext() {
        val script = _state.value.script ?: return
        if (queued < script.lines.lastIndex) {
            queued++
            say(queued, flush = false)
        }
    }

    private fun say(line: Int, flush: Boolean) {
        val current = _state.value
        val script = current.script ?: return
        val id = LineId(generation, current.editionId ?: return, current.at.page, line, script.lines.size)
        val installed = speaker.speak(id.toString(), script.lines[line].spoken, script.language, current.speed, flush)
        val missing = script.language.takeUnless { installed }
        if (missing != current.missingLanguage) _state.update { it.copy(missingLanguage = missing) }
    }

    /**
     * An episode after the edition keeps its own place (see [ListenProgress.episode]), not the
     * edition's: which episodes there are can change by the next time it's opened. Nor on the
     * closing page once the edition is heard, as ⏮ from an episode gets there: it would make it
     * unfinished again.
     */
    private fun save(at: ListenPosition) {
        val id = _state.value.editionId ?: return
        val page = _state.value.pages.getOrNull(at.page)
        if (page?.episode == true) {
            page.audio?.let { progress.setEpisode(id, it, EpisodePlace(at.line)) }
            return
        }
        if (page?.end == true && (progress.finished(id) || endOutOfOrder)) return
        progress.set(id, at)
    }

    /** The line an id names, if it's of the current generation and page. */
    private fun lineOf(id: String): Int? {
        val line = LineId.parse(id) ?: return null
        val current = _state.value
        if (line.generation != generation || line.editionId != current.editionId || line.page != current.at.page) return null
        return line.line
    }

    override fun onStart(id: String) {
        val line = lineOf(id) ?: return
        lineStartedAt = now()
        errors = 0
        val current = _state.value
        if (line != current.at.line) {
            val at = current.at.copy(line = line)
            _state.update { it.copy(at = at) }
            save(at)
        }
        if (queued == line) queueNext()
    }

    override fun onDone(id: String) {
        val line = lineOf(id) ?: return
        val script = _state.value.script ?: return
        if (line == script.lines.lastIndex) nextPage(play = true, chimeFirst = true)
    }

    /** One line the voice can't say is passed over; three in a row, and it's the voice that's stuck. */
    override fun onError(id: String) {
        val line = lineOf(id) ?: return
        unsaid = true
        if (++errors >= MAX_ERRORS) {
            silence()
            _state.update { it.copy(playing = false, error = "The phone's voice isn't working. Settings › Listening shows the voice this phone has, or offers one. Then try again.") }
            return
        }
        onDone(id)
        if (queued == line) queueNext()
    }

    private companion object {
        const val BACK_GRACE_MS = 2_000L
        const val RESTART_AFTER_LINES = 3
        const val MAX_ERRORS = 3
        const val SAMPLE_ID = "sample"
    }
}

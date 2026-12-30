package com.app.newspaperss.listen

import com.app.newspaperss.core.ReadingTime
import com.app.newspaperss.core.plural
import com.app.newspaperss.core.episodes.AudioLength
import com.app.newspaperss.core.episodes.EpisodeKind
import com.app.newspaperss.core.listen.ListenScript
import com.app.newspaperss.core.listen.ListenTime
import com.app.newspaperss.data.AppDatabase
import com.app.newspaperss.data.ArticleEntity
import com.app.newspaperss.data.EditionContent
import com.app.newspaperss.data.EditionRepository
import com.app.newspaperss.data.PublicationEntity
import com.app.newspaperss.settings.Recordings
import kotlinx.coroutines.CancellationException
import java.util.Locale

/**
 * A recording that plays in an article's place instead of Listen's voice: its audio version (a
 * reading posted beside it), its own audio when that's about as long as its text read aloud, or,
 * for a transcript, its episode.
 *
 * @param bodyLine the page's first line after its heading: the voice reads the source, title and
 *   author, then hands over to the recording.
 * @param starts each line's share of the way through the recording, from [bodyLine] on, by how
 *   long the voice would take over it: where a line is reached, and where a tap on one plays from.
 * @param seconds how long the recording plays, if known.
 * @param own the post's own audio, not its audio version's or its notes post's.
 * @param episode the episode a transcript records, rather than a reading of an article.
 * @param atTheEnd a notes post's episode, played after the edition (see [EndEpisode]).
 */
data class Reading(
    val url: String,
    val seconds: Int?,
    val own: Boolean,
    val bodyLine: Int,
    val starts: List<Double>,
    val episode: Boolean = false,
    val atTheEnd: Boolean = false,
    /**
     * Said before its page's heading: the first episode after the edition says that episodes
     * follow it, which the closing page, from the book, doesn't.
     */
    val prelude: String? = null,
) {
    /** The share of the recording before [line]. */
    fun shareAt(line: Int): Double = starts.getOrElse(line - bodyLine) { if (line < bodyLine) 0.0 else 1.0 }
}

/**
 * A notes post's episode, played after the edition's closing page, on a page of its own.
 *
 * @param notesPage where its notes are read.
 */
data class EndEpisode(val notesPage: Int, val title: String, val source: String?, val reading: Reading) {
    /** Its page: the notes' source and title, then the episode's time in marks (see [script]). */
    val script: ListenScript get() = script(title, source, reading.seconds)

    companion object {
        /**
         * The page's body is a mark every [MARK_SECONDS] of the episode ("0:00", "0:30"), each a
         * line: the player places a recording, pauses and resumes it, skips and shows how far it
         * got by line, so an hour on one line would start again from the top after a pause. Without
         * a length, one line.
         */
        fun script(title: String, source: String?, seconds: Int?): ListenScript = ListenScript(
            listOfNotNull(
                source?.let { ListenScript.Block.Text(ListenScript.Kind.KICKER, listOf(it)) },
                ListenScript.Block.Text(ListenScript.Kind.TITLE, listOf(title)),
                ListenScript.Block.Text(ListenScript.Kind.PARAGRAPH, marks(seconds).map(::clock).ifEmpty { listOf("The episode.") }),
            ),
        )

        /** Where each mark falls, in seconds into the episode. */
        fun marks(seconds: Int?): List<Int> = if (seconds == null || seconds <= 0) emptyList() else (0 until seconds step MARK_SECONDS).toList()

        private fun clock(s: Int) = if (s >= 3600) "%d:%02d:%02d".format(Locale.ROOT, s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(Locale.ROOT, s / 60, s % 60)

        const val MARK_SECONDS = 30
    }
}

/**
 * A page whose body Listen doesn't ask the voice for (see [Readings.leftToRecordings]).
 *
 * @param why for the audio log, after the page's number: "plays its episode".
 * @param heading how many lines the voice still says, before the recording.
 */
data class LeftToRecording(val why: String, val heading: Int)

/** What the voice says between a recording's heading and the recording: "Now the episode itself, 58 minutes." */
fun announcement(reading: Reading): String {
    val what = if (reading.episode) "Now the episode itself" else "Now its recorded reading"
    return reading.seconds?.let { "$what, ${spokenLength(it)}." } ?: "$what."
}

/** How long a recording plays, as the voice says it: "38 minutes", "1 hour 27 minutes". */
fun spokenLength(seconds: Int): String {
    val minutes = maxOf(1, (seconds + 30) / 60)
    if (minutes < 60) return plural(minutes, "minute")
    return listOfNotNull(plural(minutes / 60, "hour"), (minutes % 60).takeIf { it > 0 }?.let { plural(it, "minute") }).joinToString(" ")
}

/**
 * What Listen does with a page whose post has a recording, or is about one: what its banner says,
 * from the same choices Listen makes, so the two can't disagree.
 */
sealed interface Outcome {
    /** Its recording plays in its place. */
    data class Plays(val seconds: Int?) : Outcome

    /** A notes post: read by the voice, its episode played after the edition. */
    data object AfterTheEdition : Outcome

    /** The voice reads it, for [why]; [seconds] a preview's length. */
    data class Read(val why: Why, val seconds: Int? = null) : Outcome

    /**
     * Its recording plays with the post on [page] instead: once an edition. [atTheEnd]: that's a
     * notes post, whose episode plays after the edition.
     */
    data class PlaysWith(val page: Int, val atTheEnd: Boolean = false) : Outcome

    enum class Why {
        /** Its kind's tick is off in Settings › Listening. */
        KIND_OFF,

        /** Its source's recordings are switched off. */
        SOURCE_OFF,
        NO_AUDIO,
        PREVIEW,
        LENGTH_UNKNOWN,
        LENGTH_MISMATCH,

        /** Its page wouldn't read, so nothing could be measured against it. */
        UNREADABLE,
    }
}

/**
 * Which pages of the edition Listen has open play a recording (see [Reading]). Worked out when
 * the edition is opened, so the voice can be chosen at once as each article starts; [choices]
 * are the kinds the reader lets play, read then, so a change in Settings waits for the next
 * edition opened rather than switching voices part way through one.
 */
class Readings(
    private val db: AppDatabase,
    private val choices: suspend () -> Recordings,
    private val log: (String) -> Unit = {},
) {
    /**
     * The edition Listen has open, its pages' recordings, and the episodes after its end, whose
     * pages follow its closing page: only one edition is open at a time.
     */
    @Volatile private var loaded: Loaded? = null

    /** @param titleEnds each notes post's page, and the last line of its title. */
    private class Loaded(
        val editionId: Long,
        val articles: Int,
        val readings: Map<Int, Reading>,
        val ending: List<EndEpisode>,
        val titleEnds: Map<Int, Int>,
        val outcomes: Map<Int, Outcome>,
        val passedOver: Set<Int>,
    )

    /** Said after line [afterLine] of a page, its title's last. */
    data class Prelude(val text: String, val afterLine: Int)

    companion object {
        const val NOTES_PRELUDE = "The episode itself plays after the edition."

        /** Said in place of an episode after the edition that can't be played, before going on to the next. */
        const val WONT_PLAY = "The episode won't play right now."
    }

    /** The recording that plays for [page] of [editionId], if it has one. */
    fun at(editionId: Long, page: Int): Reading? {
        val l = loaded?.takeIf { it.editionId == editionId } ?: return null
        return l.readings[page] ?: l.ending.getOrNull(page - l.articles - 1)?.reading
    }

    /**
     * Said after [page]'s title, read by the voice, when it's a notes post whose episode
     * plays after the edition: the note above its page says so, but nothing would aloud.
     */
    fun preludeAt(editionId: Long, page: Int): Prelude? =
        loaded?.takeIf { it.editionId == editionId }?.titleEnds?.get(page)?.let { Prelude(NOTES_PRELUDE, it) }

    /** What Listen does with each page of [editionId] that has a recording, or is about one, by page. */
    fun outcomes(editionId: Long): Map<Int, Outcome>? = loaded?.takeIf { it.editionId == editionId }?.outcomes

    /**
     * Pages of [editionId] Listen passes over: audio versions whose recording plays on their post's
     * page, so their own short text ("Audio version of …") would only repeat it.
     */
    fun passedOver(editionId: Long): Set<Int> = loaded?.takeIf { it.editionId == editionId }?.passedOver.orEmpty()

    /**
     * The pages of [editionId] whose body Listen doesn't ask the voice for, and why: one that plays
     * a recording in its place, after its heading, or is passed over. Not the episodes after the
     * edition, which aren't pages of its book. For [PodcastMaker], which makes only what the voice
     * will say. Null unless [load] has read the edition.
     */
    fun leftToRecordings(editionId: Long): Map<Int, LeftToRecording>? = loaded?.takeIf { it.editionId == editionId }?.let { l ->
        l.readings.mapValues { (_, reading) -> LeftToRecording("plays ${if (reading.episode) "its episode" else "its recorded reading"}", reading.bodyLine) } +
            l.passedOver.associateWith { LeftToRecording("is passed over (its recording plays on page ${(l.outcomes[it] as? Outcome.PlaysWith)?.page})", 0) }
    }

    /**
     * [leftToRecordings] for an edition's book, opened here to find them. Throws what kept them
     * from being found, where Listen carries on without: [PodcastMaker] says so in its log. Null
     * if the book is gone.
     */
    suspend fun leftToRecordings(editions: EditionRepository, editionId: Long): Map<Int, LeftToRecording>? {
        var notFound: Exception? = null
        val found = ListenBook.open(editions, editionId, this) { notFound = it }?.use { leftToRecordings(editionId) }
        notFound?.let { throw it }
        return found
    }

    /** The pages passed over whose recording plays on [page] of [editionId]: heard when it is. */
    fun passedOverWith(editionId: Long, page: Int): List<Int> = loaded?.takeIf { it.editionId == editionId }?.let { l ->
        l.passedOver.filter { l.outcomes[it] == Outcome.PlaysWith(page) }
    }.orEmpty()

    /**
     * Every recording Listen plays for [editionId]: those in an article's place, in book order,
     * then the episodes after its end. Null unless [load] has read the edition.
     */
    fun recordings(editionId: Long): List<Reading>? = loaded?.takeIf { it.editionId == editionId }?.let { l ->
        l.readings.toSortedMap().values + l.ending.map { it.reading }
    }

    /** The episodes that play after [editionId]'s closing page, in book order. */
    fun ending(editionId: Long): List<EndEpisode> = loaded?.takeIf { it.editionId == editionId }?.ending.orEmpty()

    /**
     * Everything the voice says around [editionId]'s recordings that isn't a line it reads from
     * the edition: each heading before its recording, the prelude and the announcement, and a
     * notes post's heading to its title and the line after it, and what's said for an episode that
     * won't play. The natural voice makes these ahead (see
     * [PodcastMaker]), so they're heard in it too. Empty unless [load] has read the edition.
     */
    suspend fun spokenAround(editionId: Long, script: suspend (page: Int) -> ListenScript?): List<String> {
        val l = loaded?.takeIf { it.editionId == editionId } ?: return emptyList()
        val pages = l.readings.entries.map { (page, reading) -> page to reading } +
            l.ending.mapIndexed { i, end -> l.articles + 1 + i to end.reading }
        return pages.flatMap { (page, reading) ->
            // Kokoro speaks English: a heading in another language stays the phone's.
            val heading = script(page)?.takeIf { PodcastMaker.english(it.language) }?.lines?.take(reading.bodyLine)?.map { it.spoken }.orEmpty()
            listOfNotNull(reading.prelude) + heading + announcement(reading)
        }.plus(
            // A notes post's heading to its title is said apart from its page, before the prelude (see [preludeAt]).
            l.titleEnds.flatMap { (page, end) -> script(page)?.takeIf { PodcastMaker.english(it.language) }?.lines?.take(end + 1)?.map { it.spoken }.orEmpty() },
        ).plus(listOf(NOTES_PRELUDE, WONT_PLAY).filter { l.ending.isNotEmpty() }).distinct()
    }

    /**
     * Finds the recordings for an edition's [contents], in book order, reading the pages that may
     * have one with [script]. Logs what it found, and why each transcript the voice reads has no
     * episode to play: how often each reason comes up, on a reader's own feeds. A source whose
     * recordings are switched off ([PublicationEntity.recordingsOff]) is read by the voice; the
     * switch is read here, so an edition already open carries on as it started.
     *
     * A page nested too deep or too large to read is one that wouldn't read, as it is for the
     * maker: it has no recording, and the pages around it still have theirs.
     */
    suspend fun load(editionId: Long, contents: List<EditionContent>, script: suspend (page: Int) -> ListenScript?) = find(editionId, contents) { page ->
        try {
            script(page)
        } catch (e: StackOverflowError) {
            throw Unreadable(e)
        } catch (e: OutOfMemoryError) {
            throw Unreadable(e)
        }
    }

    /** An Error reading a page, as the Exception every page's reading is guarded against. */
    private class Unreadable(cause: Throwable) : Exception(cause)

    private suspend fun find(editionId: Long, contents: List<EditionContent>, script: suspend (page: Int) -> ListenScript?) {
        val found = mutableMapOf<Int, Reading>()
        val outcomes = mutableMapOf<Int, Outcome>()
        val notes = mutableListOf<String>()
        val read = mutableListOf<String>()
        val choices = choices()
        contents.forEachIndexed { page, content ->
            val article = content.entry.articleId?.let { db.articles().byId(it) } ?: return@forEachIndexed
            val transcript = article.episodeKind == EpisodeKind.TRANSCRIPT
            val kindOn = if (transcript) choices.playEpisodes else choices.playReadings
            // Found whether or not its kind is ticked: the banner says what a tick would play.
            val (reading, why) = try {
                when (article.episodeKind) {
                    EpisodeKind.ARTICLE -> readingOf(article, page, script) to null
                    EpisodeKind.TRANSCRIPT -> episodeOf(article, page, script)
                    else -> null to null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A page that won't read costs its own recording, not the edition's; one switched off had none to cost.
                if (kindOn) read += "page $page (its page wouldn't read)"
                null to null
            }
            // The log counts why the voice reads a transcript; one switched off is just that.
            if (transcript && !kindOn) read += "page $page (transcript: episodes are switched off)"
            if (reading == null) {
                why?.let {
                    if (kindOn) read += "page $page (transcript: ${it.second})"
                    outcomes[page] = it.first
                }
                return@forEachIndexed
            }
            if (!kindOn) {
                outcomes[page] = Outcome.Read(Outcome.Why.KIND_OFF)
                return@forEachIndexed
            }
            if (sourceOff(article)) {
                read += "page $page (its source's recordings are switched off)"
                outcomes[page] = Outcome.Read(Outcome.Why.SOURCE_OFF)
                return@forEachIndexed
            }
            // Each recording plays once: a second post with the same one is read by the voice.
            val first = found.entries.firstOrNull { it.value.url == reading.url }
            if (first != null) {
                read += "page $page (its recording plays on page ${first.key})"
                outcomes[page] = Outcome.PlaysWith(first.key)
                return@forEachIndexed
            }
            found[page] = reading
            outcomes[page] = Outcome.Plays(reading.seconds)
            notes += "page $page (${describe(reading)})"
        }
        val passedOver = audioVersions(contents, found, outcomes, choices.playReadings, script, notes, read)
        val ending = episodesAtTheEnd(contents, found, outcomes, choices.playAtTheEnd)
        val titleEnds = ending.associate { end ->
            // A page that won't read still has its prelude, after its first line.
            val script = try { script(end.notesPage) } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
            end.notesPage to (script?.let(::titleEnd) ?: 0)
        }
        loaded = Loaded(editionId, contents.size, found, ending, titleEnds, outcomes, passedOver)
        log(
            "Readings: edition $editionId, recorded readings: ${notes.joinToString().ifEmpty { "none" }}" +
                (if (choices.playReadings) "" else " (readings are switched off)") +
                (if (read.isEmpty()) "" else "; read by the voice instead: ${read.joinToString()}") +
                (if (passedOver.isEmpty()) "" else "; passed over: " + passedOver.sorted().joinToString { "page $it (its recording plays on page ${(outcomes[it] as? Outcome.PlaysWith)?.page})" }) +
                "; episodes at the end: " + when {
                    !choices.playAtTheEnd -> "switched off"
                    ending.isEmpty() -> "none"
                    else -> ending.joinToString { "page ${it.notesPage}'s, ${minutes(it.reading.seconds)}" }
                },
        )
    }

    /**
     * Audio versions, once the articles have found theirs: one whose post plays it is passed over;
     * one whose post isn't in the edition plays it on its own page, after its heading. Returns the
     * pages passed over.
     */
    private suspend fun audioVersions(
        contents: List<EditionContent>,
        found: MutableMap<Int, Reading>,
        outcomes: MutableMap<Int, Outcome>,
        on: Boolean,
        script: suspend (page: Int) -> ListenScript?,
        notes: MutableList<String>,
        read: MutableList<String>,
    ): Set<Int> {
        val passedOver = mutableSetOf<Int>()
        contents.forEachIndexed { page, content ->
            val article = content.entry.articleId?.let { db.articles().byId(it) } ?: return@forEachIndexed
            if (article.episodeKind != EpisodeKind.AUDIO_VERSION) return@forEachIndexed
            val url = article.audioUrl
            val playedAt = url?.let { u -> found.entries.firstOrNull { it.value.url == u }?.key }
            outcomes[page] = when {
                url == null -> Outcome.Read(Outcome.Why.NO_AUDIO)
                playedAt != null -> Outcome.PlaysWith(playedAt).also { passedOver += page }
                !on -> Outcome.Read(Outcome.Why.KIND_OFF)
                sourceOff(article) -> Outcome.Read(Outcome.Why.SOURCE_OFF)
                else -> {
                    val reading = try {
                        script(page)?.let { s -> ownReading(url, article.audioSeconds, s) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        null
                    }
                    if (reading == null) {
                        read += "page $page (its page wouldn't read)"
                        Outcome.Read(Outcome.Why.UNREADABLE)
                    } else {
                        found[page] = reading
                        notes += "page $page (${describe(reading)})"
                        Outcome.Plays(reading.seconds)
                    }
                }
            }
        }
        return passedOver
    }

    /**
     * An audio version's own recording on its own page: its heading said, then the recording. A
     * page that's only a heading hands over at its last line.
     */
    private fun ownReading(url: String, seconds: Int?, script: ListenScript): Reading? {
        if (script.lines.isEmpty()) return null
        val (first, lines) = bodyOf(script) ?: (script.lines.lastIndex to script.lines.takeLast(1))
        return Reading(url, seconds, own = true, bodyLine = first, starts = shares(lines))
    }

    private suspend fun sourceOff(article: ArticleEntity): Boolean =
        db.sources().publication(article.sourceId, PublicationEntity.keyOf(article))?.recordingsOff == true

    /**
     * Notes posts' episodes, in book order: each once, and not one a transcript already plays in
     * its place. A notes post is a minute or two of text about an episode of an hour or more, so
     * the notes are read in their place and the episode waits until the edition is over.
     */
    private suspend fun episodesAtTheEnd(contents: List<EditionContent>, found: Map<Int, Reading>, outcomes: MutableMap<Int, Outcome>, on: Boolean): List<EndEpisode> {
        val playing = found.entries.associate { (page, reading) -> reading.url to page }
        val atTheEnd = mutableMapOf<String, Int>()
        val ending = mutableListOf<EndEpisode>()
        contents.forEachIndexed { page, content ->
            val article = content.entry.articleId?.let { db.articles().byId(it) } ?: return@forEachIndexed
            if (article.episodeKind != EpisodeKind.NOTES) return@forEachIndexed
            val url = article.audioUrl
            outcomes[page] = when {
                url == null -> Outcome.Read(Outcome.Why.NO_AUDIO)
                // Its transcript plays it in its place, whatever the tick for notes: once.
                url in playing -> Outcome.PlaysWith(playing.getValue(url))
                !on -> Outcome.Read(Outcome.Why.KIND_OFF)
                sourceOff(article) -> Outcome.Read(Outcome.Why.SOURCE_OFF)
                // Another notes post plays it after the edition: once.
                url in atTheEnd -> Outcome.PlaysWith(atTheEnd.getValue(url), atTheEnd = true)
                else -> Outcome.AfterTheEdition
            }
            if (outcomes[page] != Outcome.AfterTheEdition) return@forEachIndexed
            atTheEnd[url!!] = page
            val seconds = article.audioSeconds
            val script = EndEpisode.script(content.entry.title, content.entry.sourceTitle, seconds)
            val marks = EndEpisode.marks(seconds)
            val bodyLine = script.lines.size - maxOf(marks.size, 1)
            val starts = if (seconds == null || marks.isEmpty()) listOf(0.0) else marks.map { it.toDouble() / seconds }
            val reading = Reading(url, seconds, own = true, bodyLine = bodyLine, starts = starts, episode = true, atTheEnd = true)
            ending += EndEpisode(page, content.entry.title, content.entry.sourceTitle, reading)
        }
        ending.firstOrNull()?.let { first ->
            val what = if (ending.size == 1) "an episode" else plural(ending.size, "episode")
            ending[0] = first.copy(reading = first.reading.copy(prelude = "After the edition, $what."))
        }
        return ending
    }

    private suspend fun readingOf(article: ArticleEntity, page: Int, script: suspend (page: Int) -> ListenScript?): Reading? {
        val pair = article.episodePair?.let { db.articles().byGuid(article.sourceId, it) }
        // As AudioLengths decides what to time: a paired article plays its pair's audio or none.
        val audio = when {
            article.episodePair != null -> pair?.takeIf { it.episodeKind == EpisodeKind.AUDIO_VERSION && it.audioUrl != null }
            article.audioUrl != null && article.audioSeconds != null -> article
            else -> null
        } ?: return null
        val lines = script(page)?.let(::bodyOf) ?: return null
        // An article's own audio is a reading of it only if it's about as long: otherwise
        // it's an episode the article is about, a song, a preview.
        if (audio === article && !AudioLength.isReading(article.audioSeconds!!, lines.second.sumOf { ReadingTime.words(it.spoken) })) return null
        return Reading(audio.audioUrl!!, audio.audioSeconds, own = audio === article, bodyLine = lines.first, starts = shares(lines.second))
    }

    /**
     * A transcript's episode, its own audio or else its notes post's, the first long enough not to
     * be a preview and short enough to be what was transcribed; else why neither.
     */
    private suspend fun episodeOf(article: ArticleEntity, page: Int, script: suspend (page: Int) -> ListenScript?): Pair<Reading?, Pair<Outcome, String>?> {
        val pair = article.episodePair?.let { db.articles().byGuid(article.sourceId, it) }?.takeIf { it.episodeKind == EpisodeKind.NOTES }
        val candidates = listOfNotNull(article, pair).filter { it.audioUrl != null }
        if (candidates.isEmpty()) return null to (Outcome.Read(Outcome.Why.NO_AUDIO) to "no audio")
        val lines = script(page)?.let(::bodyOf) ?: return null to (Outcome.Read(Outcome.Why.UNREADABLE) to "its page wouldn't read")
        val words = lines.second.sumOf { ReadingTime.words(it.spoken) }
        val why = candidates.map { audio ->
            val from = if (audio === article) "its own audio" else "its notes post's"
            // Without a length a preview can't be told from the episode.
            val seconds = audio.audioSeconds ?: return@map Outcome.Read(Outcome.Why.LENGTH_UNKNOWN) to "$from, length unknown"
            if (!AudioLength.isEpisodeOf(seconds, words)) {
                val outcome = if (AudioLength.isPreviewOf(seconds, words)) Outcome.Read(Outcome.Why.PREVIEW, seconds) else Outcome.Read(Outcome.Why.LENGTH_MISMATCH)
                return@map outcome to "$from, ${minutes(seconds)} against ${minutes(AudioLength.readSeconds(words))} read aloud"
            }
            return Reading(audio.audioUrl!!, seconds, own = audio === article, bodyLine = lines.first, starts = shares(lines.second), episode = true) to null
        }
        // Every one a preview: the longest named. Else a length unknown, which a fetch may yet find.
        val outcome = why.map { it.first }.let { all ->
            all.filter { it.why == Outcome.Why.PREVIEW }.takeIf { it.size == all.size }?.maxBy { it.seconds ?: 0 }
                ?: all.firstOrNull { it.why == Outcome.Why.LENGTH_UNKNOWN }
                ?: Outcome.Read(Outcome.Why.LENGTH_MISMATCH)
        }
        return null to (outcome to why.joinToString("; ") { it.second })
    }

    private fun describe(r: Reading): String = when {
        r.episode -> "its episode, ${if (r.own) "its own audio" else "its notes post's"}, ${minutes(r.seconds)}"
        r.own -> "its own audio, ${minutes(r.seconds)}"
        else -> "its audio version, ${minutes(r.seconds)}"
    }

    private fun minutes(seconds: Int?) = seconds?.let { "${(it + 30) / 60} min" } ?: "length unknown"

    /** The last line of the title, else of the heading: a source's name, say, comes before it. */
    private fun titleEnd(script: ListenScript): Int {
        val title = script.lines.indexOfLast { (script.blocks[it.block] as? ListenScript.Block.Text)?.kind == ListenScript.Kind.TITLE }
        return if (title >= 0) title else ((bodyOf(script)?.first ?: script.lines.size) - 1).coerceAtLeast(0)
    }

    /** The first line after the heading, and the lines from there. */
    private fun bodyOf(script: ListenScript): Pair<Int, List<ListenScript.Line>>? {
        val heading = setOf(ListenScript.Kind.KICKER, ListenScript.Kind.TITLE, ListenScript.Kind.BYLINE)
        val first = script.lines.indexOfFirst { (script.blocks[it.block] as? ListenScript.Block.Text)?.kind !in heading }
        return if (first < 0) null else first to script.lines.drop(first)
    }

    private fun shares(lines: List<ListenScript.Line>): List<Double> {
        val seconds = lines.map { ListenTime.seconds(it.spoken) }
        val total = seconds.sum().takeIf { it > 0 } ?: return lines.indices.map { it.toDouble() / lines.size }
        return seconds.runningFold(0.0) { acc, s -> acc + s }.dropLast(1).map { it / total }
    }
}

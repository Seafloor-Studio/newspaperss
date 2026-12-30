package com.app.newspaperss.listen

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.app.newspaperss.core.episodes.EpisodeKind
import com.app.newspaperss.core.listen.ListenScript
import com.app.newspaperss.core.listen.ListenScript.Block
import com.app.newspaperss.core.listen.ListenScript.Kind
import com.app.newspaperss.data.ArticleEntity
import com.app.newspaperss.data.EditionArticleEntity
import com.app.newspaperss.data.EditionContent
import com.app.newspaperss.data.PublicationEntity
import com.app.newspaperss.data.SourceEntity
import com.app.newspaperss.data.SourceKind
import com.app.newspaperss.settings.NotesEpisode
import com.app.newspaperss.settings.Recordings
import com.app.newspaperss.testutil.DbRule
import com.app.newspaperss.testutil.TestApp
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** Which articles of an edition play a recording in their place. */
@RunWith(AndroidJUnit4::class)
@Config(application = TestApp::class)
class ReadingsTest {
    @get:Rule val dbRule = DbRule()
    private val db = dbRule.db
    private val logged = mutableListOf<String>()
    private val readings = Readings(db, { Recordings() }, logged::add)

    /** A page with a title and a byline, then [words] words of body in sentences of ten. */
    private fun page(words: Int) = ListenScript(
        listOf(
            Block.Text(Kind.TITLE, listOf("A title")),
            Block.Text(Kind.BYLINE, listOf("By Someone")),
            Block.Text(Kind.PARAGRAPH, List(words / 10) { (1..10).joinToString(" ") { "word" } + "." }),
        ),
    )

    @Test
    fun anArticleWithAReadingOrAnOwnAudioAsLongAsItsTextPlaysIt() = runTest {
        val source = db.sources().insert(SourceEntity(url = "https://a.example/feed", title = "A"))
        suspend fun post(guid: String, kind: EpisodeKind, audio: String? = null, seconds: Int? = null, pair: String? = null) = db.articles().insertIgnoring(
            ArticleEntity(sourceId = source, guid = guid, url = "https://a.example/$guid", title = guid, episodeKind = kind, audioUrl = audio, audioSeconds = seconds, episodePair = pair),
        )
        // 1,600 words: ten minutes at Listen's 160 a minute.
        val ids = listOf(
            post("letter", EpisodeKind.ARTICLE, pair = "reading"),
            post("narrated", EpisodeKind.ARTICLE, audio = "https://cdn.example/narrated.mp3", seconds = 640),
            post("about-an-episode", EpisodeKind.ARTICLE, audio = "https://cdn.example/episode.mp3", seconds = 3_600),
            post("untimed", EpisodeKind.ARTICLE, audio = "https://cdn.example/untimed.mp3"),
            post("notes", EpisodeKind.NOTES, audio = "https://cdn.example/notes.mp3", seconds = 640),
            post("pair-gone", EpisodeKind.ARTICLE, audio = "https://cdn.example/own.mp3", seconds = 640, pair = "deleted"),
        )
        post("reading", EpisodeKind.AUDIO_VERSION, audio = "https://cdn.example/reading.mp3", seconds = 610, pair = "letter")
        val contents = ids.mapIndexed { i, id -> EditionContent(EditionArticleEntity(editionId = 3, articleId = id, position = i, title = "$i", sourceTitle = "A", minutes = 7.0), state = null) }

        readings.load(3, contents) { page(1_600) }

        assertEquals(Reading("https://cdn.example/reading.mp3", 610, own = false, bodyLine = 2, starts = readings.at(3, 0)!!.starts), readings.at(3, 0))
        assertEquals(Reading("https://cdn.example/narrated.mp3", 640, own = true, bodyLine = 2, starts = readings.at(3, 1)!!.starts), readings.at(3, 1))
        assertNull("an hour's episode isn't a reading of ten minutes' text", readings.at(3, 2))
        assertNull("without its length it can't be told from an episode", readings.at(3, 3))
        assertNull("notes play their episode at the end, not in place", readings.at(3, 4))
        assertNull("an article whose pair is gone has no recording, not its own audio instead", readings.at(3, 5))
        // A body of equal sentences: each a 160th of the way further.
        val starts = readings.at(3, 0)!!.starts
        assertEquals(160, starts.size)
        assertEquals(0.5, readings.at(3, 0)!!.shareAt(2 + 80), 0.001)

        // Another edition opened: only one is kept.
        readings.load(4, emptyList()) { null }
        assertNull(readings.at(3, 0))
    }

    @Test
    fun aTranscriptPlaysItsEpisodeWhenItsLengthFitsAndOnlyOnce() = runTest {
        val source = db.sources().insert(SourceEntity(url = "https://a.example/feed", title = "A"))
        suspend fun post(guid: String, kind: EpisodeKind, audio: String? = null, seconds: Int? = null, pair: String? = null) = db.articles().insertIgnoring(
            ArticleEntity(sourceId = source, guid = guid, url = "https://a.example/$guid", title = guid, episodeKind = kind, audioUrl = audio, audioSeconds = seconds, episodePair = pair),
        )
        val ids = listOf(
            post("narrated", EpisodeKind.ARTICLE, audio = "https://cdn.example/narrated.mp3", seconds = 640),
            post("transcript", EpisodeKind.TRANSCRIPT, audio = "https://cdn.example/episode.mp3", seconds = 5_220),
            post("paired-transcript", EpisodeKind.TRANSCRIPT, pair = "notes"),
            post("silent-transcript", EpisodeKind.TRANSCRIPT),
            post("preview-transcript", EpisodeKind.TRANSCRIPT, audio = "https://cdn.example/preview.mp3", seconds = 300),
            post("untimed-transcript", EpisodeKind.TRANSCRIPT, audio = "https://cdn.example/untimed.mp3"),
            post("again-transcript", EpisodeKind.TRANSCRIPT, pair = "notes"),
            post("trailer-transcript", EpisodeKind.TRANSCRIPT, audio = "https://cdn.example/trailer.mp3", seconds = 120, pair = "full-notes"),
            post("long-transcript", EpisodeKind.TRANSCRIPT, audio = "https://cdn.example/long.mp3", seconds = 30_000),
        )
        post("notes", EpisodeKind.NOTES, audio = "https://cdn.example/notes.mp3", seconds = 6_000, pair = "paired-transcript")
        post("full-notes", EpisodeKind.NOTES, audio = "https://cdn.example/full.mp3", seconds = 5_400, pair = "trailer-transcript")
        val contents = ids.mapIndexed { i, id -> EditionContent(EditionArticleEntity(editionId = 3, articleId = id, position = i, title = "$i", sourceTitle = "A", minutes = 7.0), state = null) }

        // The article 1,600 words, ten minutes read aloud; each transcript 15,840, 99 minutes.
        readings.load(3, contents) { page(if (it == 0) 1_600 else 15_840) }

        assertEquals(Reading("https://cdn.example/episode.mp3", 5_220, own = true, bodyLine = 2, starts = readings.at(3, 1)!!.starts, episode = true), readings.at(3, 1))
        assertEquals(Reading("https://cdn.example/notes.mp3", 6_000, own = false, bodyLine = 2, starts = readings.at(3, 2)!!.starts, episode = true), readings.at(3, 2))
        assertEquals(1_584, readings.at(3, 1)!!.starts.size)
        assertNull("no audio", readings.at(3, 3))
        assertNull("five minutes is a preview of 99 minutes' talk", readings.at(3, 4))
        assertNull("without a length a preview can't be ruled out", readings.at(3, 5))
        assertNull("the notes post's episode already plays on page 2", readings.at(3, 6))
        assertEquals("its own audio is a trailer: its notes post's episode instead", "https://cdn.example/full.mp3", readings.at(3, 7)?.url)
        assertEquals(
            "Readings: edition 3, recorded readings: page 0 (its own audio, 11 min), page 1 (its episode, its own audio, 87 min), " +
                "page 2 (its episode, its notes post's, 100 min), page 7 (its episode, its notes post's, 90 min); read by the voice instead: " +
                "page 3 (transcript: no audio), page 4 (transcript: its own audio, 5 min against 99 min read aloud), " +
                "page 5 (transcript: its own audio, length unknown), page 6 (its recording plays on page 2), " +
                "page 8 (transcript: its own audio, 500 min against 99 min read aloud); episodes at the end: none",
            logged.single(),
        )
        // What each page's banner says comes from the same decisions.
        assertEquals(
            mapOf(
                0 to Outcome.Plays(640),
                1 to Outcome.Plays(5_220),
                2 to Outcome.Plays(6_000),
                3 to Outcome.Read(Outcome.Why.NO_AUDIO),
                4 to Outcome.Read(Outcome.Why.PREVIEW, 300),
                5 to Outcome.Read(Outcome.Why.LENGTH_UNKNOWN),
                6 to Outcome.PlaysWith(2),
                7 to Outcome.Plays(5_400),
                8 to Outcome.Read(Outcome.Why.LENGTH_MISMATCH),
            ),
            readings.outcomes(3),
        )

        readings.load(4, emptyList()) { null }
        assertEquals("Readings: edition 4, recorded readings: none; episodes at the end: none", logged.last())
    }

    @Test
    fun aPageThatWontReadLeavesTheOthersTheirRecordings() = runTest {
        val source = db.sources().insert(SourceEntity(url = "https://a.example/feed", title = "A"))
        val ids = listOf("transcript", "narrated", "unreadable").map { guid ->
            db.articles().insertIgnoring(
                ArticleEntity(
                    sourceId = source, guid = guid, url = "https://a.example/$guid", title = guid,
                    episodeKind = if (guid == "transcript") EpisodeKind.TRANSCRIPT else EpisodeKind.ARTICLE,
                    audioUrl = "https://cdn.example/$guid.mp3", audioSeconds = 640,
                ),
            )
        }
        val contents = ids.mapIndexed { i, id -> EditionContent(EditionArticleEntity(editionId = 3, articleId = id, position = i, title = "$i", sourceTitle = "A", minutes = 7.0), state = null) }

        readings.load(3, contents) { if (it != 1) error("unreadable") else page(1_600) }

        assertNull(readings.at(3, 0))
        assertEquals("https://cdn.example/narrated.mp3", readings.at(3, 1)?.url)
        assertNull(readings.at(3, 2))
        assertEquals(
            "Readings: edition 3, recorded readings: page 1 (its own audio, 11 min); read by the voice instead: page 0 (its page wouldn't read), page 2 (its page wouldn't read); episodes at the end: none",
            logged.single(),
        )
    }

    /**
     * A page nested deeper than the parser's stack, or too large to hold, is an Error rather than
     * an Exception: it too costs only its own recording, and the edition's are still found.
     */
    @Test
    fun aPageTooDeepOrTooLargeToReadLeavesTheOthersTheirRecordings() = runTest {
        val source = db.sources().insert(SourceEntity(url = "https://a.example/feed", title = "A"))
        suspend fun post(guid: String, kind: EpisodeKind, seconds: Int? = 640) = db.articles().insertIgnoring(
            ArticleEntity(sourceId = source, guid = guid, url = "https://a.example/$guid", title = guid, episodeKind = kind, audioUrl = "https://cdn.example/$guid.mp3", audioSeconds = seconds),
        )
        val ids = listOf(post("deep", EpisodeKind.TRANSCRIPT), post("narrated", EpisodeKind.ARTICLE), post("large", EpisodeKind.AUDIO_VERSION), post("notes", EpisodeKind.NOTES))
        val contents = ids.mapIndexed { i, id -> EditionContent(EditionArticleEntity(editionId = 3, articleId = id, position = i, title = "$i", sourceTitle = "A", minutes = 7.0), state = null) }

        readings.load(3, contents) {
            when (it) {
                0 -> throw StackOverflowError()
                1 -> page(1_600)
                else -> throw OutOfMemoryError()
            }
        }

        assertEquals(setOf(1), readings.leftToRecordings(3)?.keys)
        assertTrue(logged.single(), logged.single().contains("read by the voice instead: page 0 (its page wouldn't read), page 2 (its page wouldn't read)"))
        assertEquals(Outcome.Read(Outcome.Why.UNREADABLE), readings.outcomes(3)?.get(2))
        assertEquals("its notes are still followed by their episode", listOf(3), readings.ending(3).map { it.notesPage })
    }

    /** A source, or one tt-rss feed, whose recordings are off is read by the voice; the rest play as before. */
    @Test
    fun aSourceWithItsRecordingsOffIsReadByTheVoice() = runTest {
        val off = db.sources().insert(SourceEntity(url = "https://off.example/feed", title = "Off"))
        val on = db.sources().insert(SourceEntity(url = "https://on.example/feed", title = "On"))
        val account = db.sources().insert(SourceEntity(kind = SourceKind.TTRSS, url = "https://rss.example/", title = "tt-rss"))
        db.sources().savePublication(PublicationEntity(off, PublicationEntity.OWN, recordingsOff = true))
        db.sources().savePublication(PublicationEntity(account, "7", recordingsOff = true))
        suspend fun post(source: Long, guid: String, kind: EpisodeKind = EpisodeKind.ARTICLE, seconds: Int? = 640, origin: String? = null) = db.articles().insertIgnoring(
            ArticleEntity(sourceId = source, guid = guid, url = "https://a.example/$guid", title = guid, episodeKind = kind, audioUrl = seconds?.let { "https://cdn.example/$guid.mp3" }, audioSeconds = seconds, originId = origin),
        )
        val ids = listOf(
            post(off, "off-narrated"),
            post(off, "off-transcript", EpisodeKind.TRANSCRIPT, seconds = 5_220),
            post(on, "on-narrated"),
            post(account, "feed-off", origin = "7"),
            post(account, "feed-on", origin = "8"),
            // Nothing to play, so nothing switched off: the log counts only recordings the switch kept out.
            post(off, "off-plain", seconds = null),
            // Its episode doesn't play after the edition either.
            post(off, "off-notes", EpisodeKind.NOTES, seconds = 2_280),
        )
        val contents = ids.mapIndexed { i, id -> EditionContent(EditionArticleEntity(editionId = 3, articleId = id, position = i, title = "$i", sourceTitle = "A", minutes = 7.0), state = null) }

        readings.load(3, contents) { page(if (it == 1) 15_840 else 1_600) }

        assertNull(readings.at(3, 0))
        assertNull("its episode too", readings.at(3, 1))
        assertEquals("https://cdn.example/on-narrated.mp3", readings.at(3, 2)?.url)
        assertNull("one tt-rss feed switched off", readings.at(3, 3))
        assertEquals("the account's other feeds still play", "https://cdn.example/feed-on.mp3", readings.at(3, 4)?.url)
        assertEquals(
            "Readings: edition 3, recorded readings: page 2 (its own audio, 11 min), page 4 (its own audio, 11 min); read by the voice instead: " +
                "page 0 (its source's recordings are switched off), page 1 (its source's recordings are switched off), page 3 (its source's recordings are switched off); episodes at the end: none",
            logged.single(),
        )
        assertEquals(emptyList<EndEpisode>(), readings.ending(3))
        val sourceOff = Outcome.Read(Outcome.Why.SOURCE_OFF)
        assertEquals(mapOf(0 to sourceOff, 1 to sourceOff, 2 to Outcome.Plays(640), 3 to sourceOff, 4 to Outcome.Plays(640), 6 to sourceOff), readings.outcomes(3))
    }

    /**
     * Notes posts' episodes play after the closing page, in book order: each once, none a
     * transcript already plays in its place, none without audio, none when switched off.
     */
    @Test
    fun notesPostsEpisodesPlayAfterTheClosingPageEachOnce() = runTest {
        var choices = Recordings()
        val readings = Readings(db, { choices }, logged::add)
        val source = db.sources().insert(SourceEntity(url = "https://a.example/feed", title = "A"))
        suspend fun post(guid: String, kind: EpisodeKind, audio: String? = null, seconds: Int? = null, pair: String? = null) = db.articles().insertIgnoring(
            ArticleEntity(sourceId = source, guid = guid, url = "https://a.example/$guid", title = guid, episodeKind = kind, audioUrl = audio, audioSeconds = seconds, episodePair = pair),
        )
        val ids = listOf(
            post("first-notes", EpisodeKind.NOTES, audio = "https://cdn.example/1.mp3", seconds = 2_280),
            post("transcript", EpisodeKind.TRANSCRIPT, pair = "transcribed-notes"),
            post("transcribed-notes", EpisodeKind.NOTES, audio = "https://cdn.example/2.mp3", seconds = 5_940, pair = "transcript"),
            post("silent-notes", EpisodeKind.NOTES),
            post("untimed-notes", EpisodeKind.NOTES, audio = "https://cdn.example/3.mp3"),
            post("again-notes", EpisodeKind.NOTES, audio = "https://cdn.example/1.mp3", seconds = 2_280),
        )
        val contents = ids.mapIndexed { i, id -> EditionContent(EditionArticleEntity(editionId = 3, articleId = id, position = i, title = "Title $i", sourceTitle = "A", minutes = 2.0), state = null) }
        // The transcript 15,840 words: 99 minutes, its episode's length.
        // A notes post: its show, a title of two sentences, its notes.
        val notesPage = { p: Int -> ListenScript(listOf(Block.Text(Kind.KICKER, listOf("Show $p")), Block.Text(Kind.TITLE, listOf("Notes $p.", "Part two.")), Block.Text(Kind.PARAGRAPH, listOf("Show notes.")))) }
        val load: suspend () -> Unit = { readings.load(3, contents) { if (it == 0 || it == 4) notesPage(it) else page(if (it == 1) 15_840 else 100) } }

        load()
        assertEquals("https://cdn.example/2.mp3", readings.at(3, 1)?.url)
        val ending = readings.ending(3)
        assertEquals(listOf(0, 4), ending.map { it.notesPage })
        assertEquals(listOf("https://cdn.example/1.mp3", "https://cdn.example/3.mp3"), ending.map { it.reading.url })
        // Their pages follow the closing page, which is page 6.
        assertNull(readings.at(3, 6))
        assertEquals(ending[0].reading, readings.at(3, 7))
        assertEquals(ending[1].reading, readings.at(3, 8))
        assertNull(readings.at(3, 9))
        // Its page: the source and the title, then a mark every 30 seconds, which the episode plays over.
        val lines = ending[0].script.lines.map { it.spoken }
        assertEquals(listOf("A", "Title 0", "0:00", "0:30", "1:00"), lines.take(5))
        assertEquals("37:30", lines.last())
        assertEquals(2 + 76, lines.size)
        assertEquals(2, ending[0].reading.bodyLine)
        assertEquals(0.5, ending[0].reading.shareAt(2 + 38), 0.001)
        assertTrue(ending[0].reading.episode && ending[0].reading.atTheEnd)
        // The first says that episodes follow the edition; the closing page, from the book, doesn't.
        assertEquals(listOf("After the edition, 2 episodes.", null), ending.map { it.reading.prelude })
        // Each notes post whose episode plays then says so after its title, out loud: not the
        // notes post whose episode its transcript already plays, nor one with no audio.
        // After the title's last line, not the show's name before it.
        assertEquals(listOf(0, 4), (0..5).filter { readings.preludeAt(3, it) == Readings.Prelude(Readings.NOTES_PRELUDE, afterLine = 2) })
        assertNull("another edition", readings.preludeAt(4, 0))
        // What's said around the recordings, for the natural voice to make ahead: the transcript's
        // heading is its page's (here the made-up page's first two lines), the ending's their own.
        // A notes post's heading is said apart from its page, before the prelude, so it's made too.
        val around = readings.spokenAround(3) { p -> if (p >= 7) ending[p - 7].script else if (p == 0 || p == 4) notesPage(p) else page(100) }
        assertTrue(around.toString(), around.containsAll(listOf("After the edition, 2 episodes.", "A", "Title 0", "Now the episode itself, 38 minutes.", "Title 4", "Now the episode itself.", "Show 0", "Notes 0.", "Part two.", "Notes 4.", Readings.NOTES_PRELUDE)))
        assertTrue("what's said when one of those episodes won't play", Readings.WONT_PLAY in around)
        assertTrue("only a notes post's title, not its notes", "Show notes." !in around)
        assertTrue("the episode's marks are the recording's, not said", "0:00" !in around)
        // Kokoro speaks English: a heading in another language is left to the phone's voice.
        val french = readings.spokenAround(3) { p -> if (p >= 7) ending[p - 7].script.copy(language = "fr") else page(100) }
        assertTrue("Title 0" !in french && "Now the episode itself, 38 minutes." in french)
        // Without a length, one line.
        assertEquals(listOf("A", "Title 4", "The episode."), ending[1].script.lines.map { it.spoken })
        assertEquals(2, ending[1].reading.bodyLine)
        // Past the hour, marks say the hours.
        assertEquals("1:00:30", EndEpisode.script("T", null, 3_660).lines.last().spoken)
        assertEquals(
            "Readings: edition 3, recorded readings: page 1 (its episode, its notes post's, 99 min); episodes at the end: page 0's, 38 min, page 4's, length unknown",
            logged.last(),
        )
        assertEquals(
            mapOf(
                0 to Outcome.AfterTheEdition,
                1 to Outcome.Plays(5_940),
                2 to Outcome.PlaysWith(1),
                3 to Outcome.Read(Outcome.Why.NO_AUDIO),
                4 to Outcome.AfterTheEdition,
                5 to Outcome.PlaysWith(0, atTheEnd = true),
            ),
            readings.outcomes(3),
        )

        choices = Recordings(notes = NotesEpisode.OFF)
        load()
        assertEquals(emptyList<EndEpisode>(), readings.ending(3))
        assertNull(readings.at(3, 7))
        assertNull("notes read by the voice", readings.at(3, 0))
        assertTrue(logged.last(), logged.last().endsWith("; episodes at the end: switched off"))
        val kindOff = Outcome.Read(Outcome.Why.KIND_OFF)
        // Not the one whose transcript plays its episode in its place: a tick wouldn't change that.
        assertEquals(listOf(kindOff, Outcome.PlaysWith(1), Outcome.Read(Outcome.Why.NO_AUDIO), kindOff, kindOff), listOf(0, 2, 3, 4, 5).map { readings.outcomes(3)!![it] })
        assertNull("an edition not opened: nothing known, not nothing to say", readings.outcomes(4))

    }

    /**
     * An audio version is passed over when its post plays it; with its post not in the edition it
     * plays on its own page, after its heading; with narrated articles off, or none, the voice reads it.
     */
    @Test
    fun anAudioVersionPlaysWithItsPostOrOnItsOwnPage() = runTest {
        var choices = Recordings()
        val readings = Readings(db, { choices }, logged::add)
        val source = db.sources().insert(SourceEntity(url = "https://a.example/feed", title = "A"))
        suspend fun post(guid: String, kind: EpisodeKind, audio: String? = null, seconds: Int? = null, pair: String? = null) = db.articles().insertIgnoring(
            ArticleEntity(sourceId = source, guid = guid, url = "https://a.example/$guid", title = guid, episodeKind = kind, audioUrl = audio, audioSeconds = seconds, episodePair = pair),
        )
        val ids = listOf(
            post("narrated-version", EpisodeKind.AUDIO_VERSION, audio = "https://cdn.example/1.mp3", seconds = 640, pair = "essay"),
            post("essay", EpisodeKind.ARTICLE, pair = "narrated-version"),
            post("lone-version", EpisodeKind.AUDIO_VERSION, audio = "https://cdn.example/2.mp3", seconds = 720, pair = "not-here"),
            post("silent-version", EpisodeKind.AUDIO_VERSION),
        )
        val contents = ids.mapIndexed { i, id -> EditionContent(EditionArticleEntity(editionId = 3, articleId = id, position = i, title = "$i", sourceTitle = "A", minutes = 7.0), state = null) }
        val load: suspend () -> Unit = { readings.load(3, contents) { page(1_600) } }

        load()
        assertEquals("https://cdn.example/1.mp3", readings.at(3, 1)?.url)
        assertEquals(setOf(0), readings.passedOver(3))
        assertEquals("heard with the post that played it", listOf(0), readings.passedOverWith(3, 1))
        assertEquals(emptyList<Int>(), readings.passedOverWith(3, 2))
        assertTrue(logged.last(), logged.last().contains("; passed over: page 0 (its recording plays on page 1)"))
        val lone = readings.at(3, 2)!!
        assertEquals("on its own page, after its heading", Reading("https://cdn.example/2.mp3", 720, own = true, bodyLine = 2, starts = lone.starts), lone)
        assertEquals(
            mapOf(0 to Outcome.PlaysWith(1), 1 to Outcome.Plays(640), 2 to Outcome.Plays(720), 3 to Outcome.Read(Outcome.Why.NO_AUDIO)),
            readings.outcomes(3),
        )

        choices = Recordings(readings = false)
        load()
        assertEquals("none passed over: the voice reads them all", emptySet<Int>(), readings.passedOver(3))
        assertNull(readings.at(3, 2))
        assertEquals(Outcome.Read(Outcome.Why.KIND_OFF), readings.outcomes(3)!![2])
    }

    @Test
    fun theKindsSwitchedOffInSettingsAreReadByTheVoiceFromTheNextEditionOpened() = runTest {
        var choices = Recordings(readings = false)
        val readings = Readings(db, { choices }, logged::add)
        val source = db.sources().insert(SourceEntity(url = "https://a.example/feed", title = "A"))
        val ids = listOf("narrated" to EpisodeKind.ARTICLE, "transcript" to EpisodeKind.TRANSCRIPT).map { (guid, kind) ->
            db.articles().insertIgnoring(
                ArticleEntity(sourceId = source, guid = guid, url = "https://a.example/$guid", title = guid, episodeKind = kind, audioUrl = "https://cdn.example/$guid.mp3", audioSeconds = 640),
            )
        }
        val contents = ids.mapIndexed { i, id -> EditionContent(EditionArticleEntity(editionId = 3, articleId = id, position = i, title = "$i", sourceTitle = "A", minutes = 7.0), state = null) }
        val load: suspend () -> Unit = { readings.load(3, contents) { page(1_600) } }

        load()
        assertNull("readings are off", readings.at(3, 0))
        assertEquals("https://cdn.example/transcript.mp3", readings.at(3, 1)?.url)
        assertEquals("Readings: edition 3, recorded readings: page 1 (its episode, its own audio, 11 min) (readings are switched off); episodes at the end: none", logged.last())

        // A change waits for the edition to be opened again.
        choices = Recordings(episodes = false)
        assertEquals("https://cdn.example/transcript.mp3", readings.at(3, 1)?.url)
        load()
        assertEquals("https://cdn.example/narrated.mp3", readings.at(3, 0)?.url)
        assertNull("episodes are off", readings.at(3, 1))
        assertEquals("Readings: edition 3, recorded readings: page 0 (its own audio, 11 min); read by the voice instead: page 1 (transcript: episodes are switched off); episodes at the end: none", logged.last())
        assertEquals(mapOf(0 to Outcome.Plays(640), 1 to Outcome.Read(Outcome.Why.KIND_OFF)), readings.outcomes(3))

        // None ticked: the voice reads every post.
        choices = Recordings.NONE
        load()
        assertNull(readings.at(3, 0))
        assertNull(readings.at(3, 1))
    }
}

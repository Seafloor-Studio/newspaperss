package com.app.newspaperss.listen

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import androidx.test.core.app.ApplicationProvider
import com.app.newspaperss.testutil.TestDataStores
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.app.newspaperss.core.episodes.EpisodeKind
import com.app.newspaperss.core.epub.EditionArticle
import com.app.newspaperss.core.plural
import com.app.newspaperss.data.ArticleEntity
import com.app.newspaperss.data.EditionArticleEntity
import com.app.newspaperss.data.EditionEntity
import com.app.newspaperss.data.EditionRepository
import com.app.newspaperss.data.EditionStatus
import com.app.newspaperss.data.SourceEntity
import com.app.newspaperss.settings.ListenVoice
import com.app.newspaperss.settings.PodcastVoice
import com.app.newspaperss.settings.Recordings
import com.app.newspaperss.settings.SettingsStore
import com.app.newspaperss.testutil.DbRule
import com.app.newspaperss.testutil.FakeSpeaker
import com.app.newspaperss.testutil.TestApp
import com.app.newspaperss.testutil.idleUntil
import com.app.newspaperss.testutil.kokoroInstall
import com.app.newspaperss.testutil.writeEpub
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowActivityManager
import org.robolectric.annotation.Config
import java.io.File

/** Making podcasts from real editions' books, with a stand-in for Kokoro and the encoder. */
@RunWith(AndroidJUnit4::class)
@Config(application = TestApp::class)
class PodcastMakerTest {
    @get:Rule val tmp = TemporaryFolder()
    @get:Rule val stores = TestDataStores()
    @get:Rule val dbRule = DbRule()
    private val db = dbRule.db
    private val app = ApplicationProvider.getApplicationContext<TestApp>()

    private val settings by lazy { SettingsStore(stores.preferences("s")) }
    private val editionsDir by lazy { tmp.newFolder("editions") }
    private val editions by lazy { EditionRepository(db, editionsDir) }
    private val store by lazy { PodcastStore(tmp.newFolder("podcasts")) }
    private val install by lazy { kokoroInstall(tmp.newFolder("kokoro")) }

    /** Everything said, in order, and in which voice. */
    private val said: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())
    private val voices: MutableList<PodcastVoice> = java.util.Collections.synchronizedList(mutableListOf())
    private val released = java.util.concurrent.atomic.AtomicInteger()
    /** Called after each line is said, to stop or change things part way. */
    private var afterLine: (String) -> Unit = {}

    /** A Kokoro making ten samples a character, at 1000 a second. */
    private val engine = { voice: PodcastVoice, threads: Int ->
        voices += voice
        threadsUsed += threads
        // Atomic: two engines loaded at once on two threads, each could keep the other's count from showing.
        mostLoaded.accumulateAndGet(loaded.incrementAndGet(), ::maxOf)
        object : PodcastEngine {
            override fun speak(text: String): Speech {
                if (slow) Thread.sleep(5)
                // Each line takes [paceNow] times as long to make as to hear.
                clock += (text.length * 10.0 / RATE * paceNow * 1e9).toLong()
                said += text
                afterLine(text)
                return Speech(FloatArray(if (text == silentFor) 0 else text.length * 10), RATE)
            }
            override fun release() {
                released.incrementAndGet()
                loaded.decrementAndGet()
            }
        }
    }
    private val loaded = java.util.concurrent.atomic.AtomicInteger()
    private val mostLoaded = java.util.concurrent.atomic.AtomicInteger()
    private var slow = false
    private var diskFull = false
    private var clock = 0L
    private var paceNow = 1.5
    private var silentFor: String? = null
    /** The first line said into a piece the encoder will fail to finish. */
    private var encoderBrokenOn: String? = null
    /** A line whose audio the encoder is lost on, as Android takes it back. */
    private var encoderLostOn: String? = null
    /** The line said as the encoder for a piece is opened, which Android refuses. */
    private var encoderRefusedOn: String? = null
    /** Lost as a piece is closed to be kept: the whole piece goes with it. */
    private var encoderLostOnClose = false

    /** Writes the samples' count, so a page's file says how much went into it. */
    private val encoder = AudioEncoder { file, rate ->
        assertEquals(RATE, rate)
        if (encoderRefusedOn != null && said.lastOrNull() == encoderRefusedOn) throw EncoderLost("transient", IllegalStateException())
        val broken = encoderBrokenOn != null && said.lastOrNull() == encoderBrokenOn
        val hold = holdClose
        object : AudioSink {
            var count = 0
            override fun write(samples: FloatArray) {
                if (encoderLostOn != null && said.lastOrNull() == encoderLostOn) throw EncoderLost("reclaimed", IllegalStateException())
                count += samples.size
            }
            override fun close() {
                hold?.await(10, java.util.concurrent.TimeUnit.SECONDS)
                onClose()
                if (encoderLostOnClose) throw EncoderLost("reclaimed", IllegalStateException())
                if (diskFull) throw java.io.IOException("No space left on device")
                // As MediaMuxer does, given nothing to put in the file.
                check(count > 0 && !broken) { "Failed to stop the muxer" }
                file.writeText(count.toString())
            }
        }
    }

    /** Held by pieces opened while it's set, which can't be closed until it's let go. */
    private var holdClose: java.util.concurrent.CountDownLatch? = null
    private var keepOnStopMs = 5_000L
    /** Called as each piece's file is closed, which can be slow. */
    private var onClose: () -> Unit = {}
    private var started = 0
    private var pieceSeconds = PodcastMaker.PIECE_SECONDS
    private var pieceWorkSeconds = PodcastMaker.PIECE_WORK_SECONDS
    private var exit: LastExit? = null
    private val threadsUsed = mutableListOf<Int>()
    private var threadsFor: (Long) -> Int = { KOKORO_THREADS }
    private val log by lazy { PodcastLog(tmp.newFolder("logs")) }
    private val maker by lazy {
        PodcastMaker(
            editions, store, install, settings, engine, encoder, pieceSeconds, pieceWorkSeconds, lastExit = { exit }, threads = { threadsFor(it) }, now = { clock }, log = log,
            // With what Listen would say around the edition's own recordings, found as the app finds it.
            spokenAround = { id -> around + Readings(db, { recordings }).let { own -> ListenBook.open(editions, id, own)?.use { book -> own.spokenAround(id) { book.script(it) } }.orEmpty() } },
            leftToRecordings = { id ->
                if (!recordingsLookedFor) emptyMap() else Readings(db, { if (recordingsUnreadable) throw java.io.IOException("settings unreadable") else recordings }).leftToRecordings(editions, id)
            },
            voiceInstead = choices::voiceInstead,
            keepOnStopMs = keepOnStopMs,
        )
    }
    private var around: List<String> = emptyList()
    /** Settings › Listening's Recordings, as the maker and Listen read them. */
    private var recordings = Recordings()
    /** False: no page is left to a recording, as audio was made before recordings were looked for. */
    private var recordingsLookedFor = true
    /** Settings can't be read as the maker looks for the recordings, so it can't tell which pages play one. */
    private var recordingsUnreadable = false
    private val choices = object : ReadingChoices {
        val instead = mutableSetOf<Pair<Long, Int>>()
        override fun voiceInstead(editionId: Long, page: Int) = (editionId to page) in instead
        override fun setVoiceInstead(editionId: Long, page: Int, instead: Boolean) {
            if (instead) this.instead += editionId to page else this.instead -= editionId to page
        }
    }
    private var battery: String? = null
    private val podcasts by lazy { Podcasts(store, settings, install, log, battery = { battery }, voiceInstead = choices::voiceInstead, takeMade = { maker.takeMadeNow() }) { started++ } }

    private val knots = EditionArticle(
        title = "Counting Knots", sourceTitle = "Quanta", url = "https://example.com/knots",
        bodyHtml = "<p>Nobody knew. Then a teacher counted.</p><p>It took a week.</p>", minutes = 2.0,
    )
    private val french = EditionArticle(
        title = "Le Tour", sourceTitle = "Le Monde", url = "https://example.com/tour",
        bodyHtml = "<p>Le peloton est parti.</p>", minutes = 1.0, language = "fr",
    )
    private val lagos = EditionArticle(
        title = "Lagos Drivers", sourceTitle = "Rest of World", url = "https://example.com/lagos",
        bodyHtml = "<p>The drivers met.</p>", minutes = 1.0,
    )

    private val trains = EditionArticle(
        title = "Night Trains", sourceTitle = "Rail Talk", url = "https://example.com/trains",
        bodyHtml = "<p>The sleeper is back.</p>", minutes = 1.0,
    )

    private fun edition(title: String, vararg articles: EditionArticle): Long = editionOf(title, *articles.map { it to null }.toTypedArray())

    /** An edition of [articles], each with the post it came from, if Listen is to know of one. */
    private fun editionOf(title: String, vararg articles: Pair<EditionArticle, Long?>): Long = runBlocking {
        val file = "${title.hashCode()}.epub"
        File(editionsDir, file).writeEpub(articles.map { it.first }, title = title)
        val id = db.editions().insert(EditionEntity(title = title, status = EditionStatus.DELIVERED, fileName = file, articleCount = articles.size, minutes = articles.sumOf { it.first.minutes }))
        db.editions().insertArticles(articles.mapIndexed { i, (a, post) -> EditionArticleEntity(editionId = id, articleId = post, position = i, title = a.title, sourceTitle = a.sourceTitle, minutes = a.minutes) })
        id
    }

    private val show by lazy { runBlocking { db.sources().insert(SourceEntity(url = "https://example.com/feed", title = "The Example Show")) } }

    /** [article]'s post, of [kind], with a minute's audio unless [audio] says otherwise. */
    private fun post(article: EditionArticle, kind: EpisodeKind, guid: String, audio: Boolean = true, pair: String? = null): Pair<EditionArticle, Long> = runBlocking {
        article to db.articles().insertIgnoring(
            ArticleEntity(
                sourceId = show, guid = guid, url = article.url, title = article.title, episodeKind = kind,
                audioUrl = "https://cdn.example/$guid.mp3".takeIf { audio }, audioSeconds = 60.takeIf { audio }, episodePair = pair,
            ),
        )
    }

    /** Sixteen sentences of ten words: a minute read aloud, so a minute's audio is its episode, or a reading of it. */
    private fun minuteOf(word: String) = "<p>" + (1..16).joinToString(" ") { "$word $it ${List(8) { "word" }.joinToString(" ")}." } + "</p>"

    private val transcript = EditionArticle(title = "Transcript: the ferry planner", sourceTitle = "The Example Show", url = "https://example.com/t", bodyHtml = minuteOf("Talk"), minutes = 1.0)
    /** The transcript's post: a minute's episode for a minute's talk, so Listen plays it in the page's place. */
    private val talk by lazy { post(transcript, EpisodeKind.TRANSCRIPT, "t") }
    private val narrated = EditionArticle(title = "October 15", sourceTitle = "The Example Letter", url = "https://example.com/n", bodyHtml = minuteOf("Essay"), minutes = 1.0)

    private fun linesOf(id: Long, page: Int): List<String> = runBlocking { ListenBook.open(editions, id)!!.use { it.script(page)!!.lines.map { line -> line.spoken } } }

    /** [page]'s lines before its body: the source and the title. */
    private fun headingOf(id: Long, page: Int) = linesOf(id, page).takeWhile { !it.startsWith("Talk ") && !it.startsWith("Essay ") }

    /** A stand-in for a Media3 player of made audio: what it was asked to play, which the test then ends. */
    private class MadeAudio : PodcastAudio {
        override var listener: PodcastAudio.Listener? = null
        val played = mutableListOf<String>()
        override fun play(files: List<File>, index: Int, fromMs: Long, speed: Float) { played += files[index].name }
        override fun stop() {}
        override fun release() {}
    }

    /** A stand-in for the player that streams a recording. */
    private class Streamed : ReadingAudio {
        override var listener: ReadingAudio.Listener? = null
        val played = mutableListOf<String>()
        override fun play(url: String, fromMs: Long, speed: Float) { played += url }
        override fun stop() {}
        override fun release() {}
    }

    /**
     * Listen as the app wires it: the player, over the speaker that plays a page's recording, over
     * the clips, over the natural voice's pages, over the phone's voice.
     */
    private inner class Listen(val id: Long) {
        val phone = FakeSpeaker()
        val pages = MadeAudio()
        val clips = MadeAudio()
        val recording = Streamed()
        private val readings = Readings(db, { recordings })
        val natural = PodcastSpeaker(phone, store, pages, voiceInstead = choices::voiceInstead) { true }
        val speaker = ReadingSpeaker(ClipSpeaker(natural, clips) { e, text -> store.clip(e, text) }, recording, readings::at, choices)
        val player = ListenPlayer(
            speaker, StoredListenProgress(app),
            open = { id ->
                ListenBook.open(editions, id, readings).also { book ->
                    podcasts.settleRecordings(id, book!!.pages.count { !it.episode }, readings.leftToRecordings(id)?.keys)
                }
            },
            CoroutineScope(SupervisorJob() + Dispatchers.Main),
        )

        init {
            speaker.restart = { line -> player.seek(ListenPosition(line.page, line.line)) }
        }

        fun start(page: Int = 0) {
            player.start(id, ListenPosition(page, 0))
            idleUntil { player.state.value.script != null && player.state.value.at.page == page && player.state.value.playing }
        }

        /**
         * The reader's "Have the voice read it instead", as the app does it: the voice at once,
         * and the page's audio asked for from a coroutine started on the thread of the tap.
         * [wait]: until that's done.
         */
        fun voiceInstead(wait: Boolean = true) {
            val at = player.state.value.at
            speaker.setVoiceInstead(id, at.page, true, at.line)
            player.seek(at)
            val asking = CoroutineScope(Dispatchers.Unconfined).launch { podcasts.voiceChosen(id, at.page) }
            if (wait) runBlocking { asking.join() }
        }

        /** Each clip plays to its end, until the recording starts: how many it took. */
        fun clipsUntilTheRecording(): Int {
            var ended = 0
            while (recording.played.isEmpty()) {
                assertEquals("a clip playing, and nothing else", ended + 1, clips.played.size)
                clips.listener!!.onPosition(0, 0)
                clips.listener!!.onEnded()
                ended++
            }
            return ended
        }
    }

    /**
     * A page that plays a recording in its place is left to it: Kokoro makes its heading and what's
     * said before the recording, as clips, and none of the body nobody would hear. The edition's
     * audio finishes, and Listen plays the heading in the natural voice, then the recording.
     */
    @Test
    fun aPageThatPlaysItsRecordingHasOnlyItsHeadingMade() {
        inUse()
        val id = editionOf("Thursday", talk, post(narrated, EpisodeKind.ARTICLE, "n"), lagos to null)
        request(id)
        make()

        assertTrue(store.finished(id))
        assertTrue("no line of either body", said.none { it.startsWith("Talk ") || it.startsWith("Essay ") })
        assertTrue((0..1).all { store.leftToRecording(id, it) && !store.made(id, it) && store.pieces(id, it).isEmpty() })
        assertTrue(store.made(id, 2))
        val heading = headingOf(id, 0)
        assertEquals(listOf("The Example Show", "Transcript: the ferry planner"), heading)
        assertTrue((heading + headingOf(id, 1) + "Now the episode itself, 1 minute." + "Now its recorded reading, 1 minute.").all { store.clip(id, it) != null })
        val logged = log.read()
        assertTrue(logged.toString(), logged.any { it.endsWith("Edition $id page 0: plays its episode, so only its heading (2 lines) is made, with the clips") })
        assertTrue(logged.toString(), logged.any { it.endsWith("Edition $id page 1: plays its recorded reading, so only its heading (2 lines) is made, with the clips") })
        // The edition's page: nothing more to come for them, so its audio is ready.
        val progress = runBlocking { podcasts.observe(id, 3).first()!! }
        assertEquals(listOf(true, true, true), progress.made)
        assertEquals(listOf(1.0, 1.0, 1.0), progress.share)

        // A later run finds nothing to do, and says so once.
        make()
        assertEquals(1, log.read().count { it.contains("page 0: plays its episode") })

        val listen = Listen(id)
        listen.start()
        assertEquals("the heading's two lines, then what's coming", 3, listen.clipsUntilTheRecording())
        assertEquals(listOf("https://cdn.example/t.mp3"), listen.recording.played)
        assertTrue("nothing in the phone's voice", listen.phone.said.isEmpty())
        assertTrue("no page's audio", listen.pages.played.isEmpty())
    }

    /** An audio version passed over (its recording plays on its post's page) has nothing said, so nothing made. */
    @Test
    fun anAudioVersionPassedOverHasNothingMade() {
        inUse()
        val version = EditionArticle(title = "Audio version of October 15", sourceTitle = "The Example Letter", url = "https://example.com/v", bodyHtml = "<p>Listen to this post.</p>", minutes = 1.0)
        val id = editionOf("Thursday", post(version, EpisodeKind.AUDIO_VERSION, "v", pair = "e"), post(narrated, EpisodeKind.ARTICLE, "e", audio = false, pair = "v"))
        request(id)
        make()

        assertTrue(store.finished(id))
        assertTrue(said.toString(), "Listen to this post." !in said && "Audio version of October 15" !in said && said.none { it.startsWith("Essay ") })
        assertTrue((0..1).all { store.leftToRecording(id, it) })
        assertTrue(log.read().toString(), log.read().any { it.endsWith("Edition $id page 0: is passed over (its recording plays on page 1), so none of it is made") })
    }

    /** The reader had the voice read it instead before its audio was made: the whole page is made, as any other. */
    @Test
    fun aPageTurnedBackToTheVoiceBeforeItsAudioIsMadeIsMadeWhole() {
        inUse()
        val id = editionOf("Thursday", talk)
        choices.setVoiceInstead(id, 0, true)
        request(id)
        make()

        assertTrue(store.made(id, 0))
        assertFalse(store.leftToRecording(id, 0))
        assertEquals(linesOf(id, 0), said.take(linesOf(id, 0).size))
        assertEquals(linesOf(id, 0).size, store.linesMade(id, 0))
    }

    /**
     * Turned back to the voice once its audio is finished, the phone's voice reads it straight
     * away, its body is asked for, and the next run makes it; then the natural voice reads it.
     * Back to its recording later, what was made stays.
     */
    @Test
    fun aPageTurnedBackToTheVoiceAfterwardsIsReadByThePhoneUntilTheNextRunMakesIt() {
        inUse()
        val id = editionOf("Thursday", talk, lagos to null)
        request(id)
        make()
        assertTrue(store.finished(id))
        val listen = Listen(id)
        listen.start()
        val heading = listen.clipsUntilTheRecording() - 1

        listen.voiceInstead()

        idleUntil { listen.phone.said.isNotEmpty() }
        assertEquals("on from where it was, in the phone's voice", linesOf(id, 0)[listen.player.state.value.at.line], listen.phone.said.first().text)
        assertEquals(PodcastSpeaker.Instead.NOT_MADE_YET, listen.natural.instead.value)
        assertEquals("asked for, as an edition's audio is", 2, started)
        assertEquals(listOf(id), store.waiting())

        make()
        assertTrue(store.made(id, 0) && store.finished(id))
        assertEquals(linesOf(id, 0), said.takeLast(linesOf(id, 0).size))
        assertTrue(log.read().toString(), log.read().any { it.endsWith("Edition $id page 0: the voice was chosen instead of its recording, so its body is made the next time the phone charges") })
        // Played again, it's the natural voice's.
        listen.player.seek(ListenPosition(0, heading))
        idleUntil { listen.pages.played.isNotEmpty() }
        assertEquals("0-0.m4a", listen.pages.played.single())

        // Back to its recording: its audio stays, and stays this edition's.
        choices.setVoiceInstead(id, 0, false)
        make()
        assertTrue(store.made(id, 0) && !store.leftToRecording(id, 0))
        assertEquals(linesOf(id, 0).size, store.linesMade(id, 0))
    }

    /** A recording that won't play is read on by the phone's voice, and that's all: a lost connection doesn't cost a night's making. */
    @Test
    fun aRecordingThatWontPlayIsReadByThePhoneAndNothingIsAskedFor() {
        inUse()
        val id = editionOf("Thursday", talk)
        request(id)
        make()
        val listen = Listen(id)
        listen.start()
        listen.clipsUntilTheRecording()

        listen.recording.listener!!.onError("ERROR_CODE_IO_NETWORK_CONNECTION_FAILED")

        idleUntil { listen.phone.said.isNotEmpty() }
        assertEquals("Talk 1 word word word word word word word word.", listen.phone.said.first().text)
        assertEquals(PodcastSpeaker.Instead.LEFT_TO_RECORDING, listen.natural.instead.value)
        assertEquals("only the first asking", 1, started)
        assertTrue(store.finished(id) && store.leftToRecording(id, 0))
        assertTrue(store.waiting().isEmpty())
    }

    /**
     * Its kind unticked in Settings since its audio was made, Listen has the voice read the page:
     * the phone's, as its body isn't made, and the next run makes it.
     */
    @Test
    fun aPageThatNoLongerPlaysItsRecordingIsMadeAtTheNextRun() {
        inUse()
        val id = editionOf("Thursday", talk)
        request(id)
        make()
        assertTrue(store.finished(id) && store.leftToRecording(id, 0))

        recordings = Recordings(episodes = false)
        val listen = Listen(id)
        listen.start()

        idleUntil { listen.phone.said.isNotEmpty() }
        assertEquals("The Example Show", listen.phone.said.first().text)
        assertTrue(listen.recording.played.isEmpty())
        assertEquals(2, started)
        assertTrue(log.read().toString(), log.read().any { it.endsWith("Edition $id page 0: no longer plays a recording, so its body is made the next time the phone charges") })

        make()
        assertTrue(store.made(id, 0) && store.finished(id))
        assertEquals(linesOf(id, 0).size, store.linesMade(id, 0))
    }

    /** With Kokoro turned off nothing would make the page, so nothing is asked for: its audio stays finished, as it was. */
    @Test
    fun aPageThatNoLongerPlaysItsRecordingIsntAskedForWhileKokoroIsOff() {
        inUse()
        val id = editionOf("Thursday", talk)
        request(id)
        make()
        runBlocking { settings.update { it.copy(listenVoice = ListenVoice.PHONE) } }

        recordings = Recordings(episodes = false)
        val listen = Listen(id)
        listen.start()

        idleUntil { listen.phone.said.isNotEmpty() }
        assertEquals(1, started)
        assertTrue(store.finished(id) && store.leftToRecording(id, 0))
    }

    /** A transcript part-made before recordings were looked for: lines 0 to 6 kept, the rest not. */
    private fun partMade(title: String = "Wednesday"): Long {
        val id = editionOf(title, talk, lagos to null)
        recordingsLookedFor = false
        request(id)
        afterLine = { if (it.startsWith("Talk 5 ")) podcasts.stop(id) }
        make()
        afterLine = {}
        recordingsLookedFor = true
        assertEquals(7, store.linesMade(id, 0))
        return id
    }

    /**
     * A page part-made before this, which plays a recording: what's made is kept and not carried
     * on. Turned back to the voice while its edition is still being made, it's carried on from
     * where it stopped.
     */
    @Test
    fun aPartMadePageThatPlaysItsRecordingIsLeftAsItIsUnlessTheVoiceIsChosen() {
        inUse()
        val id = partMade()
        request(id)
        afterLine = { if (it == "Rest of World") podcasts.stop(id) }
        make()
        afterLine = {}

        assertTrue(store.leftToRecording(id, 0))
        assertEquals(7, store.linesMade(id, 0))
        assertTrue(said.toString(), said.none { it.startsWith("Talk 6 ") })
        assertTrue(log.read().toString(), log.read().any { it.endsWith("page 0: plays its episode, so only its heading (2 lines) is made, with the clips; the 7 lines already made are kept") })

        choices.setVoiceInstead(id, 0, true)
        request(id)
        make()
        assertTrue(store.made(id, 0) && store.finished(id) && !store.leftToRecording(id, 0))
        assertTrue(log.read().toString(), log.read().any { it.endsWith("Edition $id page 0: the voice was chosen instead of its recording, so its body is made the next time the phone charges") })
        assertEquals("carried on, no line said twice", (1..16).map { "Talk $it" }, said.filter { it.startsWith("Talk ") }.map { it.substringBefore(" word") })
    }

    /**
     * A page left to its recording isn't a page made: another edition that wants the same page
     * whole (the voice chosen there) has it made, not handed the part of it kept here.
     */
    @Test
    fun aPageLeftToItsRecordingIsntReusedAsAWholeOne() {
        inUse()
        val first = partMade()
        request(first)
        make()
        assertTrue(store.finished(first) && store.leftToRecording(first, 0))
        said.clear()

        val second = editionOf("Thursday", talk, lagos to null)
        choices.setVoiceInstead(second, 0, true)
        request(second)
        make()

        assertTrue(store.made(second, 0))
        assertEquals("every line of it made", linesOf(second, 0).size, store.linesMade(second, 0))
        assertEquals(linesOf(second, 0), said.take(linesOf(second, 0).size))
        assertTrue(log.read().toString(), log.read().none { it.contains("Edition $second page 0: the same as") })
        assertEquals("the first edition's is as it was", 7, store.linesMade(first, 0))
    }

    /**
     * An edition whose page was made whole before recordings were looked for keeps it: not marked
     * as left to its recording, and played from when the reader has the voice read it. A later
     * edition with the same page plays its recording, and takes nothing.
     */
    @Test
    fun aPageMadeWholeBeforeStaysMadeAndStillPlays() {
        inUse()
        val id = editionOf("Wednesday", talk, lagos to null)
        recordingsLookedFor = false
        request(id)
        afterLine = { if (it == "Rest of World") podcasts.stop(id) }
        make()
        afterLine = {}
        recordingsLookedFor = true
        assertTrue(store.made(id, 0) && !store.finished(id))
        val pieces = store.pieces(id, 0)

        request(id)
        make()
        assertTrue(store.finished(id) && store.made(id, 0))
        assertFalse(store.leftToRecording(id, 0))
        assertEquals(pieces, store.pieces(id, 0))

        val later = editionOf("Thursday", talk)
        request(later)
        make()
        assertTrue(store.leftToRecording(later, 0) && store.pieces(later, 0).isEmpty())
        assertEquals(pieces, store.pieces(id, 0))

        val listen = Listen(id)
        listen.start()
        listen.clipsUntilTheRecording()
        assertTrue(listen.pages.played.isEmpty())
        listen.voiceInstead()
        idleUntil { listen.pages.played.isNotEmpty() }
        assertEquals("0-0.m4a", listen.pages.played.single())
        assertTrue(listen.phone.said.isEmpty())
        assertEquals("nothing to ask for", 3, started)
    }

    /**
     * Turned back to the voice while a later page of its edition is being made, the page is made
     * in that same run: the edition isn't finished over a page nothing would look at again.
     */
    @Test
    fun aPageTurnedBackToTheVoiceWhileItsEditionIsMadeIsMadeBeforeItsFinished() {
        inUse()
        val id = editionOf("Thursday", talk, lagos to null)
        request(id)
        afterLine = {
            if (it == "The drivers met.") {
                afterLine = {}
                assertTrue("left to its recording, and the loop past it", store.leftToRecording(id, 0))
                choices.setVoiceInstead(id, 0, true)
                runBlocking { podcasts.voiceChosen(id, 0) }
            }
        }
        make()

        assertTrue(store.made(id, 0) && store.made(id, 1) && store.finished(id))
        assertEquals(linesOf(id, 0).size, store.linesMade(id, 0))
        assertEquals("each line of its body said once", (1..16).map { "Talk $it" }, said.filter { it.startsWith("Talk ") }.map { it.substringBefore(" word") })
        assertTrue(store.waiting().isEmpty())
        assertTrue(log.read().toString(), log.read().any { it.endsWith("Edition $id: not finished yet (a page was wanted after all, or its audio was removed meanwhile); looked at again") })
    }

    /** The same when Listen opens the edition while it's made, and the page plays no recording any more. */
    @Test
    fun aPageThatStopsPlayingItsRecordingWhileItsEditionIsMadeIsMadeBeforeItsFinished() {
        inUse()
        val id = editionOf("Thursday", talk, lagos to null)
        request(id)
        afterLine = {
            if (it == "The drivers met.") {
                afterLine = {}
                recordings = Recordings(episodes = false)
                runBlocking { podcasts.settleRecordings(id, pages = 3, recorded = emptySet()) }
            }
        }
        make()

        assertTrue(store.made(id, 0) && store.finished(id))
        assertFalse(store.leftToRecording(id, 0))
        assertEquals(linesOf(id, 0).size, store.linesMade(id, 0))
    }

    /**
     * A podcast said to be finished with a page neither made nor left out (as a page un-marked
     * while its edition was made once left it) is made when Listen next opens the edition. One
     * whose pages are all made or left out is left as it is.
     */
    @Test
    fun aFinishedPodcastWithAPageNeitherMadeNorLeftOutIsMadeOnceListenOpensIt() {
        inUse()
        val id = editionOf("Thursday", talk, french to null)
        request(id)
        make()
        assertTrue(store.finished(id) && store.leftToRecording(id, 0) && store.live(id, 1))
        runBlocking { podcasts.settleRecordings(id, pages = 3, recorded = setOf(0)) }
        assertTrue("a page left to its recording, and one left to the phone's voice: nothing to make", store.finished(id))
        assertEquals(1, started)

        choices.setVoiceInstead(id, 0, true)
        assertTrue(File(store.dir, "$id/0.recorded").delete())
        said.clear()
        val listen = Listen(id)
        listen.start()

        assertEquals(listOf(id), store.waiting())
        assertEquals(2, started)
        make()
        assertTrue(store.made(id, 0) && store.finished(id) && store.live(id, 1))
        assertEquals("only the page that was missing", linesOf(id, 0), said)
    }

    /** Not finding which pages play a recording as Listen opens doesn't hold the other repairs back. */
    @Test
    fun aMissingPageIsMadeEvenWhenListenCantFindWhichPagesPlayARecording() {
        inUse()
        val id = editionOf("Thursday", talk, french to null)
        request(id)
        make()
        assertTrue(File(store.dir, "$id/0.recorded").delete())

        runBlocking { podcasts.settleRecordings(id, pages = 3, recorded = null) }

        assertEquals(listOf(id), store.waiting())
    }

    /**
     * The maker holds the store while it copies a page's audio from another edition: a tap on
     * "Have the voice read it instead" then mustn't wait for it. The phone's voice reads at once,
     * saying the audio hasn't reached the page (not that it was left to its recording), and the
     * page is asked for once the store is free.
     */
    @Test
    fun choosingTheVoiceDoesntWaitForTheStore() {
        inUse()
        val id = editionOf("Thursday", talk)
        request(id)
        make()
        val listen = Listen(id)
        listen.start()
        listen.clipsUntilTheRecording()
        val held = java.util.concurrent.CountDownLatch(1)
        val tapped = java.util.concurrent.CountDownLatch(1)
        var inTime = false
        val holder = Thread { synchronized(store) { held.countDown(); inTime = tapped.await(10, java.util.concurrent.TimeUnit.SECONDS) } }.apply { start() }
        held.await()

        listen.voiceInstead(wait = false)
        tapped.countDown()

        holder.join()
        assertTrue("the tap came back while the store was held", inTime)
        idleUntil { listen.phone.said.isNotEmpty() }
        assertEquals(PodcastSpeaker.Instead.NOT_MADE_YET, listen.natural.instead.value)
        idleUntil { started == 2 }
        assertFalse(store.leftToRecording(id, 0))
        assertEquals(listOf(id), store.waiting())
    }

    /**
     * The voice chosen with Kokoro turned off asks for nothing, as nothing would make it. Turning
     * Kokoro back on asks for the page, with the edition still open in Listen.
     */
    @Test
    fun aPageTurnedBackToTheVoiceWhileKokoroIsOffIsAskedForWhenItsTurnedOn() {
        inUse()
        val id = editionOf("Thursday", talk)
        request(id)
        make()
        runBlocking { settings.update { it.copy(listenVoice = ListenVoice.PHONE) } }
        val listen = Listen(id)
        listen.start()
        listen.clipsUntilTheRecording()
        listen.voiceInstead()
        assertEquals(1, started)
        assertTrue(store.finished(id) && store.leftToRecording(id, 0))

        // As Settings turns it on (PodcastSetup.use).
        inUse()
        runBlocking { podcasts.resume() }

        assertEquals(2, started)
        assertEquals(listOf(id), store.waiting())
        assertFalse(store.leftToRecording(id, 0))
        assertTrue(log.read().toString(), log.read().any { it.endsWith("Edition $id page 0: the voice was chosen instead of its recording, so its body is made the next time the phone charges") })
        make()
        assertTrue(store.made(id, 0) && store.finished(id))
    }

    /** Asking for an edition's audio again asks for a page of it the voice was chosen for while Kokoro was off, too. */
    @Test
    fun askingForAnEditionsAudioAsksForAPageTurnedBackToTheVoice() {
        inUse()
        val id = editionOf("Thursday", talk)
        request(id)
        make()
        choices.setVoiceInstead(id, 0, true)
        assertTrue(store.finished(id) && store.leftToRecording(id, 0))

        request(id)

        assertEquals(listOf(id), store.waiting())
        make()
        assertTrue(store.made(id, 0) && store.finished(id))
    }

    /**
     * The maker can't tell which pages play a recording (Settings won't read): it says so, and
     * makes each as any other page, rather than leave one without audio on a guess. It looks again
     * the next time the edition comes up, and what isn't made yet is left to its recording then.
     */
    @Test
    fun recordingsThatCantBeFoundAreSaidSoAndThePagesAreMade() {
        inUse()
        val id = editionOf("Thursday", talk, lagos to null)
        recordingsUnreadable = true
        request(id)
        afterLine = { if (it.startsWith("Talk 5 ")) podcasts.stop(id) }
        make()
        afterLine = {}

        assertFalse(store.leftToRecording(id, 0))
        assertEquals("made as any page, until it was stopped", 7, store.linesMade(id, 0))
        val logged = log.read()
        assertTrue(
            logged.toString(),
            logged.any {
                it.endsWith(
                    "Edition $id: couldn't find which pages play a recording (IOException), so each is made as any other page, " +
                        "unless already left to its recording; looked for again the next time this edition comes up",
                )
            },
        )

        recordingsUnreadable = false
        request(id)
        make()
        assertTrue(store.finished(id) && store.leftToRecording(id, 0) && store.made(id, 1))
        assertEquals(7, store.linesMade(id, 0))
    }

    /**
     * An edition's audio goes with its book. If the app died between the two, the audio of a
     * finished podcast would stay for good, as nothing looks at a finished one: the next run clears it.
     */
    @Test
    fun finishedAudioWhoseBookIsGoneIsClearedByTheNextRun() {
        inUse()
        val gone = edition("Wednesday", knots)
        val kept = edition("Thursday", lagos)
        request(gone)
        request(kept)
        make()
        assertTrue(store.finished(gone) && store.finished(kept))

        File(editionsDir, runBlocking { db.editions().byId(gone)!!.fileName!! }).delete()
        make()

        assertEquals(listOf(kept), store.editions())
        assertTrue("the other's audio is untouched", store.finished(kept) && store.made(kept, 0))
    }

    private fun inUse(voice: PodcastVoice = PodcastVoice.HEART) = runBlocking {
        settings.update { it.copy(listenVoice = ListenVoice.PODCAST, podcastVoice = voice, podcastPace = 1.2f) }
    }

    private fun request(id: Long) = runBlocking { podcasts.request(id) }

    private fun make() = runBlocking { maker.makeAll() }

    /** Seconds left of a 9-minute background run, by the fake clock: each line of [long] takes 7.5s or 15s. */
    private fun inTheBackground(seconds: Double = 540.0): () -> Double? = { seconds - clock / 1e9 }

    /**
     * In the background Android stops a run at 10 minutes, and a line in flight then is lost
     * whole: no line starts once it might not end in time, and what's made is kept as it stops.
     */
    @Test
    fun inTheBackgroundNoLineStartsTooCloseToTheStop() {
        inUse()
        val id = edition("Thursday", long(125))
        request(id)
        val stoppedItself = runBlocking { maker.makeAll(inTheBackground()) }

        assertTrue(stoppedItself)
        val stoppedAt = clock / 1e9
        // The slowest line seen, and keeping it: 185s in hand, then one line of at most 15s.
        val reserve = PodcastMaker.SLOWEST_LINE_SECONDS + PodcastMaker.KEEP_ON_STOP_MS / 1000.0
        assertTrue("stopped at ${stoppedAt}s", stoppedAt >= 540 - reserve && stoppedAt <= 540 - reserve + 15)
        assertFalse(store.made(id, 0))
        assertEquals("every line said is kept", said.size, store.linesMade(id, 0))
        // A piece every 75s of work, not 240: what a stop it didn't see coming would lose.
        val pieces = store.pieces(id, 0)
        assertTrue(pieces.map { it.starts.size }.toString(), pieces.size >= 5 && pieces.all { it.starts.size <= 11 })
        assertTrue(log.read().toString(), log.read().any { it.contains("Stopped on page 0 before line ${said.size}: ") })

        // Carried on from the line after the last kept: none said twice, none missed.
        val first = said.toList()
        said.clear()
        make()
        assertTrue(store.made(id, 0))
        assertTrue(said.none { it in first })
        // The closing page is said after it.
        assertEquals(store.pieces(id, 0).sumOf { it.starts.size }, first.size + said.count { it.startsWith("xxxx") })
    }

    /** Keeping what's made as the run is stopped takes time too, and is left time for. */
    @Test
    fun inTheBackgroundKeepingIsLeftTimeFor() {
        inUse()
        keepOnStopMs = 60_000
        val id = edition("Thursday", long(125))
        request(id)
        assertTrue(runBlocking { maker.makeAll(inTheBackground()) })

        val stoppedAt = clock / 1e9
        assertTrue("stopped at ${stoppedAt}s", stoppedAt >= 540 - 240 && stoppedAt <= 540 - 240 + 15)
    }

    /**
     * A piece whose file is still closing as the podcast is deleted and asked for again is the
     * old podcast's: it isn't kept in the new one, and the log doesn't say it was.
     */
    @Test
    fun aPieceClosedAsThePodcastIsAskedForAgainIsntKeptInTheNewOne() {
        inUse()
        pieceSeconds = 0.001
        val id = edition("Thursday", knots)
        request(id)
        onClose = {
            onClose = {}
            podcasts.delete(id)
            request(id)
        }
        make()

        // The new one is made in the same run, from its first line: the old piece isn't in it.
        assertTrue(store.made(id, 0))
        assertEquals(2, said.count { it == "Quanta" })
        assertEquals((0..4).toList(), store.pieces(id, 0).map { it.firstLine })
        val entries = log.read()
        assertEquals(entries.toString(), 1, entries.count { it.contains("Kept page 0 lines 0–0") })
        assertTrue(entries.toString(), entries.any { it.contains("Dropped page 0 lines 0–0: the podcast deleted or asked for again since") })
    }

    /** A line far slower than the rest (once 178s) keeps that much in hand from then on. */
    @Test
    fun inTheBackgroundASlowLineKeepsMoreInHand() {
        inUse()
        val id = edition("Thursday", long(125))
        request(id)
        afterLine = { if (said.size == 3) clock += 200_000_000_000L }
        val stoppedItself = runBlocking { maker.makeAll(inTheBackground()) }

        assertTrue(stoppedItself)
        val stoppedAt = clock / 1e9
        // Lines after it take 7.5s or 15s, so the last starts with the slow one's 200s and more left.
        assertTrue("stopped at ${stoppedAt}s", stoppedAt > 300 && stoppedAt <= 345)
        assertEquals(said.size, store.linesMade(id, 0))
    }

    /** In the foreground there's no limit to keep to, and pieces are as they were. */
    @Test
    fun inTheForegroundAPageIsMadeWhole() {
        inUse()
        val id = edition("Thursday", long(125))
        request(id)
        assertFalse(runBlocking { maker.makeAll { null } })

        assertTrue(store.finished(id))
        // Its 2 minutes of audio, in 180s of work: about 20 lines, where the background's 75s is about 10.
        assertTrue(store.pieces(id, 0).map { it.starts.size }.toString(), store.pieces(id, 0).dropLast(1).all { it.starts.size >= 20 })
    }

    /** What's said around the edition's recordings is made too, once its pages are: in its voice, not the phone's. */
    @Test
    fun whatsSaidAroundTheRecordingsIsMadeAsClipsAfterThePages() {
        inUse()
        val id = edition("Thursday", knots)
        request(id)
        around = listOf("After the edition, an episode.", "Now the episode itself, 58 minutes.")
        make()

        assertTrue(store.finished(id))
        assertEquals(around, said.takeLast(2))
        assertTrue(around.all { store.clip(id, it) != null })
        assertNull("only what it was asked for", store.clip(id, "Counting Knots"))
    }

    /** Android taking the app for memory while a clip was made says nothing about the clip: it's made next time, however often. */
    @Test
    fun aClipInFlightWhenAndroidTookTheAppIsMadeNextTime() {
        inUse()
        val id = edition("Thursday", knots)
        request(id)
        around = listOf("Rail Talk.", "After the edition, an episode.")
        store.tryingClip(id, "Rail Talk.", true, death = 2)
        exit = endedWith(android.app.ApplicationExitInfo.REASON_LOW_MEMORY, "LOW_MEMORY", crash = false)
        make()

        assertTrue(store.finished(id))
        assertTrue(store.clip(id, "Rail Talk.") != null)
        assertNull("made, so no longer marked", store.clipDeaths(id, "Rail Talk."))
    }

    /** As a line: one crash is tried once more, in case it wasn't the clip's doing. */
    @Test
    fun aClipThatTookTheAppDownOnceIsTriedOnceMore() {
        inUse()
        val id = edition("Thursday", knots)
        request(id)
        around = listOf("Rail Talk.")
        store.tryingClip(id, "Rail Talk.", true)
        exit = endedWith(android.app.ApplicationExitInfo.REASON_CRASH_NATIVE, "CRASH_NATIVE", crash = true)
        make()

        assertTrue(store.clip(id, "Rail Talk.") != null)
    }

    /** The second try is marked as the second, or a clip that takes the app down would do it on every charge. */
    @Test
    fun aClipTriedAgainAfterACrashIsMarkedAsItsSecondTry() {
        inUse()
        val id = edition("Thursday", knots)
        request(id)
        around = listOf("Rail Talk.")
        store.tryingClip(id, "Rail Talk.", true)
        exit = endedWith(android.app.ApplicationExitInfo.REASON_CRASH_NATIVE, "CRASH_NATIVE", crash = true)
        var marked: Int? = null
        afterLine = { if (it == "Rail Talk.") marked = store.clipDeaths(id, it)?.first }
        make()

        assertEquals(2, marked)
    }

    /** Given up, a clip stays given up: Android taking the app some later time isn't that clip's reprieve. */
    @Test
    fun aClipGivenUpStaysGivenUpWhateverEndsTheAppLater() {
        inUse()
        val id = edition("Thursday", knots)
        request(id)
        around = listOf("Rail Talk.")
        store.tryingClip(id, "Rail Talk.", true, death = 2)
        exit = endedWith(android.app.ApplicationExitInfo.REASON_CRASH_NATIVE, "CRASH_NATIVE", crash = true)
        make()
        assertNull(store.clip(id, "Rail Talk."))
        assertEquals("kept on the mark", 3, store.clipDeaths(id, "Rail Talk.")?.first)

        val later = edition("Friday", knots)
        request(later)
        store.tryingClip(later, "Rail Talk.", true, death = 3)
        exit = endedWith(android.app.ApplicationExitInfo.REASON_LOW_MEMORY, "LOW_MEMORY", crash = false)
        make()
        assertNull(store.clip(later, "Rail Talk."))
    }

    /** Android's record of an exit before the try began is some other process's: it excuses nothing. */
    @Test
    fun anExitRecordedBeforeAClipWasTriedDoesntExcuseIt() {
        inUse()
        val id = edition("Thursday", knots)
        request(id)
        around = listOf("Rail Talk.")
        store.tryingClip(id, "Rail Talk.", true, death = 2, at = System.currentTimeMillis() + 600_000)
        exit = endedWith(android.app.ApplicationExitInfo.REASON_LOW_MEMORY, "LOW_MEMORY", crash = false)
        make()

        assertNull(store.clip(id, "Rail Talk."))
    }

    /** One that took the app down twice running, as a line can, isn't tried again: the phone's voice says it. */
    @Test
    fun aClipThatTookTheAppDownIsntTriedAgain() {
        inUse()
        val id = edition("Thursday", knots)
        request(id)
        around = listOf("Rail Talk.", "After the edition, an episode.")
        store.tryingClip(id, "Rail Talk.", true, death = 2)
        exit = endedWith(android.app.ApplicationExitInfo.REASON_CRASH_NATIVE, "CRASH_NATIVE", crash = true)
        make()

        assertTrue(store.finished(id))
        assertNull(store.clip(id, "Rail Talk."))
        assertTrue("Rail Talk." !in said)
        assertTrue(store.clip(id, "After the edition, an episode.") != null)
    }

    /** One the encoder can't finish is left to the phone's voice; the podcast still finishes. */
    @Test
    fun aClipThatFailsLeavesItToThePhonesVoice() {
        inUse()
        val id = edition("Thursday", knots)
        request(id)
        around = listOf("Now the episode itself, 58 minutes.", "After the edition, an episode.")
        encoderBrokenOn = "Now the episode itself, 58 minutes."
        make()

        assertTrue(store.finished(id))
        assertNull(store.clip(id, "Now the episode itself, 58 minutes."))
        assertTrue(store.clip(id, "After the edition, an episode.") != null)
    }

    /** Asked for, the battery goes in the log: while it waits for the charger, nothing else is. */
    @Test
    fun theBatteryAsTheAudioIsAskedForIsLogged() {
        inUse()
        battery = "on battery, 41%"
        request(edition("Thursday", knots))
        assertTrue(log.read().toString(), log.read().any { it.endsWith("made once the phone charges (now on battery, 41%)") })
    }

    @Test
    fun eachPageIsMadeInBookOrderWithWhenEachSentenceStarts() {
        inUse()
        val id = edition("Thursday", knots, lagos)
        request(id)
        assertEquals(1, started)
        make()

        assertTrue(store.finished(id))
        assertTrue(store.waiting().isEmpty())
        // Two articles, then the closing page.
        assertTrue((0..2).all { store.made(id, it) })
        assertEquals(listOf("Quanta", "Counting Knots", "Nobody knew.", "Then a teacher counted.", "It took a week."), said.take(5))
        // Each line starts where the last ended: straight after it within a paragraph, after a
        // breath between them. "Quanta" is 60 samples, "Nobody knew." 120.
        val piece = store.pieces(id, 0).single()
        assertEquals(5, piece.starts.size)
        val starts = piece.starts
        assertEquals(0.0, starts[0], 0.0)
        assertEquals(0.06 + 0.35, starts[1], 0.001)
        assertEquals(0.12, starts[3] - starts[2], 0.001)
        val samples = piece.audio.readText().toInt()
        assertTrue("the breaths are in the audio too", samples > said.take(5).sumOf { it.length * 10 })
        assertEquals(listOf(PodcastVoice.HEART), voices)
        assertEquals(1, released.get())
    }

    @Test
    fun anArticleInAnotherLanguageIsLeftToThePhonesVoice() {
        inUse()
        val id = edition("Thursday", knots, french, lagos)
        request(id)
        make()

        assertTrue(store.finished(id))
        assertTrue(store.live(id, 1))
        assertTrue(store.pieces(id, 1).isEmpty())
        assertFalse(said.any { "peloton" in it })
        assertTrue(store.made(id, 2))
    }

    @Test
    fun stoppedPartWayItKeepsTheFinishedPagesAndCarriesOnFromTheNext() {
        inUse()
        val id = edition("Thursday", knots, lagos)
        request(id)
        // Unplugged in the middle of the second article.
        val job = Job()
        afterLine = { if (it == "Rest of World") job.cancel() }
        val stopped = runBlocking { runCatching { withContext(job) { maker.makeAll() } }.exceptionOrNull() }
        assertTrue(stopped is CancellationException)
        assertTrue(store.made(id, 0))
        assertFalse(store.settled(id, 1))
        assertFalse(store.finished(id))
        assertTrue("no half-made page is left", store.dir.list()!!.none { it.endsWith(".part") })

        afterLine = {}
        said.clear()
        make()
        assertTrue(store.finished(id))
        assertEquals("the line said as it stopped is kept, not said again", "Lagos Drivers", said.first())
    }

    /**
     * Stopped mid-piece (Android's stop, the 9-minute guard, unplugged), every line in it is kept,
     * the one Kokoro was saying as the stop came included: dropped, each stop lost a piece's work.
     */
    @Test
    fun aStopKeepsEveryLineMadeTheOneInFlightIncluded() {
        inUse()
        val id = edition("Thursday", knots)
        request(id)
        val job = Job()
        // Mid-sentence, as the stop comes: Kokoro finishes it whatever the coroutine says.
        afterLine = { if (it == "Nobody knew.") job.cancel() }
        runBlocking { runCatching { withContext(job) { maker.makeAll() } } }

        val piece = store.pieces(id, 0).single()
        assertEquals(0, piece.firstLine)
        assertEquals(3, piece.starts.size)
        assertEquals("Quanta, Counting Knots and Nobody knew.", 3, store.linesMade(id, 0))
        assertFalse(store.made(id, 0))
        assertTrue("no half-made piece is left", store.dir.list()!!.none { it.endsWith(".part") })

        afterLine = {}
        said.clear()
        make()
        assertTrue(store.made(id, 0))
        assertEquals("Then a teacher counted.", said.first())
        assertEquals(5, store.pieces(id, 0).sumOf { it.starts.size })
    }

    /**
     * Keeping can't be cut short, but a run stopped by Android ends within its grace all the same;
     * the next run waits for the piece rather than write the same one under the same name.
     */
    @Test
    fun aStoppedRunWaitsOnlySoLongForItsPieceAndTheNextWaitsForTheRest() {
        inUse()
        keepOnStopMs = 100
        val id = edition("Thursday", knots)
        request(id)
        val closing = java.util.concurrent.CountDownLatch(1)
        holdClose = closing
        val job = Job()
        afterLine = { if (it == "Nobody knew.") job.cancel() }
        val began = System.nanoTime()
        runBlocking { runCatching { withContext(job) { maker.makeAll() } } }
        assertTrue("the stopped run should end without the piece kept", (System.nanoTime() - began) / 1e9 < 5)
        assertTrue(store.pieces(id, 0).isEmpty())
        assertTrue(log.read().toString(), log.read().any { it.contains("still keeping lines 0–2 after 100ms") })

        holdClose = null
        afterLine = {}
        said.clear()
        Thread { Thread.sleep(300); closing.countDown() }.start()
        make()
        assertEquals("Then a teacher counted.", said.first())
        assertEquals(listOf(0, 3), store.pieces(id, 0).map { it.firstLine })
    }

    @Test
    fun theLogSaysWhatWasKeptAndWhereAStoppedRunLeftOff() {
        inUse()
        val id = edition("Thursday", knots, lagos)
        request(id)
        val job = Job()
        afterLine = { if (it == "Rest of World") job.cancel() }
        runBlocking { runCatching { withContext(job) { maker.makeAll() } } }

        val entries = log.read()
        assertTrue(entries.toString(), entries.any { it.contains("Kept page 0 lines 0–4") })
        assertTrue(entries.toString(), entries.any { it.contains("Page 0 made") })
        // The fake Kokoro says nothing: each line's silence is named, with where it sits in its piece.
        assertTrue(entries.toString(), entries.any { it.contains("  Page 0 line 1, ") && it.contains("s into piece 0: no sound in ") && it.contains("; Kokoro was given: ") })
        // Where it left off, and what it lost by stopping: the clue to runs that never keep a piece.
        assertTrue(entries.toString(), entries.any { it.contains("Kept page 1 lines 0–0") })
        assertTrue(entries.toString(), entries.last().contains("Stopped on page 1 before line 1; resumes at line 1"))
    }

    @Test
    fun aNewerEditionGoesFirstAndTheOlderOneCarriesOnAfter() {
        inUse()
        val older = edition("Wednesday", knots, lagos)
        val newer = edition("Thursday", trains)
        request(older)
        afterLine = { if (it == "Counting Knots") request(newer) }
        make()

        assertTrue(store.finished(older))
        assertTrue(store.finished(newer))
        // The older edition's first article, then all of the newer one, then the rest of the older.
        val titles = said.filter { it == "Counting Knots" || it == "Lagos Drivers" || it == "Night Trains" }
        assertEquals(listOf("Counting Knots", "Night Trains", "Lagos Drivers"), titles)
    }

    /**
     * An article back in a later edition (one not sent gives its articles back) is said the same,
     * so its audio is reused rather than made again: the same pieces, the same times.
     */
    @Test
    fun anArticleBackInALaterEditionReusesItsAudio() {
        inUse()
        val wednesday = edition("Wednesday", knots, lagos)
        request(wednesday)
        make()
        val made = store.pieces(wednesday, 1).single()

        said.clear()
        val thursday = edition("Thursday", trains, lagos)
        request(thursday)
        make()
        assertTrue(store.finished(thursday))
        // Night Trains and the closing page are made; Lagos Drivers isn't said again.
        assertTrue(said.toString(), "Night Trains" in said)
        assertFalse(said.toString(), "Lagos Drivers" in said)
        val reused = store.pieces(thursday, 1).single()
        assertEquals(made.starts, reused.starts)
        assertEquals(made.audio.readText(), reused.audio.readText())
        assertTrue(log.read().toString(), log.read().any { it.contains("Edition $thursday page 1: the same as edition $wednesday page 1, its audio reused") })

        // Its audio stays when the edition it came from goes.
        podcasts.delete(wednesday)
        assertEquals(made.starts, store.pieces(thursday, 1).single().starts)
        assertTrue(store.pieces(thursday, 1).single().audio.readText().isNotEmpty())
    }

    @Test
    fun anArticleChangedOrInAnotherVoiceIsMadeAgain() {
        inUse(PodcastVoice.HEART)
        val wednesday = edition("Wednesday", lagos, knots)
        request(wednesday)
        make()

        said.clear()
        // A word changed in Lagos Drivers; Counting Knots the same, but in another voice.
        inUse(PodcastVoice.GEORGE)
        val thursday = edition("Thursday", lagos.copy(bodyHtml = "<p>The drivers met again.</p>"), knots)
        request(thursday)
        make()
        assertTrue(said.toString(), "The drivers met again." in said)
        assertTrue(said.toString(), "Counting Knots" in said)
    }

    /** A made page whose key was never noted gets it from its edition's book, and is reused all the same. */
    @Test
    fun aMadePageWithNoKeyIsGivenOneAndReused() {
        inUse()
        val wednesday = edition("Wednesday", lagos)
        request(wednesday)
        make()
        // As a page too large to read when its key was due is left: no key beside the audio.
        store.dir.walk().filter { it.name.endsWith(".said") }.forEach { it.delete() }
        assertEquals(mapOf(wednesday to listOf(0, 1)), store.unkeyed())

        said.clear()
        val thursday = edition("Thursday", lagos)
        request(thursday)
        make()
        assertFalse(said.toString(), "Lagos Drivers" in said)
        assertTrue(store.made(thursday, 0))
    }

    @Test
    fun anEditionOfAudioAlreadyMadeNeverLoadsKokoroAndItsSpaceIsCountedOnce() {
        inUse()
        val wednesday = edition("Wednesday", lagos)
        request(wednesday)
        make()
        val loads = voices.size
        val space = store.bytes()

        // Made again from the same articles: the closing page says the same too.
        said.clear()
        val again = edition("Wednesday again", lagos)
        request(again)
        make()
        assertTrue(store.finished(again))
        assertTrue(said.toString(), said.isEmpty())
        assertEquals("Kokoro isn't loaded for nothing to say", loads, voices.size)
        // Linked, not copied: the total is what it was, though each edition holds it all.
        assertEquals(space, store.bytes())
        assertEquals(store.bytes(wednesday), store.bytes(again))
        // So deleting one of the two gives nothing back, and the last one gives it all.
        assertEquals(0L, store.frees(wednesday))
        assertEquals(0L, store.frees(again))
        store.delete(wednesday)
        assertEquals(space, store.frees(again))
    }

    /**
     * A page that fails every run, as one that takes the app down does, doesn't keep the articles
     * after it from audio another edition already made: they're taken before it's tried.
     */
    @Test
    fun aPageThatFailsDoesntKeepTheReusablePagesAfterItFromTheirAudio() {
        inUse()
        val wednesday = edition("Wednesday", lagos, trains)
        request(wednesday)
        make()

        said.clear()
        val thursday = edition("Thursday", knots, lagos, trains)
        request(thursday)
        encoderBrokenOn = "Quanta"
        assertTrue(runCatching { make() }.exceptionOrNull() is PodcastMaker.PageFailed)
        assertFalse(store.settled(thursday, 0))
        assertTrue(store.made(thursday, 1))
        assertTrue(store.made(thursday, 2))
        assertFalse(said.toString(), "Lagos Drivers" in said || "Night Trains" in said)
        assertTrue(log.read().toString(), log.read().any { it.contains("Edition $thursday page 2: the same as edition $wednesday page 1, its audio reused") })
    }

    /**
     * The app ending on page 0 every run, by Android's doing so never counted against the page,
     * doesn't keep the articles after it from audio another edition already made.
     */
    @Test
    fun theAppEndingOnPageZeroEveryRunDoesntKeepTheReusablePagesFromTheirAudio() {
        inUse()
        val wednesday = edition("Wednesday", lagos, trains)
        request(wednesday)
        make()

        said.clear()
        val thursday = edition("Thursday", knots, lagos, trains)
        request(thursday)
        exit = endedWith(ApplicationExitInfo.REASON_LOW_MEMORY, "the phone was out of memory", crash = false)
        // Each run ends as page 0's fourth line is said, leaving its marker, as a process ended there does.
        afterLine = { if (it == "Then a teacher counted.") throw ProcessEnded() }
        repeat(3) {
            store.saying(thursday, 0, 3, 1)
            assertTrue(runCatching { make() }.exceptionOrNull() is ProcessEnded)
        }
        assertFalse(store.settled(thursday, 0))
        assertTrue(store.made(thursday, 1))
        assertTrue(store.made(thursday, 2))
        assertFalse(said.toString(), "Lagos Drivers" in said || "Night Trains" in said)
    }

    /** What the app ending mid-line looks like from inside: nothing after it runs but `finally`. */
    private class ProcessEnded : Error()

    /** Out of time before its first page, a background run has still taken what it needn't make. */
    @Test
    fun aRunOutOfTimeOnItsFirstPageStillTakesTheReusablePages() {
        inUse()
        val wednesday = edition("Wednesday", lagos)
        request(wednesday)
        make()

        said.clear()
        val thursday = edition("Thursday", knots, lagos)
        request(thursday)
        assertTrue(runBlocking { maker.makeAll { 10.0 } })
        assertTrue(said.toString(), said.isEmpty())
        assertFalse(store.settled(thursday, 0))
        assertTrue(store.made(thursday, 1))
    }

    /**
     * Audio another edition has made is taken as the podcast is asked for, with the phone off the
     * charger and no run: Listen has it at once, and only the rest waits to be made.
     */
    @Test
    fun audioMadeBeforeIsTakenAsThePodcastIsAskedForWithoutARun() {
        inUse()
        val wednesday = edition("Wednesday", knots, lagos)
        request(wednesday)
        make()
        val made = store.pieces(wednesday, 1).single()

        said.clear()
        val loads = voices.size
        val thursday = edition("Thursday", trains, lagos)
        request(thursday)
        assertTrue(store.made(thursday, 1))
        assertEquals(made.audio.readText(), store.pieces(thursday, 1).single().audio.readText())
        assertTrue(log.read().toString(), log.read().any { it.contains("Edition $thursday page 1: the same as edition $wednesday page 1, its audio reused") })
        // Kokoro wasn't loaded for it, and nothing else of the edition is made.
        assertEquals(loads, voices.size)
        assertEquals(emptyList<String>(), said.toList())
        assertFalse(store.made(thursday, 0))
        assertFalse(store.finished(thursday))

        make()
        assertTrue(store.finished(thursday))
        assertTrue(said.toString(), "Night Trains" in said)
        assertFalse(said.toString(), "Lagos Drivers" in said)
    }

    /** In the same voice, an article with a word changed isn't given the old audio, though the pages after it are. */
    @Test
    fun anArticleChangedInTheSameVoiceIsMadeAgain() {
        inUse()
        val wednesday = edition("Wednesday", lagos, trains)
        request(wednesday)
        make()

        said.clear()
        val thursday = edition("Thursday", lagos.copy(bodyHtml = "<p>The drivers met again.</p>"), trains)
        request(thursday)
        make()
        assertTrue(said.toString(), "The drivers met again." in said)
        assertFalse(said.toString(), "Night Trains" in said)
        assertTrue(store.finished(thursday))
    }

    /** The pages left to make after the reused ones are taken are made in book order, as ever. */
    @Test
    fun reusedPagesAreTakenFirstAndTheRestMadeInBookOrder() {
        inUse()
        val wednesday = edition("Wednesday", lagos)
        request(wednesday)
        make()

        said.clear()
        val thursday = edition("Thursday", knots, lagos, trains)
        request(thursday)
        make()
        assertTrue(store.finished(thursday))
        val titles = said.filter { it == "Counting Knots" || it == "Lagos Drivers" || it == "Night Trains" }
        assertEquals(listOf("Counting Knots", "Night Trains"), titles)
        val entries = log.read()
        val reusedAt = entries.indexOfFirst { it.contains("Edition $thursday page 1: the same as edition $wednesday page 0, its audio reused") }
        val firstMade = entries.indexOfFirst { it.contains("Edition $thursday page 0: from line 0") }
        assertTrue(entries.toString(), reusedAt in 0 until firstMade)
    }

    /** Older audio that doesn't cover its page as it's read today isn't passed on, nor looked at again. */
    @Test
    fun olderAudioThatDoesntMatchItsPageTodayIsMadeAfresh() {
        inUse()
        val wednesday = edition("Wednesday", lagos)
        request(wednesday)
        make()
        store.dir.walk().filter { it.name.endsWith(".said") }.forEach { it.delete() }
        // As if the page was read with a line fewer when it was made.
        val starts = store.dir.walk().first { it.name == "0-0.starts" }
        starts.writeText(starts.readLines().dropLast(1).joinToString("\n", postfix = "\n"))

        said.clear()
        val thursday = edition("Thursday", lagos)
        request(thursday)
        make()
        assertTrue(said.toString(), "Lagos Drivers" in said)
        assertEquals(emptyMap<Long, List<Int>>(), store.unkeyed())
    }

    /** Its voice no longer readable, what it says can't be keyed: marked so, or every run would look again. */
    @Test
    fun unkeyedAudioWhoseVoiceCantBeReadIsntLookedAtAgain() {
        inUse()
        val wednesday = edition("Wednesday", lagos)
        request(wednesday)
        make()
        store.dir.walk().filter { it.name.endsWith(".said") }.forEach { it.delete() }
        assertTrue(File(store.dir, "$wednesday/voice").delete())
        assertTrue(store.unkeyed().isNotEmpty())
        make()
        assertEquals(emptyMap<Long, List<Int>>(), store.unkeyed())
        assertTrue("its audio stays: the book is still here", wednesday in store.editions())
    }

    /** Deleted and asked for again since the page was found, it's another podcast: nothing of the old is put in it. */
    @Test
    fun audioIsntReusedIntoAPodcastAskedForAgain() {
        inUse()
        val wednesday = edition("Wednesday", lagos)
        val thursday = edition("Thursday", lagos)
        request(wednesday)
        request(thursday)
        val asked = store.asked(wednesday)
        make()
        podcasts.delete(wednesday)
        // Asked of the store: asked as the app does, Thursday's page is taken on the spot.
        store.want(wednesday, PodcastVoice.HEART)
        assertFalse(store.reuse(thursday, 0, wednesday, 0, asked))
        assertTrue(store.pieces(wednesday, 0).isEmpty())
        assertTrue(store.reuse(thursday, 0, wednesday, 0, store.asked(wednesday)))
    }

    @Test
    fun aPodcastKeepsTheVoiceItStartedIn() {
        inUse(PodcastVoice.HEART)
        val first = edition("Wednesday", lagos)
        request(first)
        inUse(PodcastVoice.GEORGE)
        request(first)
        val second = edition("Thursday", lagos)
        request(second)
        make()

        assertEquals(PodcastVoice.HEART, store.voice(first))
        assertEquals(PodcastVoice.GEORGE, store.voice(second))
        // Newest first, in its voice; then the older in its own.
        assertEquals(listOf(PodcastVoice.GEORGE, PodcastVoice.HEART), voices)
        assertEquals(2, released.get())
    }

    @Test
    fun nothingIsAskedForWhileThePhonesVoiceReads() {
        val id = edition("Thursday", lagos)
        request(id)
        assertEquals(0, started)
        assertTrue(store.waiting().isEmpty())
    }

    @Test
    fun turningKokoroOffStopsTheMakingAndKeepsWhatsAskedFor() {
        inUse()
        val id = edition("Thursday", knots, lagos)
        request(id)
        afterLine = { if (it == "It took a week.") runBlocking { settings.update { s -> s.copy(listenVoice = ListenVoice.PHONE) } } }
        make()

        // The page under way is finished, and no more.
        assertTrue(store.made(id, 0))
        assertFalse(store.settled(id, 1))
        assertEquals(listOf(id), store.waiting())
        // Not "nothing left": the log is read to tell the two apart.
        assertTrue(log.read().toString(), log.read().last().endsWith("Stopped: Kokoro turned off or removed"))
    }

    /** Chosen in Settings but with a file missing (a download stopped, storage cleared), there's nothing to make audio with. */
    @Test
    fun withKokorosFilesNotAllHereNothingIsAskedForOrMade() {
        inUse()
        val waiting = edition("Wednesday", knots)
        request(waiting)
        assertTrue(install.file("tokens.txt").delete())

        val id = edition("Thursday", lagos)
        request(id)
        assertEquals("not asked for", listOf(waiting), store.editions())

        // One asked for while it was whole isn't made: the run stops as if Kokoro were turned off.
        make()
        assertEquals(emptyList<String>(), said.toList())
        assertTrue(log.read().toString(), log.read().last().endsWith("Stopped: Kokoro turned off or removed"))
    }

    @Test
    fun anEditionDeletedWhileItsPodcastIsMadeLeavesNothingBehind() {
        inUse()
        val id = edition("Thursday", knots, lagos)
        request(id)
        afterLine = { if (it == "Then a teacher counted.") runBlocking { editions.delete(id); store.delete(id) } }
        make()

        assertNull(store.voice(id))
        assertFalse(File(store.dir, id.toString()).exists())
        assertTrue(store.waiting().isEmpty())
        assertFalse(said.contains("Rest of World"))
    }

    @Test
    fun aThrottledPhoneKeepsPiecesOnWorkNotOnlyOnAudio() {
        inUse()
        // Far more audio than this page holds, so only the work bound can cut a piece.
        pieceSeconds = 1000.0
        pieceWorkSeconds = 0.000001
        val id = edition("Thursday", knots, lagos)
        request(id)
        make()

        assertTrue(store.finished(id))
        assertTrue("the work bound should have cut the page into pieces", store.pieces(id, 0).size > 1)
    }

    @Test
    fun aCoolPhoneIsNotCutByTheWorkBound() {
        inUse()
        pieceSeconds = 1000.0
        pieceWorkSeconds = 1000.0
        val id = edition("Thursday", knots, lagos)
        request(id)
        make()

        assertTrue(store.finished(id))
        assertEquals(1, store.pieces(id, 0).size)
    }

    @Test
    fun stoppingKeepsWhatsMadeLeavesItUnfinishedAndMakeTheRestCarriesOn() {
        inUse()
        pieceSeconds = 0.1
        val id = edition("Thursday", knots, lagos)
        request(id)
        // Stopped between sentences of the first article, not at its end.
        afterLine = { if (it == "Nobody knew.") podcasts.stop(id) }
        make()

        assertFalse(said.contains("Then a teacher counted."))
        assertTrue(store.pieces(id, 0).isNotEmpty())
        assertFalse(store.made(id, 0))
        assertFalse(store.finished(id))
        assertTrue(store.waiting().isEmpty())

        afterLine = {}
        request(id)
        make()
        assertTrue(store.finished(id))
        assertEquals("Then a teacher counted.", said[said.indexOf("Nobody knew.") + 1])
    }

    @Test
    fun stoppingOneEditionMovesOnToTheNextWaiting() {
        inUse()
        val older = edition("Wednesday", lagos)
        val newer = edition("Thursday", knots)
        request(older)
        request(newer)
        afterLine = { if (it == "Quanta") podcasts.stop(newer) }
        make()

        assertFalse(store.finished(newer))
        assertTrue(store.finished(older))
    }

    @Test
    fun deletedAndAskedForAgainMidSentenceItsMadeAfreshAndWhole() {
        inUse()
        pieceSeconds = 0.1
        val id = edition("Thursday", knots, lagos)
        request(id)
        afterLine = {
            if (it == "Nobody knew." && said.count { line -> line == it } == 1) {
                podcasts.delete(id)
                request(id)
            }
        }
        make()

        assertTrue(store.finished(id))
        assertTrue((0..2).all { store.made(id, it) })
        // The first article from its first line: nothing of the deleted one's run kept in it.
        assertEquals(0, store.pieces(id, 0).first().firstLine)
        assertEquals(5, store.pieces(id, 0).sumOf { it.starts.size })
    }

    @Test
    fun aDeletedPodcastFreesItsSpaceAndCanBeMadeAgain() {
        inUse()
        val id = edition("Thursday", knots)
        request(id)
        make()
        assertTrue(store.bytes(id) > 0)

        podcasts.delete(id)
        assertEquals(0L, store.bytes(id))
        assertNull(store.voice(id))
        request(id)
        make()
        assertTrue(store.finished(id))
    }

    @Test
    fun aPodcastWhoseBookIsGoneIsDropped() {
        inUse()
        val id = edition("Thursday", lagos)
        request(id)
        runBlocking { editions.pruneFiles(keep = 0) }
        make()

        assertTrue(said.isEmpty())
        assertTrue(store.waiting().isEmpty())
        assertNull(store.voice(id))
    }

    @Test
    fun aPageKokoroCantSayIsLeftToThePhonesVoice() {
        inUse()
        val id = edition("Thursday", knots, lagos)
        request(id)
        afterLine = { if (it == "Then a teacher counted.") throw IllegalStateException("bad text") }
        make()

        assertTrue(store.finished(id))
        assertTrue(store.live(id, 0))
        assertTrue(store.pieces(id, 0).isEmpty())
        assertTrue(store.made(id, 1))
    }

    @Test
    fun aLongPageStoppedPartWayCarriesOnFromTheLastPieceKept() {
        inUse()
        // A piece a line, as if each line were two minutes long.
        pieceSeconds = 0.001
        val id = edition("Thursday", knots)
        request(id)
        val job = Job()
        var makingSeen: Long? = null
        afterLine = {
            makingSeen = store.making.value
            if (it == "Then a teacher counted.") job.cancel()
        }
        runBlocking { runCatching { withContext(job) { maker.makeAll() } } }
        // The line under way when it stopped is finished and kept too.
        assertEquals(listOf(0, 1, 2, 3), store.pieces(id, 0).map { it.firstLine })
        assertFalse(store.made(id, 0))
        // Four of its five lines: the edition page fills its article that far.
        assertEquals(0.8, store.share(id, 0), 0.001)
        assertEquals(id, makingSeen)
        assertNull(store.making.value)

        afterLine = {}
        said.clear()
        make()
        assertTrue(store.made(id, 0))
        assertEquals("It took a week.", said.first())
        assertEquals((0..4).toList(), store.pieces(id, 0).map { it.firstLine })
        // The new paragraph's breath is at the start of its piece.
        assertEquals(0.35, store.pieces(id, 0)[4].starts.single(), 0.001)
    }

    @Test
    fun aLineThatTookTheAppDownTwiceLeavesItsPageToThePhonesVoice() {
        inUse()
        val id = edition("Thursday", knots, lagos)
        request(id)
        // Two runs died in Kokoro's native code saying the fourth line.
        store.saying(id, 0, 3, 2)
        make()

        assertTrue(store.live(id, 0))
        assertFalse(said.contains("Then a teacher counted."))
        assertTrue(store.made(id, 1))
        assertTrue(store.finished(id))
    }

    /**
     * The marker says which line was in flight when the process ended, not that the line ended
     * it. Two memory kills on the same line would otherwise read the page to the phone's voice
     * for good.
     */
    @Test
    fun aLineAndroidTookTheAppOnIsntBlamedForIt() {
        inUse()
        val id = edition("Thursday", knots)
        request(id)
        // Twice the process has ended saying the fourth line, both times out of memory.
        store.saying(id, 0, 3, 2)
        exit = endedWith(ApplicationExitInfo.REASON_LOW_MEMORY, "the phone was out of memory", crash = false)
        make()

        assertFalse("the page shouldn't go to the phone's voice", store.live(id, 0))
        assertTrue(store.made(id, 0))
        assertTrue(said.contains("Then a teacher counted."))
    }

    /** When the app did fall over on it, the line is still given up on as before. */
    @Test
    fun aLineTheAppFellOverOnIsStillGivenUpOn() {
        inUse()
        val id = edition("Thursday", knots)
        request(id)
        store.saying(id, 0, 3, 2)
        exit = endedWith(ApplicationExitInfo.REASON_CRASH_NATIVE, "native crash", crash = true)
        make()

        assertTrue(store.live(id, 0))
        assertFalse(said.contains("Then a teacher counted."))
    }

    /** What Android records, read back as the app does, for the maker to judge. */
    private fun endedAsAndroidSays(reason: Int, status: Int = 0, at: Long = System.currentTimeMillis() + 60_000): LastExit {
        val info = ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder()
            .setProcessName(app.packageName).setReason(reason).setStatus(status).setTimestamp(at).build()
        shadowOf(app.getSystemService(ActivityManager::class.java)).addApplicationExitInfo(info)
        return ProcessDeaths.last(app)!!
    }

    /**
     * The app never ends itself: native code calling exit() mid-line did. Not counted, the line
     * took the app down on every run, all morning, and nothing after it was made.
     */
    @Test
    fun aLineTheAppEndedItselfOnIsCountedAgainstIt() {
        inUse()
        val id = edition("Thursday", knots)
        request(id)
        // The first death on the fourth line, which no earlier death counted against.
        store.saying(id, 0, 3, 1)
        exit = endedAsAndroidSays(ApplicationExitInfo.REASON_EXIT_SELF, status = 255)
        var marked: Pair<Int, Int>? = null
        afterLine = { if (it == "Then a teacher counted.") marked = store.deaths(id, 0) }
        make()

        assertEquals("a death there now would be its second", 3 to 2, marked)
        val line = log.read().single { it.contains("page 0: from line") }
        assertTrue(line, line.endsWith("line 3 took the app down once (ended itself (exit code 255)); it has 23 characters, all plain ASCII"))
    }

    /** Past the limit the page goes to the phone's voice, as for a crash, and the run moves on. */
    @Test
    fun aLineTheAppEndedItselfOnTwiceLeavesItsPageAndTheRunGoesOn() {
        inUse()
        val id = edition("Thursday", knots, lagos)
        request(id)
        store.saying(id, 0, 3, 2)
        exit = endedAsAndroidSays(ApplicationExitInfo.REASON_EXIT_SELF, status = 255)
        make()

        assertTrue(store.live(id, 0))
        assertFalse(said.contains("Then a teacher counted."))
        assertTrue(store.made(id, 1))
        assertTrue(store.finished(id))
        assertTrue(log.read().toString(), log.read().any { it.endsWith("Page 0 left to the phone's voice: line 3 took the app down twice (ended itself (exit code 255))") })
    }

    /** Exit code 0 is an orderly exit: nothing against the line. */
    @Test
    fun aLineTheAppExitedCleanlyOnIsntBlamedForIt() {
        inUse()
        val id = edition("Thursday", knots)
        request(id)
        store.saying(id, 0, 3, 2)
        exit = endedAsAndroidSays(ApplicationExitInfo.REASON_EXIT_SELF, status = 0)
        make()

        assertTrue(store.made(id, 0))
        assertTrue(log.read().any { it.endsWith("line 3 was in flight when the app ended (ended itself (exit code 0)); not counted against it") })
    }

    /**
     * Android's last record can be another process's, from before the line began (the app opened
     * and closed since, say): it says nothing of this death, so it can't excuse the line.
     */
    @Test
    fun aRecordFromBeforeTheLineBeganIsntThisDeaths() {
        inUse()
        val id = edition("Thursday", knots)
        request(id)
        store.saying(id, 0, 3, 2, at = 5_000)
        exit = endedAsAndroidSays(ApplicationExitInfo.REASON_LOW_MEMORY, at = 4_000)
        make()

        assertTrue(store.live(id, 0))
        assertTrue(log.read().toString(), log.read().any { it.endsWith("line 3 took the app down twice (Android's last record is older than the line)") })
    }

    /** The reader swiping the app away mid-line says nothing about the line. */
    @Test
    fun aLineTheReaderClosedTheAppOnIsntBlamedForIt() {
        inUse()
        val id = edition("Thursday", knots)
        request(id)
        store.saying(id, 0, 3, 2)
        exit = endedAsAndroidSays(ApplicationExitInfo.REASON_USER_REQUESTED)
        make()

        assertFalse(store.live(id, 0))
        assertTrue(store.made(id, 0))
        assertTrue(log.read().any { it.endsWith("line 3 was in flight when the app ended (the reader closed it); not counted against it") })
    }

    /** What the log says of a line, so a line that keeps failing can be looked into: never its words. */
    @Test
    fun aLinesShapeIsItsLengthAndItsUnusualCharacters() {
        assertEquals("5 characters, all plain ASCII", PodcastMaker.shape("A cat"))
        assertEquals("10 characters, beyond plain ASCII: U+2019 U+00A0", PodcastMaker.shape("It’s here’"))
        assertEquals("1 character, beyond plain ASCII: U+0009", PodcastMaker.shape("\t"))
        assertTrue(PodcastMaker.shape((0x3b1..0x3c9).joinToString("") { it.toChar().toString() }).endsWith("U+03BC …"))
    }

    /**
     * Android takes encoders back from apps in the background. The piece in it is lost, but the
     * page isn't at fault: the run stops as at a stop, and the page isn't counted as failing.
     */
    @Test
    fun anEncoderAndroidTookBackStopsTheRunWithoutCountingAgainstThePage() {
        inUse()
        pieceSeconds = 0.001
        val id = edition("Thursday", knots, lagos)
        request(id)
        encoderLostOn = "Then a teacher counted."
        repeat(PodcastMaker.FAILURES + 1) {
            assertTrue(runCatching { make() }.exceptionOrNull() is EncoderLost)
        }

        assertFalse("not given up on", store.settled(id, 0))
        // The pieces before it were kept, a line each.
        assertEquals(listOf(0, 1, 2), store.pieces(id, 0).map { it.firstLine })
        assertTrue(log.read().toString(), log.read().any { it.endsWith("Page 0: the encoder was lost (reclaimed: java.lang.IllegalStateException); resumes at line 3; not counted against the page (1 of ${PodcastMaker.ENCODER_LOSSES})") })
        assertTrue(log.read().none { it.contains("failed (") })

        encoderLostOn = null
        make()
        assertTrue(store.made(id, 0))
        assertTrue(store.finished(id))
    }

    /** Lost as a whole piece is kept, every line of it is made again: from the piece's first line. */
    @Test
    fun anEncoderLostAsAPieceIsKeptResumesAtThePiecesFirstLine() {
        inUse()
        val id = edition("Thursday", knots)
        request(id)
        encoderLostOnClose = true
        assertTrue(runCatching { make() }.exceptionOrNull() is EncoderLost)

        assertTrue(store.pieces(id, 0).isEmpty())
        assertTrue(log.read().toString(), log.read().any { it.contains("Page 0: the encoder was lost (reclaimed: ") && it.contains("resumes at line 0;") })
        assertFalse(store.settled(id, 0))
    }

    /** Refused as a piece is opened, nothing of the line is in it: it's said again. */
    @Test
    fun anEncoderRefusedAsAPieceOpensResumesAtThatLine() {
        inUse()
        pieceSeconds = 0.001
        val id = edition("Thursday", knots)
        request(id)
        encoderRefusedOn = "Then a teacher counted."
        assertTrue(runCatching { make() }.exceptionOrNull() is EncoderLost)

        assertEquals(listOf(0, 1, 2), store.pieces(id, 0).map { it.firstLine })
        assertTrue(log.read().any { it.contains("the encoder was lost (transient: ") && it.contains("resumes at line 3;") })
    }

    /**
     * Only losses with nothing kept between count toward giving up: a page that keeps getting
     * further, the encoder lost now and then, is made in the end.
     */
    @Test
    fun keepingAPieceForgivesTheLossesBeforeIt() {
        inUse()
        pieceSeconds = 0.001
        val id = edition("Thursday", knots, lagos)
        request(id)
        encoderLostOn = "Quanta"
        repeat(PodcastMaker.ENCODER_LOSSES) { assertTrue(runCatching { make() }.exceptionOrNull() is EncoderLost) }
        // A run keeps pieces of the page before the next loss: not the eleventh in a row.
        encoderLostOn = "Then a teacher counted."
        assertTrue(runCatching { make() }.exceptionOrNull() is EncoderLost)

        assertTrue(log.read().toString(), log.read().last { it.contains("the encoder was lost") }.endsWith("(1 of ${PodcastMaker.ENCODER_LOSSES})"))
        assertFalse(store.settled(id, 0))
    }

    /**
     * Lost on a clip, after the pages: the run stops to try again, rather than finish the edition
     * without the clip, for good.
     */
    @Test
    fun anEncoderLostOnAClipStopsTheRunAndTheEditionIsntFinishedWithoutIt() {
        inUse()
        val id = edition("Thursday", knots)
        request(id)
        around = listOf("Now the episode itself.")
        encoderLostOn = "Now the episode itself."
        val lost = runCatching { make() }.exceptionOrNull()
        assertTrue("$lost ${log.read()}", lost is EncoderLost)
        assertFalse(store.finished(id))
        assertNull(store.clip(id, "Now the episode itself."))

        encoderLostOn = null
        make()
        assertTrue(store.finished(id))
        assertTrue(store.clip(id, "Now the episode itself.") != null)
    }

    /** Lost on one page time after time, it's taken for a fault after all, or it would be tried for good. */
    @Test
    fun anEncoderLostOnOnePageTooOftenCountsAsThePageFailing() {
        inUse()
        val id = edition("Thursday", knots, lagos)
        request(id)
        encoderLostOn = "Then a teacher counted."
        repeat(PodcastMaker.ENCODER_LOSSES) { assertTrue(runCatching { make() }.exceptionOrNull() is EncoderLost) }
        repeat(PodcastMaker.FAILURES - 1) { assertTrue(runCatching { make() }.exceptionOrNull() is PodcastMaker.PageFailed) }
        make()

        assertTrue(store.live(id, 0))
        assertTrue(store.made(id, 1))
    }

    private fun endedWith(reason: Int, name: String, crash: Boolean) =
        LastExit(reason = reason, name = name, rssKb = 0, pssKb = 0, atMs = System.currentTimeMillis() + 60_000, crash = crash, abnormal = true)

    /**
     * The arm is the edition's, not the run's: a podcast is made over many runs and heat carries
     * between them, so an edition made half on two threads and half on four measures neither.
     */
    @Test
    fun anEditionIsMadeOnOneThreadCountThroughout() {
        inUse()
        threadsFor = { KokoroTrial.FEWER }
        val id = edition("Thursday", knots, lagos)
        request(id)
        make()

        assertTrue(store.finished(id))
        assertEquals(listOf(KokoroTrial.FEWER), threadsUsed.distinct())
        assertTrue(log.read().any { it.contains("Kokoro loaded (Heart, 2 threads)") })
    }

    @Test
    fun anotherEditionsCountReloadsKokoro() {
        inUse()
        val first = edition("Thursday", knots)
        val second = edition("Friday", lagos)
        threadsFor = { if (it == first) KokoroTrial.FEWER else KOKORO_THREADS }
        request(first)
        request(second)
        make()

        // Newest edition first, so the second one's arm is the one Kokoro loads with first.
        assertEquals(listOf(KOKORO_THREADS, KokoroTrial.FEWER), threadsUsed)
    }

    @Test
    fun dyingOnceIsntTakenForACrash() {
        inUse()
        val id = edition("Thursday", knots)
        request(id)
        // Killed once (swiped away, say) saying the fourth line.
        store.saying(id, 0, 3, 1)
        make()

        assertTrue(store.made(id, 0))
        assertEquals(-1 to 0, store.deaths(id, 0))
    }

    @Test
    fun dyingTwiceAtDifferentLinesIsntACrash() {
        inUse()
        pieceSeconds = 0.001
        val id = edition("Thursday", knots)
        request(id)
        // Died once on the second line; the next run gets past it and dies on the fourth.
        store.saying(id, 0, 1, 1)
        val job = Job()
        afterLine = { if (it == "Counting Knots") job.cancel() }
        runBlocking { runCatching { withContext(job) { maker.makeAll() } } }
        store.saying(id, 0, 3, 1)
        afterLine = {}
        make()

        assertTrue(store.made(id, 0))
    }

    @Test
    fun aPageTheEncoderKeepsFailingOnIsGivenUpAfterAFewRuns() {
        inUse()
        val id = edition("Thursday", knots, lagos)
        request(id)
        encoderBrokenOn = "Quanta"
        repeat(PodcastMaker.FAILURES - 1) { assertTrue(runCatching { make() }.exceptionOrNull() is PodcastMaker.PageFailed) }
        assertFalse(store.settled(id, 0))
        make()

        assertTrue(store.live(id, 0))
        assertTrue(store.made(id, 1))
        assertTrue(store.finished(id))
    }

    @Test
    fun aPieceKokoroMadeNoSoundForIsStillKept() {
        inUse()
        // A piece a line, ending on a line of only symbols, which Kokoro makes nothing of.
        pieceSeconds = 0.001
        silentFor = "* * *"
        val id = edition("Thursday", knots.copy(bodyHtml = "<p>The end. * * *</p>"))
        request(id)
        make()

        assertTrue(store.made(id, 0))
        assertEquals(listOf("The end.", "* * *"), said.subList(2, 4))
        assertEquals(4, store.pieces(id, 0).size)
    }

    @Test
    fun aFullDiskStopsTheMakingWithoutLeavingPagesToThePhonesVoice() {
        inUse()
        val id = edition("Thursday", knots, lagos)
        request(id)
        diskFull = true
        val failed = runCatching { make() }.exceptionOrNull()
        assertTrue(failed is java.io.IOException)
        assertFalse(store.settled(id, 0))
        assertFalse(store.finished(id))
        assertTrue("no half-written piece is left", store.dir.list()!!.none { it.endsWith(".part") })

        diskFull = false
        make()
        assertTrue(store.made(id, 0))
        assertTrue(store.finished(id))
    }

    @Test
    fun oneKokoroAtATime() {
        inUse()
        val id = edition("Thursday", knots, lagos)
        request(id)
        slow = true
        runBlocking(kotlinx.coroutines.Dispatchers.Default) {
            val runs = List(2) { async { maker.makeAll() } }
            runs.forEach { it.await() }
        }
        assertEquals(1, mostLoaded.get())
        assertTrue(store.finished(id))
    }

    @Test
    fun aVoiceLeftUnwrittenIsWrittenWhenAskedAgain() {
        inUse()
        val id = edition("Thursday", lagos)
        File(store.dir, "$id").mkdirs()
        File(store.dir, "$id/voice").writeText("")
        request(id)
        assertEquals(PodcastVoice.HEART, store.voice(id))
    }

    @Test
    fun onlyEnglishIsKokoros() {
        assertTrue(PodcastMaker.english(null))
        assertTrue(PodcastMaker.english("en-GB"))
        assertTrue(PodcastMaker.english("EN"))
        assertFalse(PodcastMaker.english("fr"))
        assertFalse(PodcastMaker.english("ja-JP"))
    }

    /** An article of [sentences] five-second sentences. */
    private fun long(sentences: Int) = knots.copy(bodyHtml = "<p>" + (1..sentences).joinToString(" ") { "${"x".repeat(498)}$it." } + "</p>")

    @Test
    fun aPodcastTeachesThePaceItWasMadeAtOverAllItsRuns() {
        inUse()
        // Ten minutes of speech, made at 1.5× where the check guessed 1.2×, in two runs: Android
        // stops each after 10 minutes.
        val id = edition("Thursday", long(125))
        request(id)
        val job = Job()
        afterLine = { if (said.size == 60) job.cancel() }
        pieceSeconds = 60.0
        runBlocking { runCatching { withContext(job) { maker.makeAll() } } }
        assertFalse(runBlocking { settings.current() }.podcastPaceMeasured)
        afterLine = {}
        make()

        val s = runBlocking { settings.current() }
        assertEquals(1.5f, s.podcastPace!!, 0.02f)
        assertTrue(s.podcastPaceMeasured)

        // The next, at 1.1×, moves it halfway there. Another article: the same one's audio would be reused, made at no pace.
        paceNow = 1.1
        request(edition("Friday", long(125).copy(title = "Counting Knots Again")))
        make()
        assertEquals(1.3f, runBlocking { settings.current() }.podcastPace!!, 0.02f)
    }

    @Test
    fun aShortRunTeachesNothing() {
        inUse()
        request(edition("Thursday", knots))
        make()
        val s = runBlocking { settings.current() }
        assertEquals(1.2f, s.podcastPace!!, 0.001f)
        assertFalse(s.podcastPaceMeasured)
    }

    private companion object {
        const val RATE = 1000
    }
}

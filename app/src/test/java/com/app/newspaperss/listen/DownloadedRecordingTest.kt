package com.app.newspaperss.listen

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.app.newspaperss.testutil.FakeSpeaker
import com.app.newspaperss.testutil.TestApp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File

/** Listen playing a recording from its download where it has one, and from the web where it hasn't. */
@RunWith(AndroidJUnit4::class)
@Config(application = TestApp::class)
class DownloadedRecordingTest {
    @get:Rule val tmp = TemporaryFolder()

    private val store by lazy { RecordingStore(File(tmp.root, "recordings")) }

    /** Page 0 of any edition: a heading of two lines, then four lines of body, a quarter of the 100-second recording each. */
    private val reading = Reading("https://cdn.example/reading.mp3", 100, own = false, bodyLine = 2, starts = listOf(0.0, 0.25, 0.5, 0.75))

    private val choices = object : ReadingChoices {
        override fun voiceInstead(editionId: Long, page: Int) = false
        override fun setVoiceInstead(editionId: Long, page: Int, instead: Boolean) {}
    }

    /** A speaker over the store, with what it played, heard and handed back to the voice. */
    private inner class Playing {
        val voice = FakeSpeaker()
        val played = mutableListOf<Triple<String, Long, Float>>()
        val heard = mutableListOf<String>()
        val restarted = mutableListOf<LineId>()
        val logged = mutableListOf<String>()
        val audio = object : ReadingAudio {
            override var listener: ReadingAudio.Listener? = null
            override fun play(url: String, fromMs: Long, speed: Float) { played += Triple(url, fromMs, speed) }
            override fun stop() {}
            override fun release() {}
        }
        val speaker = ReadingSpeaker(voice, audio, { _, p -> reading.takeIf { p == 0 } }, choices, logged::add, downloaded = store::file).also {
            it.restart = { line -> restarted += line }
            it.listener = object : Speaker.Listener {
                override fun onStart(id: String) { heard += "start ${LineId.parse(id)!!.line}" }
                override fun onDone(id: String) { heard += "done ${LineId.parse(id)!!.line}" }
                override fun onError(id: String) { heard += "error ${LineId.parse(id)!!.line}" }
            }
        }
    }

    private fun id(edition: Long, line: Int) = LineId(1, edition, 0, line, 6).toString()

    /** [bytes] kept as [edition]'s whole download of the recording. */
    private fun download(edition: Long, bytes: Int = 1_000): File = kotlinx.coroutines.runBlocking {
        store.open(edition) { true }
        store.part(edition, reading.url).writeBytes(ByteArray(bytes))
        assertTrue(store.keep(edition, reading.url))
        store.file(edition, reading.url)!!
    }

    @Test
    fun aDownloadedRecordingPlaysFromItsFileAndAnotherEditionsFromTheWeb() {
        val file = download(7)
        val p = Playing()

        p.speaker.speak(id(7, 3), "Line three.", null, 1f, flush = true)
        assertEquals("no connection is needed for it", Triple(Uri.fromFile(file).toString(), 25_000L, 1f), p.played.last())
        assertTrue(p.logged.toString(), p.logged.last().contains("https://cdn.example/reading.mp3, downloaded, at 25s"))

        // The same recording in an edition that hasn't got it: each edition has its own.
        p.speaker.speak(id(8, 3), "Line three.", null, 1f, flush = true)
        assertEquals(Triple(reading.url, 25_000L, 1f), p.played.last())
    }

    /** Still arriving, a recording has no file Listen would play: half of one would end as if it were over. */
    @Test
    fun aRecordingStillArrivingIsStreamedUntilItsAllHere() = kotlinx.coroutines.runBlocking {
        store.open(7) { true }
        store.part(7, reading.url).writeBytes(ByteArray(500))
        val p = Playing()

        p.speaker.speak(id(7, 3), "Line three.", null, 1f, flush = true)
        assertEquals(reading.url, p.played.last().first)

        // The rest arrives: from the next play, the file.
        assertTrue(store.keep(7, reading.url))
        p.speaker.speak(id(7, 4), "Line four.", null, 1f, flush = true)
        assertEquals(Uri.fromFile(store.file(7, reading.url)!!).toString(), p.played.last().first)
    }

    /**
     * Announced, followed line by line, paused and played on, tapped, sped up and heard to its
     * end: a download does at each step what the stream does, at the same places in the recording.
     */
    @Test
    fun aDownloadIsFollowedPausedAndResumedExactlyAsTheStreamIs() {
        download(7)
        fun listenTo(edition: Long): Playing = Playing().apply {
            speaker.speak(id(edition, 2), "Dear friends,", null, 1f, flush = true)
            voice.sayNext()
            audio.listener!!.onPosition(30_000, 100_000)
            speaker.pause()
            speaker.speak(id(edition, 3), "Line three.", null, 1f, flush = true)
            audio.listener!!.onPosition(52_000, 100_000)
            speaker.speak(id(edition, 5), "Line five.", null, 1.5f, flush = true)
            audio.listener!!.onEnded()
        }

        val downloaded = listenTo(7)
        val streamed = listenTo(8)

        assertTrue(downloaded.played.all { it.first.startsWith("file:") })
        assertTrue(streamed.played.all { it.first == reading.url })
        assertEquals("from the start, on from the pause at 0:30, from the tapped line at 1:15", listOf(0L to 1f, 30_000L to 1f, 75_000L to 1.5f), streamed.played.map { it.second to it.third })
        assertEquals(streamed.played.map { it.second to it.third }, downloaded.played.map { it.second to it.third })
        // Line 3 twice: reached before the pause, and where it played on from.
        assertEquals(listOf("start 2", "start 3", "start 3", "start 4", "start 5", "done 5"), streamed.heard)
        assertEquals(streamed.heard, downloaded.heard)
    }

    /** What a server sent under the recording's address may not have been it. The web gets a try before the voice does. */
    @Test
    fun aDownloadThatWontPlayIsStreamedFromWhereItGotAndNotPlayedAgain() {
        download(7)
        val p = Playing()
        p.speaker.speak(id(7, 3), "Line three.", null, 1f, flush = true)
        p.audio.listener!!.onPosition(40_000, 100_000)

        p.audio.listener!!.onError("ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED")

        assertEquals(Triple(reading.url, 40_000L, 1f), p.played.last())
        assertTrue("the voice hasn't taken over", p.restarted.isEmpty())
        assertTrue(p.logged.toString(), p.logged.any { "download failed (ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED); from the web instead" in it })

        // Played again, it's the web's from the start.
        p.speaker.speak(id(7, 2), "Dear friends,", null, 1f, flush = true)
        p.voice.sayNext()
        assertEquals(reading.url, p.played.last().first)

        // The web fails too: the voice reads on, as for any recording that won't play.
        p.audio.listener!!.onError("offline")
        assertEquals(1, p.restarted.size)
    }
}

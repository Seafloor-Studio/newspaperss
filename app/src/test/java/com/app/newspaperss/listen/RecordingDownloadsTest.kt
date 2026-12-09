package com.app.newspaperss.listen

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.app.newspaperss.core.episodes.EpisodeKind
import com.app.newspaperss.core.epub.EditionArticle
import com.app.newspaperss.core.epub.EditionDoc
import com.app.newspaperss.core.epub.EpubWriter
import com.app.newspaperss.core.net.OkHttpHttpClient
import com.app.newspaperss.data.ArticleEntity
import com.app.newspaperss.data.EditionArticleEntity
import com.app.newspaperss.data.EditionEntity
import com.app.newspaperss.data.EditionRepository
import com.app.newspaperss.data.EditionStatus
import com.app.newspaperss.data.SourceEntity
import com.app.newspaperss.settings.DownloadRecordings
import com.app.newspaperss.settings.Recordings
import com.app.newspaperss.settings.SettingsStore
import com.app.newspaperss.testutil.DbRule
import com.app.newspaperss.testutil.TestApp
import com.app.newspaperss.testutil.TestDataStores
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.TimeUnit

/**
 * The recordings Listen plays, downloaded for the editions that still have their book, from a
 * real server over the app's own HTTP client, into a real database's editions.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = TestApp::class)
class RecordingDownloadsTest {
    @get:Rule val dbRule = DbRule()
    @get:Rule val tmp = TemporaryFolder()
    @get:Rule val stores = TestDataStores()

    private val db = dbRule.db
    private val server = MockWebServer().apply { start() }
    private val editionsDir by lazy { tmp.newFolder("editions") }
    private val store by lazy { RecordingStore(File(tmp.root, "recordings")) }
    private val settings by lazy { SettingsStore(stores.preferences("s")) }
    // As AppContainer has it: an edition's downloads go when its book does.
    private val repo by lazy { EditionRepository(db, editionsDir, onFileGone = { store.delete(it) }) }
    private val logged = mutableListOf<String>()
    private val scheduled = mutableListOf<Pair<Boolean, Boolean>>()
    private var stopped = 0
    private var free = Long.MAX_VALUE

    private val narration = ByteArray(120_000) { (it * 3).toByte() }
    private val episode = ByteArray(200_000) { (it * 5).toByte() }

    /** What the server answers each path with; anything else is a 404. */
    private val answers = mutableMapOf<String, (RecordedRequest) -> MockResponse>()
    private val requests = mutableListOf<RecordedRequest>()

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                synchronized(requests) { requests += request }
                return answers[request.url.encodedPath]?.invoke(request) ?: MockResponse.Builder().code(404).build()
            }
        }
        serve("/narration.mp3", narration)
        serve("/episode.mp3", episode)
    }

    @After fun stop() = server.close()

    private fun audio(bytes: ByteArray) = MockResponse.Builder().body(okio.Buffer().write(bytes)).addHeader("Content-Type", "audio/mpeg")

    private fun serve(path: String, bytes: ByteArray) {
        answers[path] = { audio(bytes).build() }
    }

    private fun asked(path: String) = synchronized(requests) { requests.count { it.url.encodedPath == path } }

    private fun url(path: String) = server.url(path).toString()

    private fun downloads(maxBytes: Long = RecordingDownloads.MAX_BYTES) = RecordingDownloads(
        repo, db, OkHttpHttpClient(), store, settings, log = { synchronized(logged) { logged += it } }, freeBytes = { free }, maxBytes = maxBytes,
        schedule = { mobileData, replace -> scheduled += mobileData to replace }, cancel = { stopped++ },
    )

    private var made = 0

    /**
     * An edition with its book: a narrated article, whose recording plays in its place, and an
     * episode's notes, whose episode plays after the edition. Each newer than the last.
     */
    private fun edition(narrationAt: String = url("/narration.mp3"), episodeAt: String = url("/episode.mp3")): Long = runBlocking {
        val n = ++made
        // 1,600 words, ten minutes read aloud: a 640-second recording is a reading of it.
        val narrated = EditionArticle(
            title = "The night train returns", sourceTitle = "The Example Letter", url = "https://example.com/night-train-$n",
            bodyHtml = "<p>" + List(160) { (1..10).joinToString(" ") { "word" } + "." }.joinToString(" ") + "</p>", minutes = 8.0,
        )
        val notes = EditionArticle(
            title = "Episode 12: The ferry planner", sourceTitle = "The Example Show", url = "https://example.com/12-$n",
            bodyHtml = "<p>This week we talk to a ferry planner.</p>", minutes = 1.0,
        )
        FileOutputStream(File(editionsDir, "e$n.epub")).use {
            EpubWriter.write(EditionDoc("Edition $n", LocalDate.of(2026, 10, n), "urn:uuid:5b1f3c8e-0000-4000-8000-00000000010$n", listOf(narrated, notes)), it)
        }
        val source = db.sources().insert(SourceEntity(url = "https://example.com/feed-$n", title = "Example"))
        val narratedId = db.articles().insertIgnoring(
            ArticleEntity(sourceId = source, guid = "n", url = narrated.url, title = narrated.title, episodeKind = EpisodeKind.ARTICLE, audioUrl = narrationAt, audioSeconds = 640),
        )
        val notesId = db.articles().insertIgnoring(
            ArticleEntity(sourceId = source, guid = "12", url = notes.url, title = notes.title, episodeKind = EpisodeKind.NOTES, audioUrl = episodeAt, audioSeconds = 2_280),
        )
        val id = db.editions().insert(
            EditionEntity(title = "Edition $n", createdAt = Instant.parse("2026-10-01T06:00:00Z").plusSeconds(86_400L * n), status = EditionStatus.DELIVERED, fileName = "e$n.epub", articleCount = 2, minutes = 9.0),
        )
        db.editions().insertArticles(
            listOf(
                EditionArticleEntity(editionId = id, articleId = narratedId, position = 0, title = narrated.title, sourceTitle = narrated.sourceTitle, minutes = narrated.minutes),
                EditionArticleEntity(editionId = id, articleId = notesId, position = 1, title = notes.title, sourceTitle = notes.sourceTitle, minutes = notes.minutes),
            ),
        )
        id
    }

    private fun choose(which: DownloadRecordings, mobileData: Boolean = false) = runBlocking {
        settings.update { it.copy(downloadRecordings = which, downloadOnMobileData = mobileData) }
    }

    /** Everything the store holds for an edition, by kind of file. */
    private fun kinds(editionId: Long) = File(store.dir, editionId.toString()).list().orEmpty().map { it.substringAfterLast('.') }.sorted()

    @Test
    fun anEditionsRecordingsAreDownloadedBothThoseInAnArticlesPlaceAndThoseAfterIt() = runBlocking {
        val id = edition()

        assertFalse("nothing to try again", downloads().run())

        assertArrayEquals(narration, store.file(id, url("/narration.mp3"))!!.readBytes())
        assertArrayEquals(episode, store.file(id, url("/episode.mp3"))!!.readBytes())
        assertEquals(320_000L, store.bytes())
        // A second run has nothing to fetch.
        downloads().run()
        assertEquals(1, asked("/narration.mp3"))
        assertEquals(1, asked("/episode.mp3"))
    }

    @Test
    fun onlyThoseThatReplaceAnArticleWhenThatsTheChoice() = runBlocking {
        val id = edition()
        choose(DownloadRecordings.REPLACING)

        downloads().run()

        assertNotNull(store.file(id, url("/narration.mp3")))
        assertNull("the episode after the edition is left to the web", store.file(id, url("/episode.mp3")))
        assertEquals(0, asked("/episode.mp3"))

        // Back to All: an edition that still has its book catches up.
        choose(DownloadRecordings.ALL)
        downloads().run()
        assertNotNull(store.file(id, url("/episode.mp3")))
        assertEquals("what was here isn't fetched again", 1, asked("/narration.mp3"))
    }

    @Test
    fun neverDownloadsNothingAndKeepsWhatIsHere() = runBlocking {
        val first = edition()
        downloads().run()
        choose(DownloadRecordings.NEVER)
        val second = edition(narrationAt = url("/second.mp3"), episodeAt = url("/second-episode.mp3"))
        serve("/second.mp3", narration)
        serve("/second-episode.mp3", episode)

        downloads().run()

        assertEquals(0, asked("/second.mp3") + asked("/second-episode.mp3"))
        assertNull(store.file(second, url("/second.mp3")))
        assertNotNull("what was downloaded stays, to be played, until its edition goes", store.file(first, url("/narration.mp3")))
    }

    /** A kind unticked in Settings isn't played, so isn't downloaded: found as Listen finds them. */
    @Test
    fun aRecordingListenWontPlayIsntDownloaded() = runBlocking {
        val id = edition()
        settings.update { it.copy(recordings = Recordings(readings = false)) }

        downloads().run()

        assertEquals(0, asked("/narration.mp3"))
        assertNotNull(store.file(id, url("/episode.mp3")))
    }

    @Test
    fun askingQueuesTheWorkForTheConnectionChosenAndNeverStopsIt() = runBlocking {
        val downloads = downloads()
        downloads.request()
        assertEquals("Wi-Fi only by default, behind a run already there", listOf(false to false), scheduled)

        choose(DownloadRecordings.ALL, mobileData = true)
        downloads.request(changed = true)
        assertEquals("any connection, in place of the run waiting for Wi-Fi", true to true, scheduled.last())

        choose(DownloadRecordings.NEVER, mobileData = true)
        downloads.request(changed = true)
        assertEquals("nothing new is queued", 2, scheduled.size)
        assertEquals(1, stopped)
    }

    /**
     * A connection that drops part way leaves no file Listen would play, and the next run asks
     * for the rest only, by the name the server gave the file.
     */
    @Test
    fun aDownloadThatStopsPartWayIsNotPlayedAndCarriesOn() = runBlocking {
        val id = edition()
        answers["/episode.mp3"] = { request ->
            when (val range = request.headers["Range"]) {
                null -> audio(episode).addHeader("ETag", "\"v1\"").onResponseBody(SocketEffect.CloseSocket()).build()
                else -> {
                    val from = range.removePrefix("bytes=").removeSuffix("-").toInt()
                    MockResponse.Builder().code(206).addHeader("Content-Range", "bytes $from-${episode.size - 1}/${episode.size}").addHeader("ETag", "\"v1\"")
                        .body(okio.Buffer().write(episode.copyOfRange(from, episode.size))).build()
                }
            }
        }

        assertTrue("worth another try", downloads().run())

        assertNull("half an episode isn't one Listen plays", store.file(id, url("/episode.mp3")))
        val arrived = store.part(id, url("/episode.mp3")).length()
        assertTrue("$arrived", arrived in 1 until episode.size)
        assertNotNull("the other recording isn't held up", store.file(id, url("/narration.mp3")))

        assertFalse(downloads().run())

        assertArrayEquals(episode, store.file(id, url("/episode.mp3"))!!.readBytes())
        val second = synchronized(requests) { requests.last { it.url.encodedPath == "/episode.mp3" } }
        assertEquals("bytes=$arrived-", second.headers["Range"])
        assertEquals("\"v1\"", second.headers["If-Range"])
        assertEquals("nothing but the two recordings is left", listOf("audio", "audio"), kinds(id))
    }

    @Test
    fun aRecordingThatIsGoneOrIsntAudioIsLeftToTheWebAndNotAskedForAgain() = runBlocking {
        val id = edition(narrationAt = url("/gone.mp3"), episodeAt = url("/sign-in"))
        answers["/sign-in"] = { MockResponse.Builder().body("<html>Subscribers only</html>").addHeader("Content-Type", "text/html; charset=utf-8").build() }

        assertFalse("neither is worth another try", downloads().run())
        downloads().run()

        assertEquals(1, asked("/gone.mp3"))
        assertEquals(1, asked("/sign-in"))
        assertNull(store.file(id, url("/gone.mp3")))
        assertNull(store.file(id, url("/sign-in")))
        assertEquals("the server answered 404", store.skipped(id, url("/gone.mp3")))
        assertEquals("not audio (text/html)", store.skipped(id, url("/sign-in")))
        assertEquals("nothing of either is kept", 0L, store.bytes())
    }

    /** A feed can name anything as a post's audio: a file on the phone, another app's content. */
    @Test
    fun anAddressThatIsntOnTheWebIsNeverFetched() = runBlocking {
        val secret = tmp.newFile("secret.txt").apply { writeText("private") }
        val id = edition(narrationAt = "file://${secret.path}", episodeAt = "content://com.example.provider/episode")

        assertFalse(downloads().run())

        assertEquals(0L, store.bytes())
        assertEquals("not a web address", store.skipped(id, "file://${secret.path}"))
        assertEquals("not a web address", store.skipped(id, "content://com.example.provider/episode"))
        assertEquals(0, synchronized(requests) { requests.size })
    }

    @Test
    fun aRecordingOverTheMostOneMayTakeIsLeftToTheWebWhetherOrNotTheServerSaysItsSize() = runBlocking {
        val id = edition(episodeAt = url("/endless.mp3"))
        answers["/endless.mp3"] = { MockResponse.Builder().chunkedBody(okio.Buffer().write(episode), 8_192).addHeader("Content-Type", "audio/mpeg").build() }

        assertFalse(downloads(maxBytes = 150_000).run())

        assertNotNull("120 KB fits", store.file(id, url("/narration.mp3")))
        assertNull(store.file(id, url("/endless.mp3")))
        assertEquals("what arrived of it is gone", listOf("audio", "skip"), kinds(id))
        assertEquals(120_000L, store.bytes())
    }

    /** A server that's out is tried a few times, over a few runs, and then left alone. */
    @Test
    fun aServerThatKeepsFailingIsGivenUpOn() = runBlocking {
        val id = edition(episodeAt = url("/broken.mp3"))
        answers["/broken.mp3"] = { MockResponse.Builder().code(503).build() }

        val again = (1..RecordingDownloads.MAX_TRIES + 2).map { downloads().run() }

        assertEquals("another try after each failure, then none", List(RecordingDownloads.MAX_TRIES) { true } + listOf(false, false), again)
        assertEquals(RecordingDownloads.MAX_TRIES, asked("/broken.mp3"))
        assertEquals("failed ${RecordingDownloads.MAX_TRIES} times", store.skipped(id, url("/broken.mp3")))
    }

    @Test
    fun withoutRoomNothingIsDownloadedUntilThereIs() = runBlocking {
        val id = edition()
        // Room for the narration over what's kept spare, not for the episode too.
        free = RecordingDownloads.SPARE + 150_000

        assertFalse("not a failure to try again in a few minutes", downloads().run())

        assertNotNull(store.file(id, url("/narration.mp3")))
        assertNull(store.file(id, url("/episode.mp3")))
        assertEquals("nothing half-written on a full phone", listOf("audio"), kinds(id).filter { it != "tries" })
        assertNull("nor is it given up on", store.skipped(id, url("/episode.mp3")))

        free = Long.MAX_VALUE
        downloads().run()
        assertNotNull(store.file(id, url("/episode.mp3")))
    }

    @Test
    fun aPrunedOrDeletedEditionLosesItsDownloadsAndOnlyItsOwn() = runBlocking {
        // All three play the same episode; each has its own narration.
        val ids = (1..3).map { n ->
            serve("/narration-$n.mp3", narration)
            edition(narrationAt = url("/narration-$n.mp3"))
        }
        downloads().run()
        assertEquals("the episode they share is fetched once", 1, asked("/episode.mp3"))
        assertEquals("and takes its space once", (episode.size + 3 * narration.size).toLong(), store.bytes())
        ids.forEach { assertNotNull(store.file(it, url("/episode.mp3"))) }

        // The oldest's book goes as old books do.
        repo.pruneFiles(keep = 2)

        assertEquals(emptyList<String>(), kinds(ids[0]))
        assertNull(store.file(ids[0], url("/episode.mp3")))
        ids.drop(1).forEachIndexed { i, id ->
            assertArrayEquals("edition ${i + 2} keeps the episode it shared", episode, store.file(id, url("/episode.mp3"))!!.readBytes())
            assertNotNull(store.file(id, url("/narration-${i + 2}.mp3")))
        }

        repo.delete(ids[2])

        assertNull(store.file(ids[2], url("/episode.mp3")))
        assertArrayEquals(episode, store.file(ids[1], url("/episode.mp3"))!!.readBytes())
        assertEquals(listOf(ids[1]), store.editions())
    }

    /** The book goes while its episode is still arriving: what arrives after that is dropped. */
    @Test
    fun anEditionDeletedWhileItsRecordingArrivesLeavesNothingBehind() = runBlocking {
        val id = edition()
        answers["/episode.mp3"] = {
            runBlocking { repo.delete(id) }
            audio(episode).build()
        }

        assertFalse(downloads().run())

        assertFalse("no folder for an edition that's gone", File(store.dir, id.toString()).exists())
        assertEquals(0L, store.bytes())
    }

    /** An app that died between a book going and its downloads leaves them: the next run clears them. */
    @Test
    fun downloadsWhoseEditionHasNoBookAreClearedByTheNextRun() = runBlocking {
        val id = edition()
        downloads().run()
        File(editionsDir, "e1.epub").delete()
        db.editions().clearFile(id)

        downloads().run()

        assertEquals(emptyList<Long>(), store.editions())
    }

    @Test
    fun deletingThemAllFreesTheSpaceAndTheyArentDownloadedAgain() = runBlocking {
        val first = edition()
        val downloads = downloads()
        downloads.run()

        downloads.deleteAll()

        assertEquals(0L, store.bytes())
        assertNull(store.file(first, url("/narration.mp3")))
        // The next run, as after the next edition is made.
        serve("/later.mp3", narration)
        val later = edition(narrationAt = url("/later.mp3"), episodeAt = url("/later.mp3"))
        downloads.run()
        assertNull("the reader deleted it", store.file(first, url("/narration.mp3")))
        assertEquals(1, asked("/narration.mp3"))
        assertNotNull("an edition made since has its own", store.file(later, url("/later.mp3")))
    }

    /** A connection that drops after the first [sent] bytes of the episode, which the server names [etag]. */
    private fun cutShort(etag: String, sent: Int = episode.size) =
        audio(episode.copyOf(sent)).addHeader("ETag", etag).onResponseBody(SocketEffect.CloseSocket()).build()

    /**
     * The second try is answered with the rest of another version of the episode, a different
     * length under the same name (other adverts): it isn't joined to the start of the first.
     */
    @Test
    fun theRestOfADifferentFileIsNotJoinedToWhatArrived() = runBlocking {
        val id = edition()
        val other = ByteArray(260_000) { 9 }
        answers["/episode.mp3"] = { request ->
            val range = request.headers["Range"]
            when {
                asked("/episode.mp3") == 1 -> cutShort("\"v1\"")
                range != null -> {
                    val from = range.removePrefix("bytes=").removeSuffix("-").toInt()
                    MockResponse.Builder().code(206).addHeader("Content-Range", "bytes $from-${other.size - 1}/${other.size}").addHeader("ETag", "\"v1\"")
                        .body(okio.Buffer().write(other.copyOfRange(from, other.size))).build()
                }
                else -> audio(other).build()
            }
        }
        assertTrue(downloads().run())
        assertTrue(store.part(id, url("/episode.mp3")).length() > 0)

        assertTrue("worth another try, from its start", downloads().run())

        assertNull(store.file(id, url("/episode.mp3")))
        assertFalse("what had arrived is thrown away", store.part(id, url("/episode.mp3")).exists())
        assertFalse(downloads().run())
        assertNull("all of it is asked for", synchronized(requests) { requests.last() }.headers["Range"])
        assertArrayEquals(other, store.file(id, url("/episode.mp3"))!!.readBytes())
    }

    /**
     * A server whose name for the file is a weak one, or only a date, gives nothing to carry on
     * by: each try starts over, and counts, so a file that never arrives whole is given up on.
     */
    @Test
    fun aFileThatCantBeCarriedOnIsStartedOverAndGivenUpOnInTheEnd() = runBlocking {
        val id = edition()
        // A little more arrives each time, as on a connection that lasts a little longer.
        answers["/episode.mp3"] = {
            cutShort("W/\"v1\"", sent = 150_000 + 10_000 * asked("/episode.mp3")).newBuilder().addHeader("Last-Modified", "Wed, 21 Oct 2026 07:28:00 GMT").build()
        }

        val again = (1..RecordingDownloads.MAX_TRIES + 1).map { downloads().run() }

        assertEquals(List(RecordingDownloads.MAX_TRIES) { true } + false, again)
        assertEquals(RecordingDownloads.MAX_TRIES, asked("/episode.mp3"))
        synchronized(requests) { requests.forEach { assertNull("never asked for the rest of it", it.headers["Range"]) } }
        assertEquals("failed ${RecordingDownloads.MAX_TRIES} times", store.skipped(id, url("/episode.mp3")))
        assertEquals(narration.size.toLong(), store.bytes())
    }

    /** Deleted by hand while an episode arrives: the rest of it isn't fetched into a file that's gone. */
    @Test
    fun deletingThemAllStopsTheOneArriving() = runBlocking {
        val id = edition()
        // Twelve seconds' worth: a download that carried on to its end would be seen to.
        answers["/episode.mp3"] = { audio(episode).throttleBody(16_384, 1, TimeUnit.SECONDS).build() }
        val downloads = downloads()
        val run = async(Dispatchers.IO) { downloads.run() }
        withTimeout(30_000) { while (store.part(id, url("/episode.mp3")).length() == 0L) delay(10) }

        downloads.deleteAll()

        assertFalse("nothing to try again", run.await())
        assertEquals(0L, store.bytes())
        assertFalse(store.has(id))
        val log = synchronized(logged) { logged.toList() }
        assertTrue("$log", log.any { "stopped" in it })
        assertTrue("it was fetched to its end: $log", log.none { "arrived after" in it })
    }

    /** Half an episode no longer wanted would take its space for as long as its edition is kept. */
    @Test
    fun whatHadArrivedOfARecordingNoLongerWantedGoes() = runBlocking {
        val id = edition()
        answers["/episode.mp3"] = { cutShort("\"v1\"") }
        assertTrue(downloads().run())
        assertTrue(store.bytes() > narration.size)

        choose(DownloadRecordings.REPLACING)
        downloads().run()

        assertEquals("only the narration, whole", listOf("audio"), kinds(id))
        assertEquals(narration.size.toLong(), store.bytes())

        // And when the reader turns downloading off with one part way.
        choose(DownloadRecordings.ALL)
        assertTrue(downloads().run())
        assertTrue(store.bytes() > narration.size)
        choose(DownloadRecordings.NEVER)

        downloads().request(changed = true)

        assertEquals("what's whole stays, to be played", listOf("audio"), kinds(id))
    }

    @Test
    fun whatAServerCallsAudio() {
        listOf(
            null, "", "audio/mpeg", "audio/mp4; codecs=mp4a", "AUDIO/X-M4A", "video/mp4", "application/octet-stream", "binary/octet-stream", "application/ogg",
            "application/binary", "application/force-download", "application/x-download", "application/mp3", "text/plain",
        ).forEach { assertTrue("$it", RecordingDownloads.isAudio(it)) }
        listOf(
            "text/html", "text/html; charset=utf-8", "application/xhtml+xml", "application/json", "application/problem+json", "image/png", "application/xml", "text/xml",
            "application/rss+xml", "audio/x-mpegurl", "application/vnd.apple.mpegurl", "audio/x-scpls",
        ).forEach { assertFalse(it, RecordingDownloads.isAudio(it)) }
    }
}

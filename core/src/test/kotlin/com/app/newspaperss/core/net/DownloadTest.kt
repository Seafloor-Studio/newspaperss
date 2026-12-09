package com.app.newspaperss.core.net

import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.SocketEffect
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** [OkHttpHttpClient.download]: a file of any size written to disk, from servers that can't be trusted. */
class DownloadTest {
    @get:Rule val tmp = TemporaryFolder()
    private val server = MockWebServer()
    private val http = OkHttpHttpClient()
    private val episode = ByteArray(300_000) { (it * 7).toByte() }
    private val into by lazy { File(tmp.root, "episode.part") }

    @Before fun start() = server.start()
    @After fun stop() = server.close()

    private fun audio(body: ByteArray = episode) = MockResponse.Builder().body(okio.Buffer().write(body)).addHeader("Content-Type", "audio/mpeg")

    /** A podcast host's address is usually a tracker's, which redirects to the file. */
    @Test
    fun theFileIsWrittenThroughARedirectAndTheServersWordsForItPassedOn() = runTest {
        server.enqueue(MockResponse.Builder().code(302).addHeader("Location", "/files/episode.mp3").build())
        server.enqueue(audio().addHeader("ETag", "\"v1\"").build())
        var head: DownloadHead? = null

        val result = http.download(server.url("/track/episode.mp3").toString(), into, maxBytes = 1_000_000) { head = it; true }

        assertTrue(result.saved)
        assertArrayEquals(episode, into.readBytes())
        assertEquals("audio/mpeg", head!!.contentType)
        assertEquals(300_000L, head!!.length)
        assertEquals("its length and its name for these exact bytes", "300000 \"v1\"", head!!.validator)
        server.takeRequest()
        val asked = server.takeRequest()
        assertEquals("/files/episode.mp3", asked.url.encodedPath)
        assertNull("nothing here yet: all of it is asked for", asked.headers["Range"])
        assertEquals("gzipped, the rest of a file couldn't be asked for by its bytes", "identity", asked.headers["Accept-Encoding"])
    }

    @Test
    fun aFileThatStoppedPartWayIsCarriedOnFromWhatArrived() = runTest {
        // Spaced out or not, as servers write it.
        for (range in listOf("bytes 100000-299999/300000", "bytes 100000-299999 / 300000")) {
            into.writeBytes(episode.copyOf(100_000))
            server.enqueue(
                MockResponse.Builder().code(206).addHeader("Content-Range", range)
                    .body(okio.Buffer().write(episode.copyOfRange(100_000, 300_000))).build(),
            )
            var head: DownloadHead? = null

            val result = http.download(server.url("/episode.mp3").toString(), into, validator = "300000 \"v1\"", maxBytes = 1_000_000) { head = it; true }

            assertTrue(range, result.saved)
            assertArrayEquals(episode, into.readBytes())
            assertEquals("still to carry on by, if this try stops too", "300000 \"v1\"", head!!.validator)
            val asked = server.takeRequest()
            assertEquals("bytes=100000-", asked.headers["Range"])
            assertEquals("only if it's still the same file", "\"v1\"", asked.headers["If-Range"])
        }
    }

    /**
     * A date, or a weak name, is the same for versions of an episode with other adverts in it:
     * the rest of one would be joined to the start of another. Neither is carried on by.
     */
    @Test
    fun onlyAnExactNameForTheBytesIsCarriedOnBy() = runTest {
        for (header in listOf("Last-Modified" to "Wed, 21 Oct 2026 07:28:00 GMT", "ETag" to "W/\"v1\"")) {
            server.enqueue(audio().addHeader(header.first, header.second).build())
            var head: DownloadHead? = null

            http.download(server.url("/episode.mp3").toString(), into, maxBytes = 1_000_000) { head = it; true }

            assertNull(header.first, head!!.validator)
        }
    }

    /** The server sends the whole of a file that changed, or ignores ranges: what arrived before isn't part of it. */
    @Test
    fun aFileSentWholeAfterAllReplacesWhatArrived() = runTest {
        into.writeBytes(ByteArray(100_000) { 1 })
        server.enqueue(audio().build())

        assertTrue(http.download(server.url("/episode.mp3").toString(), into, validator = "300000 \"v1\"", maxBytes = 1_000_000).saved)

        assertArrayEquals(episode, into.readBytes())
    }

    /** Without the server's word for the file, bytes from an earlier try can't be known to be the same file's. */
    @Test
    fun withoutAValidatorWhatArrivedBeforeIsNotBuiltOn() = runTest {
        into.writeBytes(ByteArray(100_000) { 1 })
        server.enqueue(audio().build())

        assertTrue(http.download(server.url("/episode.mp3").toString(), into, maxBytes = 1_000_000).saved)

        assertNull(server.takeRequest().headers["Range"])
        assertArrayEquals(episode, into.readBytes())
    }

    /** From the wrong place, of a file of another length, or not saying: none is the rest of the file here. */
    @Test
    fun aPartThatIsntTheRestOfThisFileIsNotJoinedToIt() = runTest {
        for (range in listOf("bytes 0-199999/300000", "bytes 100000-349999/350000", "bytes 100000-299999/*", null)) {
            into.writeBytes(episode.copyOf(100_000))
            server.enqueue(
                MockResponse.Builder().code(206).apply { if (range != null) addHeader("Content-Range", range) }
                    .body(okio.Buffer().write(episode.copyOfRange(100_000, 300_000))).build(),
            )

            val result = http.download(server.url("/episode.mp3").toString(), into, validator = "300000 \"v1\"", maxBytes = 1_000_000)

            assertFalse("$range", result.saved)
            assertTrue("$range: asked for again the same way, it would be answered the same way", result.startOver)
            assertArrayEquals("nothing was added", episode.copyOf(100_000), into.readBytes())
        }
    }

    /** Asked not to, some servers pack the file all the same: those bytes aren't the recording. */
    @Test
    fun aFileSentPackedIsNotSavedAsTheFile() = runTest {
        server.enqueue(audio(ByteArray(5_000) { 31 }).addHeader("Content-Encoding", "gzip").build())

        val result = http.download(server.url("/episode.mp3").toString(), into, maxBytes = 1_000_000)

        assertFalse(result.saved)
        assertTrue(result.startOver)
        assertFalse(into.exists())
    }

    /** A stray label some object stores leave on the file's own bytes isn't packing. */
    @Test
    fun aFileLabelledWithACodingThatPacksNothingIsSaved() = runTest {
        server.enqueue(audio(ByteArray(5_000) { 31 }).addHeader("Content-Encoding", "aws-chunked").build())

        val result = http.download(server.url("/episode.mp3").toString(), into, maxBytes = 1_000_000)

        assertTrue(result.saved)
        assertEquals(5_000L, into.length())
    }

    @Test
    fun aFileOverTheLimitIsRefusedBeforeAnyOfItIsWritten() = runTest {
        server.enqueue(audio().build())

        val result = http.download(server.url("/episode.mp3").toString(), into, maxBytes = 299_999)

        assertTrue(result.tooLarge)
        assertFalse(result.saved)
        assertFalse(into.exists())
    }

    /** No size given, as a server streaming a file of any length: it's stopped at the limit. */
    @Test
    fun aFileOfNoStatedSizeIsStoppedAtTheLimit() = runTest {
        server.enqueue(MockResponse.Builder().chunkedBody(okio.Buffer().write(episode), 8_192).addHeader("Content-Type", "audio/mpeg").build())
        var head: DownloadHead? = null

        val result = http.download(server.url("/endless.mp3").toString(), into, maxBytes = 100_000) { head = it; true }

        assertNull(head!!.length)
        assertTrue(result.tooLarge)
        assertFalse(result.saved)
        assertTrue("never past the limit on disk", into.length() <= 100_000)
    }

    @Test
    fun aFileTheCallerRefusesIsNotWritten() = runTest {
        server.enqueue(MockResponse.Builder().body("<html>Sign in to listen</html>").addHeader("Content-Type", "text/html").build())

        val result = http.download(server.url("/episode.mp3").toString(), into, maxBytes = 1_000_000) { it.contentType?.startsWith("audio/") == true }

        assertFalse(result.saved)
        assertFalse(result.tooLarge)
        assertEquals(200, result.code)
        assertFalse(into.exists())
    }

    @Test
    fun anErrorStatusIsAnAnswerAndItsPageIsNotWritten() = runTest {
        server.enqueue(MockResponse.Builder().code(404).body("Not here").build())

        val result = http.download(server.url("/gone.mp3").toString(), into, maxBytes = 1_000_000)

        assertEquals(404, result.code)
        assertFalse(result.saved)
        assertFalse(into.exists())
    }

    /** A connection that drops part way throws, so nothing takes the file for whole; what arrived stays to carry on from. */
    @Test
    fun aBodyCutShortThrows() = runTest {
        server.enqueue(audio().onResponseBody(SocketEffect.CloseSocket()).build())
        try {
            http.download(server.url("/episode.mp3").toString(), into, maxBytes = 1_000_000)
            fail("half a file was taken for the whole")
        } catch (e: IOException) {
            assertTrue(into.length() < episode.size)
        }
    }

    @Test
    fun onlyTheWebIsFetched() = runTest {
        val secret = tmp.newFile("secret.txt").apply { writeText("private") }
        for (address in listOf("file://${secret.path}", "content://com.example/episode", "ftp://example.com/episode.mp3", "javascript:alert(1)")) {
            try {
                http.download(address, into, maxBytes = 1_000_000)
                fail("$address was fetched")
            } catch (e: IOException) {
                assertFalse(into.exists())
            }
        }
        assertEquals(0, server.requestCount)
    }

    /** The file is deleted as it arrives (its edition went): the rest isn't fetched into a file nobody can reach. */
    @Test
    fun aFileDeletedWhileItArrivesStopsArriving() = runBlocking {
        // Twenty seconds' worth: a download that carried on would be seen to.
        server.enqueue(audio().throttleBody(16_384, 1, TimeUnit.SECONDS).build())
        val download = async(Dispatchers.IO) { runCatching { http.download(server.url("/slow.mp3").toString(), into, maxBytes = 1_000_000) } }
        withTimeout(30_000) { while (into.length() == 0L) delay(10) }

        assertTrue(into.delete())

        val ended = download.await()
        assertTrue("it went on to the end: ${ended.getOrNull()?.saved}", ended.exceptionOrNull() is IOException)
        assertFalse("and nothing brought the file back", into.exists())
    }

    /** Stopped work mustn't sit out a slow server: the read blocked on the network ends at once. */
    @Test
    fun aCancelledDownloadStopsNowAndKeepsWhatArrived() = runBlocking {
        server.enqueue(audio().throttleBody(16_384, 200, TimeUnit.MILLISECONDS).build())
        val download = async(Dispatchers.IO) { http.download(server.url("/slow.mp3").toString(), into, maxBytes = 1_000_000) }
        withTimeout(30_000) { while (into.length() == 0L) delay(10) }
        val started = System.nanoTime()

        download.cancelAndJoin()

        assertTrue("it waited the download out", System.nanoTime() - started < TimeUnit.SECONDS.toNanos(3))
        assertTrue(download.isCancelled)
        assertTrue(into.length() in 1 until episode.size)
    }
}

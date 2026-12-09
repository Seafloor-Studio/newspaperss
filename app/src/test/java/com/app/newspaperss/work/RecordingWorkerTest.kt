package com.app.newspaperss.work

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import com.app.newspaperss.core.episodes.EpisodeKind
import com.app.newspaperss.data.SourceRepository
import com.app.newspaperss.edition.BuildResult
import com.app.newspaperss.settings.DownloadRecordings
import com.app.newspaperss.testutil.TestApp
import com.app.newspaperss.testutil.idleUntilYielding
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The work that downloads Listen's recordings, in the app as it's put together: queued once an edition is made, for the connection chosen. */
@RunWith(AndroidJUnit4::class)
@Config(application = TestApp::class)
class RecordingWorkerTest {
    private val app = ApplicationProvider.getApplicationContext<TestApp>()
    private val container get() = app.container
    private val episode = ByteArray(50_000) { (it * 11).toByte() }
    private val episodeAt = "https://example.com/audio/12.mp3"

    @Before fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(app, Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        // The real queue, which the app's other tests leave out.
        app.downloadRecordings = { mobileData, replace -> RecordingWorker.enqueue(app, mobileData, replace) }
    }

    private fun queued() = WorkManager.getInstance(app).getWorkInfosForUniqueWork(RecordingWorker.UNIQUE).get()

    private fun waiting() = queued().filter { it.state == WorkInfo.State.ENQUEUED }

    private suspend fun work() = TestListenableWorkerBuilder<RecordingWorker>(app).build().doWork()

    /** Makes an edition from a show's feed: one post, its episode's notes, with the episode as its audio. */
    private suspend fun makeAnEdition(): Long {
        SourceRepository(container.db).addFeed("https://example.com/feed", "The Example Show")
        app.http.page(
            "https://example.com/feed",
            """<rss version="2.0"><channel><title>The Example Show</title><link>https://example.com/</link>
               <item><title>Episode 12: The ferry planner</title><link>https://example.com/12</link><guid>12</guid>
               <description>This week we talk to a ferry planner about timetables, tides and the boats that keep islands joined.</description>
               <enclosure url="$episodeAt" type="audio/mpeg" length="50000"/></item></channel></rss>""",
        )
        app.http.files[episodeAt] = "audio/mpeg" to episode
        val built = container.editionRun.run(scheduled = false) as BuildResult.Built
        // What the episode detector makes of the post isn't this test's business: notes, whose episode plays after the edition.
        container.db.articles().setEpisodeKind(container.db.editions().articleIds(built.editionId).let { container.db.articles().byIds(it) }.single().sourceId, "12", EpisodeKind.NOTES)
        return built.editionId
    }

    @Test
    fun anEditionsRecordingsAreDownloadedOnceItsMadeOnWifiUnlessMobileDataIsAllowed() = runBlocking {
        val id = makeAnEdition()

        val work = waiting().single()
        assertEquals("Wi-Fi, or another connection that isn't metered", NetworkType.UNMETERED, work.constraints.requiredNetworkType)
        assertNull("not until the work runs", container.recordingStore.file(id, episodeAt))

        assertTrue(work() is ListenableWorker.Result.Success)

        assertArrayEquals(episode, container.recordingStore.file(id, episodeAt)!!.readBytes())

        // Mobile data allowed: the run waiting for Wi-Fi is replaced by one that doesn't.
        container.settings.update { it.copy(downloadOnMobileData = true) }
        container.recordingDownloads.request(changed = true)
        val now = waiting().single()
        assertNotEquals(work.id, now.id)
        assertEquals(NetworkType.CONNECTED, now.constraints.requiredNetworkType)
    }

    @Test
    fun setToNeverAWaitingRunIsStoppedAndNoneIsQueued() = runBlocking {
        app.downloadRecordings(false, false)
        assertEquals(1, waiting().size)
        container.settings.update { it.copy(downloadRecordings = DownloadRecordings.NEVER) }

        container.recordingDownloads.request(changed = true)

        assertEquals(1, app.downloadsStopped)
        // And with the real cancel, which TestApp counts instead of doing: nothing is left waiting.
        RecordingWorker.cancel(app)
        assertTrue(waiting().isEmpty())

        val id = makeAnEdition()
        assertTrue("an edition made since queues nothing", waiting().isEmpty())
        work()
        assertNull("and a run already going fetches nothing", container.recordingStore.file(id, episodeAt))
    }

    @Test
    fun anEditionDeletedInTheAppTakesItsDownloadsWithIt() = runBlocking {
        val id = makeAnEdition()
        work()
        assertTrue(container.recordingStore.has(id))

        container.editions.delete(id)

        idleUntilYielding { !container.recordingStore.has(id) }
        work()
        assertTrue("and the next run doesn't bring them back", container.recordingStore.editions().isEmpty())
    }

    /** One run waiting is enough for any number of editions: it looks for what's wanted when it runs. */
    @Test
    fun askingAgainWhileARunWaitsQueuesNoSecondRun() {
        RecordingWorker.enqueue(app, mobileData = false, replace = false)
        val first = waiting().single().id

        RecordingWorker.enqueue(app, mobileData = false, replace = false)

        assertEquals(listOf(first), queued().map { it.id })
    }

    /** A run under way may be past the edition just made: it isn't stopped, and another goes behind it. */
    @Test
    fun askedForWhileARunIsUnderWayAnotherFollowsIt() = runBlocking {
        makeAnEdition()
        val first = waiting().single().id
        val reached = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        app.http.beforeResponse = {
            if (it == episodeAt) {
                reached.complete(Unit)
                release.await()
            }
        }
        launch(Dispatchers.IO) { WorkManagerTestInitHelper.getTestDriver(app)!!.setAllConstraintsMet(first) }
        withTimeout(30_000) { reached.await() }

        RecordingWorker.enqueue(app, mobileData = false, replace = false)

        val states = queued().associate { it.id to it.state }
        assertEquals("the run under way carries on", WorkInfo.State.RUNNING, states[first])
        assertEquals("with one waiting for it to end", listOf(WorkInfo.State.BLOCKED), (states - first).values.toList())
        release.complete(Unit)
        idleUntilYielding { queued().first { it.id == first }.state == WorkInfo.State.SUCCEEDED }
    }

    @Test
    fun aRecordingWorthAnotherTryHasTheWorkRunAgainLater() = runBlocking {
        val id = makeAnEdition()
        app.http.unreachable += episodeAt

        assertTrue(work() is ListenableWorker.Result.Retry)

        app.http.unreachable -= episodeAt
        assertTrue(work() is ListenableWorker.Result.Success)
        assertArrayEquals(episode, container.recordingStore.file(id, episodeAt)!!.readBytes())
    }
}

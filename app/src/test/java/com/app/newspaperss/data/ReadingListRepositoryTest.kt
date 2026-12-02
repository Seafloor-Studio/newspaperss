package com.app.newspaperss.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.app.newspaperss.core.feed.ReadingListFile
import com.app.newspaperss.testutil.DbRule
import com.app.newspaperss.testutil.FakeHttp
import com.app.newspaperss.testutil.TestApp
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

@RunWith(AndroidJUnit4::class)
@Config(application = TestApp::class)
class ReadingListRepositoryTest {
    @get:Rule val dbRule = DbRule()
    private val db = dbRule.db
    private val untitled = mutableListOf<Long>()
    private val list = ReadingListRepository(db, onUntitled = { untitled += it })

    private suspend fun byUrl(url: String) = db.articles().allForSource(list.sourceId()).single { it.url == url }

    @Test
    fun savingTwiceKeepsOne() = runTest {
        assertTrue(list.save("https://a.example/1", "One"))
        assertFalse(list.save("https://a.example/1"))
        assertEquals(listOf("One"), list.observe().first().map { it.title })
    }

    @Test
    fun aSharedLinksTrackingComesOffAsAFeedsDoes() = runTest {
        list.save("https://news.example/post?id=3&utm_source=share&utm_medium=android", "A post")
        assertEquals("https://news.example/post?id=3", db.articles().allForSource(list.sourceId()).single().url)
    }

    @Test
    fun anImportedLinkAndTheSameLinkSharedAreOne() = runTest {
        list.import("- [ ] https://news.example/post?utm_source=newsletter")
        list.save("https://news.example/post?utm_medium=android")
        assertEquals(listOf("https://news.example/post"), db.articles().allForSource(list.sourceId()).map { it.url })
    }

    @Test
    fun everyLinkSavedIsLookedUpOnce() = runTest {
        // Titled ones too: the lookup also measures the page for its reading time.
        list.save("https://a.example/titled", "The reader's title")
        list.save("https://a.example/bare")
        list.save("https://a.example/bare")
        assertEquals(listOf(byUrl("https://a.example/titled").id, byUrl("https://a.example/bare").id), untitled)
    }

    @Test
    fun aPocketExportKeepsTitlesAndArrivesWithTheArchiveAlreadyRead() = runTest {
        val csv = "title,url,time_added,tags,status\n" +
            "\"Tides, explained\",https://a.example/tides,1712345678,,unread\n" +
            ",https://a.example/untitled,1712345000,,unread\n" +
            "Old news,https://a.example/old,1600000000,,archive\n" +
            ",https://a.example/old-untitled,1600000000,,archive\n"
        val result = list.import(csv)
        assertEquals(ReadingListRepository.Imported(ReadingListFile.Format.POCKET_CSV, added = 4, unread = 2), result)
        assertEquals("Tides, explained", byUrl("https://a.example/tides").title)
        assertEquals(ArticleState.DELIVERED, byUrl("https://a.example/old").state)
        assertEquals(setOf("https://a.example/tides", "https://a.example/untitled"), db.articles().buildCandidates().map { it.url }.toSet())
        assertEquals("only unread ones are waiting (enough to start onboarding with)", 2, list.observeWaiting().first())
        // Read ones won't be in an edition, so there's no point fetching their pages.
        assertEquals(listOf(byUrl("https://a.example/untitled").id), untitled)
    }

    /** One row over the 2 MB window Android reads a row through fails every query that loads it. */
    @Test
    fun aHugeLinkInAnImportOrAHugeSharedTitleCantMakeARowTooBigToReadBack() = runTest {
        val added = list.import("- [ ] https://a.example/${"x".repeat(3_000_000)}\n- [ ] https://a.example/fine\n").added
        assertEquals(1, added)
        list.save("https://a.example/shared", "語".repeat(1_000_000))
        val titles = db.articles().allForSource(list.sourceId()).associate { it.url to it.title.length }
        assertEquals(mapOf("https://a.example/fine" to 0, "https://a.example/shared" to RowLimits.MAX_TITLE), titles)
    }

    @Test
    fun aLinkArchivedInInstapaperIsMarkedReadHere() = runTest {
        list.save("https://a.example/1", "One")
        list.import("URL,Title,Selection,Folder,Timestamp\nhttps://a.example/1,One,,Archive,1712345678\n")
        assertTrue(db.articles().buildCandidates().isEmpty())
    }

    /** Ticked or archived where it was saved, a link was read, but not here and not sent: its row says so. */
    @Test
    fun aLinkTickedOrArchivedElsewhereIsRecordedAsReadElsewhere() = runTest {
        list.save("https://a.example/1", "Waiting here, then archived there")
        list.import("- [x] https://a.example/1\n- [x] https://a.example/2\n- [ ] https://a.example/3\n")
        suspend fun ended(n: Int) = byUrl("https://a.example/$n").let { it.state to it.ending }
        assertEquals(ArticleState.DELIVERED to ArticleEnd.READ_ELSEWHERE, ended(1))
        assertEquals(ArticleState.DELIVERED to ArticleEnd.READ_ELSEWHERE, ended(2))
        assertEquals(ArticleState.NEW to null, ended(3))
    }

    @Test
    fun importedTickedItemsDontComeBackAndExportTicksWhatWasDelivered() = runTest {
        val added = list.import("- [ ] https://a.example/1\n- [x] https://a.example/2\n- [ ] https://a.example/3\n").added
        assertEquals(3, added)
        assertEquals(setOf("https://a.example/1", "https://a.example/3"), db.articles().buildCandidates().map { it.url }.toSet())

        val one = db.articles().buildCandidates().first { it.url == "https://a.example/1" }
        db.articles().setState(listOf(one.id), ArticleState.DELIVERED)

        assertEquals(
            "- [x] https://a.example/1\n- [x] https://a.example/2\n- [ ] https://a.example/3\n",
            list.exportMarkdown(),
        )
    }

    @Test
    fun aDeliveredLinkStarredAgainIsWaitingAndUntickedInTheExport() = runTest {
        list.save("https://a.example/1")
        val saved = byUrl("https://a.example/1")
        db.articles().setDelivered(listOf(saved.id))
        assertEquals(0, list.observeWaiting().first())

        SourceRepository(db).setStarred(saved.id, true)

        assertEquals(1, list.observeWaiting().first())
        assertEquals("- [ ] https://a.example/1\n", list.exportMarkdown())
    }

    @Test
    fun aLinkTickedElsewhereIsMarkedReadOnReimport() = runTest {
        list.import("- [ ] https://a.example/1\n")
        list.import("- [x] https://a.example/1 (error 404)\n")
        assertTrue(db.articles().buildCandidates().isEmpty())
    }

    @Test
    fun savedLinksNeverExpire() = runTest {
        list.save("https://a.example/1")
        val clock = object : Clock() {
            override fun getZone() = ZoneOffset.UTC
            override fun withZone(zone: java.time.ZoneId?) = this
            override fun instant(): Instant = Instant.now().plus(Duration.ofDays(30))
        }
        FeedSync(db, FakeHttp(), clock).syncAll()
        assertEquals(1, db.articles().buildCandidates().size)
    }
}

package com.app.newspaperss.edition

import com.app.newspaperss.testutil.TestDataStores
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.app.newspaperss.data.ArticleState
import com.app.newspaperss.data.EditionEntity
import com.app.newspaperss.data.EditionRepository
import com.app.newspaperss.data.EditionStatus
import com.app.newspaperss.data.FeedSync
import com.app.newspaperss.data.SourceRepository
import com.app.newspaperss.delivery.EditionIntents
import com.app.newspaperss.notify.EditionNotifier
import com.app.newspaperss.settings.DeliveryMethod
import com.app.newspaperss.settings.SettingsStore
import com.app.newspaperss.testutil.DbRule
import com.app.newspaperss.testutil.FakeHttp
import com.app.newspaperss.testutil.TestApp
import com.app.newspaperss.testutil.rss
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File
import java.time.Instant

@RunWith(AndroidJUnit4::class)
@Config(application = TestApp::class)
class EditionRunTest {
    @get:Rule val tmp = TemporaryFolder()
    @get:Rule val stores = TestDataStores()

    @get:Rule val dbRule = DbRule()
    private val db = dbRule.db
    private val http = FakeHttp()
    private val settings by lazy { SettingsStore(stores.preferences("settings")) }
    private val editions by lazy { EditionRepository(db, tmp.newFolder("editions")) }
    private val notices = mutableListOf<String>()
    private val notifier = object : EditionNotifier {
        override fun editionReady(edition: EditionEntity, file: File, openInstead: Boolean, byEmail: Boolean) {
            notices += when {
                openInstead -> "open ${edition.title}"
                byEmail -> "email ${edition.title}"
                else -> "ready ${edition.title}"
            }
        }
        override fun editionDelivered(edition: EditionEntity, where: String) { notices += "delivered to $where" }
        override fun problem(title: String, reason: String) { notices += "problem: $reason" }
        override fun dismissFor(editionId: Long) {}
        override fun nothingNew(firstEver: Boolean) { notices += if (firstEver) "nothing yet" else "nothing new" }
    }
    private val folderErrors = mutableMapOf<String, String>()
    private var duringCopy: suspend () -> Unit = {}
    private var clock = Instant.now()
    private val saved = mutableListOf<String>()
    private val run by lazy {
        val content = ArticleContentProvider { a, _, _, _ -> ArticleContent(a.title, null, "<p>body</p>", 500) }
        EditionRun(
            settings, FeedSync(db, http), EditionBuilder(db, content, editions.editionsDir), editions,
            { file, uri, name, mime -> saved += "$uri/$name ($mime):${file.length() > 0}"; duringCopy(); folderErrors[mime] }, notifier,
            now = { clock },
            onBuilt = { id, scheduled ->
                built += id to scheduled
                if (podcastFails) throw java.io.IOException("No space left on device")
            },
        )
    }
    private val built = mutableListOf<Pair<Long, Boolean>>()
    private var podcastFails = false

    private suspend fun oneSource() {
        SourceRepository(db).addFeed("https://example.com/feed", "Blog")
        http.page("https://example.com/feed", rss("Blog", "1" to "One"))
    }

    private suspend fun status(result: BuildResult) = db.editions().byId((result as BuildResult.Built).editionId)!!.status

    /**
     * After a run, only as many editions as Settings says keep their book: 14 until the reader
     * chooses, then their number.
     */
    @Test
    fun afterARunOnlyAsManyEditionsAsSettingsSaysKeepTheirFiles() = runTest {
        val dir = editions.editionsDir
        (1..16).forEach { day ->
            File(dir, "e$day.epub").writeText("epub")
            db.editions().insert(
                EditionEntity(title = "Day $day", createdAt = Instant.parse("2026-09-01T06:00:00Z").plusSeconds(86_400L * day), status = EditionStatus.DELIVERED, fileName = "e$day.epub"),
            )
        }
        fun kept() = dir.list().orEmpty().map { it.removePrefix("e").removeSuffix(".epub").toInt() }.sorted()

        run.run(scheduled = false)
        assertEquals("the newest 14", (3..16).toList(), kept())

        settings.update { it.copy(keepEditions = 7) }
        run.run(scheduled = false)
        assertEquals("the newest 7", (10..16).toList(), kept())
        assertEquals("an older one stays in the list, without its book", null, editions.observeAll().first().first { it.title == "Day 9" }.fileName)
    }

    @Test
    fun whenEverySourceFailsItSaysSoRatherThanNothingNew() = runTest {
        SourceRepository(db).addFeed("https://example.com/feed", "Blog")  // no page: the fetch fails

        val result = run.run(scheduled = true)

        assertEquals(BuildResult.Unreachable(1), result)
        assertEquals(listOf("problem: None of your 1 source could be read. Sources shows what went wrong with each."), notices)
    }

    @Test
    fun aTimedRunThatWillBeRetriedKeepsQuietAboutUnreadableSources() = runTest {
        SourceRepository(db).addFeed("https://example.com/feed", "Blog")

        assertEquals(BuildResult.Unreachable(1), run.run(scheduled = true, finalAttempt = false))
        assertEquals(emptyList<String>(), notices)
    }

    @Test
    fun oneSourceFailingIsntAllOfThemFailing() = runTest {
        oneSource()
        SourceRepository(db).addFeed("https://example.com/other", "Other")  // fails
        settings.update { it.copy(delivery = DeliveryMethod.FOLDER, folderUri = "content://tree", folderName = "Kobo") }
        run.run(scheduled = false)

        assertEquals(BuildResult.NothingNew, run.run(scheduled = false))
    }

    @Test
    fun aBuiltEditionIsPassedOnAfterItsDelivered() = runTest {
        oneSource()
        settings.update { it.copy(delivery = DeliveryMethod.FOLDER, folderUri = "content://tree", folderName = "Kobo") }
        val result = run.run(scheduled = true) as BuildResult.Built

        // Delivered first: the podcast asked for here never holds up the paper.
        assertEquals(listOf("delivered to Kobo"), notices)
        assertEquals(listOf(result.editionId to true), built)
        // Nothing new: nothing to pass on.
        run.run(scheduled = false)
        assertEquals(1, built.size)
    }

    @Test
    fun aPodcastThatCantBeAskedForDoesntFailTheEdition() = runTest {
        oneSource()
        settings.update { it.copy(delivery = DeliveryMethod.FOLDER, folderUri = "content://tree", folderName = "Kobo") }
        podcastFails = true
        assertTrue(run.run(scheduled = true) is BuildResult.Built)
        assertEquals(listOf("delivered to Kobo"), notices)
    }

    @Test
    fun withNoSourcesAtAllThereIsNothingToReadNotAFailure() = runTest {
        assertEquals(BuildResult.NothingNew, run.run(scheduled = true))
        assertEquals(listOf("nothing yet"), notices)
    }

    @Test
    fun aTimedRunWithNothingNewSaysSoQuietly() = runTest {
        oneSource()
        settings.update { it.copy(delivery = DeliveryMethod.FOLDER, folderUri = "content://tree", folderName = "Kobo") }
        run.run(scheduled = true)

        // A timed run just after an edition came (one made by hand minutes before): that one is the news.
        assertEquals(BuildResult.NothingNew, run.run(scheduled = true))
        assertEquals(listOf("delivered to Kobo"), notices)

        clock = clock.plus(java.time.Duration.ofDays(1))
        assertEquals(BuildResult.NothingNew, run.run(scheduled = true))
        assertEquals(listOf("delivered to Kobo", "nothing new"), notices)

        // Made by hand, the reader is looking at Today already.
        assertEquals(BuildResult.NothingNew, run.run(scheduled = false))
        assertEquals(listOf("delivered to Kobo", "nothing new"), notices)
    }

    /**
     * A reader who finishes each edition on the phone and never sends one has had editions: a
     * timed run with nothing new says so, once the last is no longer recent, and never that
     * there's nothing to read yet and to add sources.
     */
    @Test
    fun anEditionFinishedOnThePhoneCountsAsOneThatWasMade() = runTest {
        oneSource()
        val first = (run.run(scheduled = true) as BuildResult.Built).editionId
        db.editions().articleIds(first).forEach { editions.toggleDone(first, it) }
        notices.clear()

        // Just after it was made and read: that one is the news.
        assertEquals(BuildResult.NothingNew, run.run(scheduled = true))
        assertEquals(emptyList<String>(), notices)

        clock = clock.plus(java.time.Duration.ofDays(1))
        assertEquals(BuildResult.NothingNew, run.run(scheduled = true))
        assertEquals(listOf("nothing new"), notices)
    }

    /** Let go since for a newer edition, itself deleted: the finished one still counts as made. */
    @Test
    fun anEditionFinishedOnThePhoneAndLetGoCountsAsOneThatWasMade() = runTest {
        oneSource()
        val first = (run.run(scheduled = true) as BuildResult.Built).editionId
        db.editions().articleIds(first).forEach { editions.toggleDone(first, it) }
        http.page("https://example.com/feed", rss("Blog", "1" to "One", "2" to "Two"))
        val second = (run.run(scheduled = true) as BuildResult.Built).editionId
        assertEquals(EditionBuilder.READ_NOTE, db.editions().byId(first)!!.error)
        // Deleted unsent, its one article goes back, and is skipped: nothing is left to make an edition of.
        val two = db.editions().articleIds(second).single()
        assertTrue(editions.delete(second))
        SourceRepository(db).skip(listOf(two))
        notices.clear()

        assertEquals(BuildResult.NothingNew, run.run(scheduled = true))
        assertEquals("the finished one was made minutes ago", emptyList<String>(), notices)

        clock = clock.plus(java.time.Duration.ofDays(1))
        assertEquals(BuildResult.NothingNew, run.run(scheduled = true))
        assertEquals(listOf("nothing new"), notices)
    }

    @Test
    fun folderDeliveryMarksTheEditionDelivered() = runTest {
        oneSource()
        settings.update { it.copy(delivery = DeliveryMethod.FOLDER, folderUri = "content://tree", folderName = "Kobo") }

        val result = run.run(scheduled = true)

        assertEquals(EditionStatus.DELIVERED, status(result))
        assertEquals(listOf("content://tree/${db.editions().byId((result as BuildResult.Built).editionId)!!.title}.epub (application/epub+zip):true"), saved)
        assertEquals(listOf("delivered to Kobo"), notices)
        assertTrue(db.articles().buildCandidates().isEmpty())
    }

    @Test
    fun aFailedFolderSaveLeavesTheEditionReadyAndSaysWhy() = runTest {
        oneSource()
        settings.update { it.copy(delivery = DeliveryMethod.FOLDER, folderUri = "content://tree") }
        folderErrors[EditionIntents.EPUB_MIME] = "no access"

        val result = run.run(scheduled = false)

        assertEquals(EditionStatus.READY, status(result))
        assertEquals(listOf("problem: no access"), notices)
    }

    /** The notification can be dismissed: the edition keeps the reason, and saving again is how it gets there. */
    @Test
    fun aFailedFolderSaveIsKeptOnTheEditionUntilSavingAgainWorks() = runTest {
        oneSource()
        settings.update { it.copy(delivery = DeliveryMethod.FOLDER, folderUri = "content://tree") }
        folderErrors[EditionIntents.EPUB_MIME] = "no access"
        val id = (run.run(scheduled = false) as BuildResult.Built).editionId
        assertEquals("no access", db.editions().byId(id)!!.folderError)

        folderErrors[EditionIntents.EPUB_MIME] = "still no access"
        assertEquals("still no access", run.saveToFolder(id))
        assertEquals("still no access", db.editions().byId(id)!!.folderError)
        assertEquals(EditionStatus.READY, db.editions().byId(id)!!.status)

        folderErrors.clear()
        assertNull(run.saveToFolder(id))
        assertEquals(EditionStatus.DELIVERED, db.editions().byId(id)!!.status)
        assertNull(db.editions().byId(id)!!.folderError)

        // Delivered, there's nothing left to save: a second tap doesn't put another book in the folder.
        val copies = saved.size
        assertNull(run.saveToFolder(id))
        assertEquals(copies, saved.size)
    }

    /**
     * Saving again while an edition is being made: that build lets this one go and takes its
     * articles before the copy ends. They're the new edition's now, and aren't marked as sent.
     */
    @Test
    fun aCopyThatEndsAfterTheEditionWasLetGoDoesntMarkItSent() = runTest {
        oneSource()
        settings.update { it.copy(delivery = DeliveryMethod.FOLDER, folderUri = "content://tree") }
        folderErrors[EditionIntents.EPUB_MIME] = "no access"
        val id = (run.run(scheduled = false) as BuildResult.Built).editionId
        folderErrors.clear()
        duringCopy = {
            db.articles().release(id)
            db.editions().update(db.editions().byId(id)!!.copy(status = EditionStatus.FAILED, error = EditionBuilder.NOT_SENT))
        }

        assertNull(run.saveToFolder(id))

        assertEquals(EditionStatus.FAILED, db.editions().byId(id)!!.status)
        assertEquals("back in line for the next edition", 1, db.articles().buildCandidates().size)
    }

    /** The reader stopped saving to a folder since: the old failure has nothing to try again. */
    @Test
    fun savingAgainDoesNothingOnceEditionsNoLongerGoToAFolder() = runTest {
        oneSource()
        settings.update { it.copy(delivery = DeliveryMethod.FOLDER, folderUri = "content://tree") }
        folderErrors[EditionIntents.EPUB_MIME] = "no access"
        val id = (run.run(scheduled = false) as BuildResult.Built).editionId
        folderErrors.clear()
        settings.update { it.copy(delivery = DeliveryMethod.SHARE) }
        val copies = saved.size

        assertNull(run.saveToFolder(id))

        assertEquals(copies, saved.size)
        assertEquals(EditionStatus.READY, db.editions().byId(id)!!.status)
    }

    @Test
    fun sharedEditionsNotifyOnlyWhenScheduled() = runTest {
        oneSource()
        run.run(scheduled = false)
        assertEquals(emptyList<String>(), notices)

        http.page("https://example.com/feed", rss("Blog", "2" to "Two"))
        run.run(scheduled = true)
        assertEquals(1, notices.size)
        assertTrue(notices.single().startsWith("ready"))
    }

    @Test
    fun aScheduledRunThatFailsIsLoud() = runTest {
        SourceRepository(db).addFeed("https://example.com/feed", "Blog")
        http.page("https://example.com/feed", rss("Blog", "1" to "One"))
        val failing = EditionRun(
            settings, FeedSync(db, http), EditionBuilder(db, { _, _, _, _ -> null }, editions.editionsDir), editions, { _, _, _, _ -> null }, notifier,
        )
        failing.run(scheduled = true)
        assertEquals(listOf("problem: None of the articles could be read."), notices)
    }

    @Test
    fun aBooxReaderIsOfferedOpenNotSend() = runTest {
        oneSource()
        settings.update { it.copy(device = com.app.newspaperss.settings.Device.BOOX) }
        run.run(scheduled = true)
        assertTrue(notices.single().startsWith("open"))
    }

    @Test
    fun aKindleEmailReaderIsOfferedAnEmailToTheirKindle() = runTest {
        oneSource()
        settings.update { it.copy(device = com.app.newspaperss.settings.Device.KINDLE, delivery = DeliveryMethod.KINDLE_EMAIL, kindleEmail = "me_1@kindle.com", mailApp = "com.example.mail") }
        run.run(scheduled = true)
        assertTrue(notices.single(), notices.single().startsWith("email"))
    }

    @Test
    fun emailDeliveryWithNoAddressFallsBackToTheShareSheet() = runTest {
        oneSource()
        settings.update { it.copy(delivery = DeliveryMethod.KINDLE_EMAIL, kindleEmail = null) }
        run.run(scheduled = true)
        assertTrue(notices.single().startsWith("ready"))
    }
}

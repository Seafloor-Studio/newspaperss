package com.app.newspaperss.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.app.newspaperss.testutil.DbRule
import com.app.newspaperss.testutil.TestApp
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(AndroidJUnit4::class)
@Config(application = TestApp::class)
class EditionFilesTest {
    @get:Rule val dbRule = DbRule()
    @get:Rule val tmp = TemporaryFolder()
    private val db = dbRule.db

    @Test
    fun onlyTheNewestEditionsKeepTheirEpubsButAnUnsentOneKeepsItsWhateverItsAge() = runTest {
        val dir = tmp.newFolder("editions")
        val gone = mutableListOf<Long>()
        val repo = EditionRepository(db, dir, onFileGone = { gone += it })
        suspend fun edition(day: Int, status: EditionStatus): Long {
            val name = "e$day.epub"
            dir.resolve(name).writeText("epub")
            return db.editions().insert(
                EditionEntity(title = "Day $day", createdAt = Instant.parse("2026-09-01T06:00:00Z").plusSeconds(86_400L * day), status = status, fileName = name),
            )
        }
        val unsent = edition(0, EditionStatus.READY)
        val oldest = edition(1, EditionStatus.DELIVERED)
        val kept = (2..4).map { edition(it, EditionStatus.DELIVERED) }

        repo.pruneFiles(keep = 3)

        assertFalse(dir.resolve("e1.epub").exists())
        assertEquals(null, db.editions().byId(oldest)!!.fileName)
        assertTrue("an unsent edition keeps its file", dir.resolve("e0.epub").exists())
        assertEquals("e0.epub", db.editions().byId(unsent)!!.fileName)
        kept.forEachIndexed { i, id -> assertEquals("e${i + 2}.epub", db.editions().byId(id)!!.fileName) }
        assertEquals("Listen lets go of the pruned book only", listOf(oldest), gone)
    }

    @Test
    fun anEditionMadeReadyAgainWhileOlderBooksAreClearedOutKeepsItsBook() = runTest {
        val dir = tmp.newFolder("editions")
        val gone = mutableListOf<Long>()
        suspend fun edition(day: Int): Long {
            dir.resolve("e$day.epub").writeText("epub")
            return db.editions().insert(
                EditionEntity(title = "Day $day", createdAt = Instant.parse("2026-09-01T06:00:00Z").plusSeconds(86_400L * day), status = EditionStatus.DELIVERED, fileName = "e$day.epub"),
            )
        }
        val oldest = edition(0)
        val older = edition(1)
        edition(2)
        // Marked as not sent after the clear-out listed what goes, before it reached this one.
        lateinit var repo: EditionRepository
        repo = EditionRepository(db, dir, onFileGone = { gone += it; runBlocking { repo.markNotSent(oldest) } })

        repo.pruneFiles(keep = 1)

        assertEquals("the one before it went", listOf(older), gone)
        assertEquals(EditionStatus.READY, db.editions().byId(oldest)!!.status)
        assertEquals("e0.epub", db.editions().byId(oldest)!!.fileName)
        assertTrue("what's ready to send has its book", dir.resolve("e0.epub").exists())
    }

    @Test
    fun deletingAnEditionTellsListenItsBookIsGone() = runTest {
        val dir = tmp.newFolder("editions")
        val gone = mutableListOf<Long>()
        val repo = EditionRepository(db, dir, onFileGone = { gone += it })
        dir.resolve("e.epub").writeText("epub")
        val id = db.editions().insert(
            EditionEntity(title = "Day", createdAt = Instant.parse("2026-09-01T06:00:00Z"), status = EditionStatus.DELIVERED, fileName = "e.epub"),
        )

        assertTrue(repo.delete(id))
        assertFalse("deleting it again", repo.delete(id))

        assertEquals(listOf(id), gone)
    }
}

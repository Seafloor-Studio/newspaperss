package com.app.newspaperss.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.app.newspaperss.testutil.DbRule
import com.app.newspaperss.testutil.TestApp
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.time.Instant

/**
 * "What the next build takes" is said once in SQL and once in Kotlin, and screens use the one
 * while the builder uses the other: an article in every state, starred and not, to hold them together.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = TestApp::class)
class WaitsForBuildTest {
    @get:Rule val dbRule = DbRule()
    private val db = dbRule.db
    private val found = Instant.parse("2026-11-28T08:00:00Z")

    @Test
    fun theQueriesAndTheScreensAgreeOnWhatTheNextBuildTakes() = runBlocking {
        val source = db.sources().insert(SourceEntity(url = "https://example.com/feed", title = "Example News"))
        for (state in ArticleState.entries) for (starred in listOf(false, true)) {
            val guid = "$state-$starred"
            db.articles().insertIgnoring(
                ArticleEntity(sourceId = source, guid = guid, url = "https://example.com/$guid", title = guid, state = state, discoveredAt = found, starredAt = found.takeIf { starred }, originId = guid),
            )
        }
        val all = db.articles().allForSource(source)
        assertEquals(ArticleState.entries.size * 2, all.size)

        assertEquals(
            all.filter { waitsForBuild(it.state, it.starredAt) }.map { it.guid }.toSet(),
            db.articles().buildCandidates().map { it.guid }.toSet(),
        )
        assertEquals(all.count { starWaits(it.state, it.starredAt) }, db.articles().observeStarredWaiting().first())
        // And what that is: a new one, or any starred one not already in an edition.
        assertEquals(
            setOf("NEW-false", "NEW-true") + (ArticleState.entries - ArticleState.IN_EDITION).map { "$it-true" },
            all.filter { waitsForBuild(it.state, it.starredAt) }.map { it.guid }.toSet(),
        )
        for (article in all) {
            assertEquals(article.guid, waitsForBuild(article.state, article.starredAt), db.articles().observeWaiting(source, article.guid).first())
        }
    }
}

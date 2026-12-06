package com.app.newspaperss.edition

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.app.newspaperss.testutil.TestApp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.time.LocalDate

/** How often a site turned the app away, for a report: counted by site and day, a week at a time. */
@RunWith(AndroidJUnit4::class)
@Config(application = TestApp::class)
class FetchTallyTest {
    @get:Rule val tmp = TemporaryFolder()
    private var today = LocalDate.of(2026, 12, 6)

    @Test
    fun aSitesFetchesAreCountedOverTheLastWeekWhateverItsAddressLooksLike() {
        val file = tmp.root.resolve("tally.json")
        val tally = FetchTally(file) { today }
        assertNull("nothing fetched yet", tally.line("https://news.example/a"))

        tally.record("https://www.news.example/2026/a.html", turnedAway = true)
        tally.record("https://news.example/2026/b.html", turnedAway = false)
        tally.record("https://NEWS.example./c", turnedAway = true)
        tally.record("https://my_site.example/a", turnedAway = true)
        tally.record("https://other.example/x", turnedAway = false)
        today = today.plusDays(6)
        tally.record("https://news.example/d", turnedAway = false)

        assertEquals("news.example, last 7 days: turned away 2 of 4 times", tally.line("https://www.news.example/later"))
        assertEquals("another site's are its own", "other.example, last 7 days: turned away 0 of 1 times", tally.line("https://other.example/y"))
        assertEquals("a name URI won't take", "my_site.example, last 7 days: turned away 1 of 1 times", tally.line("https://my_site.example/b"))
        assertEquals("kept across a restart", "news.example, last 7 days: turned away 2 of 4 times", FetchTally(file) { today }.line("https://news.example/e"))

        today = today.plusDays(1)
        assertEquals("a week on, the first day's no longer count", "news.example, last 7 days: turned away 0 of 1 times", tally.line("https://news.example/e"))
    }

    @Test
    fun oldDaysGoAndAnAddressOrFileThatWontReadIsNothingToCount() {
        val file = tmp.root.resolve("tally.json")
        val tally = FetchTally(file) { today }
        tally.record("https://news.example/a", turnedAway = true)
        today = today.plusDays(20)
        tally.record("https://news.example/b", turnedAway = false)
        assertEquals("the old day isn't kept", false, "2026-12-06" in file.readText())

        tally.record("not an address", turnedAway = true)
        assertNull(tally.line("not an address"))

        file.writeText("{ not json")
        assertNull(tally.line("https://news.example/c"))
        tally.record("https://news.example/c", turnedAway = true)
        assertEquals("news.example, last 7 days: turned away 1 of 1 times", tally.line("https://news.example/c"))
    }
}

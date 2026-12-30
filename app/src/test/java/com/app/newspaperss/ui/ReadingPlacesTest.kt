package com.app.newspaperss.ui

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.app.newspaperss.core.listen.ListenScript
import com.app.newspaperss.ui.edition.ReadingPlace
import com.app.newspaperss.ui.edition.StoredReadingPlaces
import com.app.newspaperss.ui.edition.minutesLeft
import com.app.newspaperss.ui.edition.placeAt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReadingPlacesTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()

    @Test
    fun aPlaceIsStillThereAfterTheAppIsClosedUntilItsForgotten() {
        StoredReadingPlaces(app).set(7, ReadingPlace(12, 0.5f, line = 30))
        // As the app started again finds it.
        val later = StoredReadingPlaces(app)
        assertEquals(mapOf(7L to ReadingPlace(12, 0.5f, line = 30)), later.places.value)

        later.set(7, null)
        assertEquals(emptyMap<Long, ReadingPlace>(), later.places.value)
        assertEquals(emptyMap<Long, ReadingPlace>(), StoredReadingPlaces(app).places.value)
    }

    @Test
    fun onlyTheArticlesMostRecentlyReadInAreKept() {
        var clock = 0L
        val places = StoredReadingPlaces(app) { clock++ }
        (1L..201L).forEach { places.set(it, ReadingPlace(3, 0.25f)) }
        // The first one read in again, so the second is now the oldest.
        places.set(1, ReadingPlace(4, 0.5f))
        places.set(202, ReadingPlace(3, 0.25f))
        assertEquals(200, places.places.value.size)
        assertEquals(ReadingPlace(4, 0.5f), places.places.value[1])
        assertNull(places.places.value[2])
        assertNull(places.places.value[3])
    }

    @Test
    fun howMuchIsReadGoesByTheWordsBeforeThePlace() {
        val script = ListenScript.parse("<html><body><div class=\"article-body\"><p>Ten chars.</p><p>Ten more..</p><p>And twenty of them..</p></div></body></html>")
        assertEquals(0.25f, placeAt(script, 1, atEnd = false).read, 0.001f)
        assertEquals(0.5f, placeAt(script, 2, atEnd = false).read, 0.001f)
        // The last screenful is the end of it, whichever block it starts on.
        assertEquals(ReadingPlace(1, 1f, line = 1), placeAt(script, 1, atEnd = true))
    }

    /** A transcript's line with no timings is a guess: not a place to open the article at. */
    @Test
    fun aGuessedLineIsNoPlace() = kotlinx.coroutines.runBlocking {
        val script = ListenScript.parse("<html><body><div class=\"article-body\"><p>One.</p><p>Two.</p><p>Three.</p></div></body></html>")
        val places = StoredReadingPlaces(app)
        val voice = com.app.newspaperss.listen.ListenState(editionId = 1, at = com.app.newspaperss.listen.ListenPosition(0, 2), script = script, playing = true)
        com.app.newspaperss.ui.edition.followTheVoice(kotlinx.coroutines.flow.flowOf(voice, voice.copy(at = com.app.newspaperss.listen.ListenPosition(0, 1))), places, guessed = { _, at -> at.line >= 2 }) { _, _ -> 7L }
        assertEquals(mapOf(7L to ReadingPlace(1, 4f / 14, line = 1)), places.places.value)
    }

    @Test
    fun aRowSaysTheMinutesLeftOnceThatsFewerThanTheWhole() {
        assertEquals("13 min left of 24 min", minutesLeft(24.0, ReadingPlace(40, 0.45f)))
        // Nothing read to the minute: the row says its length, as before it was opened.
        assertNull(minutesLeft(24.0, ReadingPlace(2, 0.01f)))
        assertNull(minutesLeft(1.0, ReadingPlace(2, 0.6f)))
        // Never "0 min left" of something still unfinished.
        assertEquals("1 min left of 24 min", minutesLeft(24.0, ReadingPlace(90, 1f)))
        assertNull(minutesLeft(24.0, null))
    }
}

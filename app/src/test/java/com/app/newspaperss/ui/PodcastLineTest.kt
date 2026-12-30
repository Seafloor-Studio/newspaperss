package com.app.newspaperss.ui

import com.app.newspaperss.testutil.TestDataStores
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.app.newspaperss.listen.PodcastStore
import com.app.newspaperss.listen.Podcasts
import com.app.newspaperss.settings.ListenVoice
import com.app.newspaperss.settings.PodcastVoice
import com.app.newspaperss.settings.SettingsStore
import com.app.newspaperss.testutil.TestApp
import com.app.newspaperss.testutil.idleUntil
import com.app.newspaperss.testutil.kokoroInstall
import com.app.newspaperss.ui.listen.PodcastLine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** Under Listen on the edition page: how much of the podcast is made, or making one. */
@RunWith(AndroidJUnit4::class)
@Config(application = TestApp::class)
class PodcastLineTest {
    @get:Rule(order = 0) val tmp = TemporaryFolder()
    @get:Rule(order = 2) val stores = TestDataStores()
    @get:Rule(order = 1) val compose = createComposeRule()

    private val settings by lazy { SettingsStore(stores.preferences("s")) }
    private val store by lazy { PodcastStore(tmp.newFolder("podcasts")) }
    private val install by lazy { kokoroInstall(tmp.newFolder("kokoro")) }
    /** How many times making podcasts was started. */
    @Volatile private var started = 0
    private val podcasts by lazy { Podcasts(store, settings, install) { started++ } }

    /** Three articles: 8, 6 and 4 minutes to read. */
    private val minutes = listOf(8.0, 6.0, 4.0)

    private fun show(voice: ListenVoice = ListenVoice.PODCAST) {
        runBlocking { settings.update { it.copy(listenVoice = voice, podcastPace = 1.2f) } }
        compose.setContent { PodcastLine(podcasts, 7, minutes) }
    }

    private fun waitFor(text: String) = compose.idleUntil { compose.onAllNodes(androidx.compose.ui.test.hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty() }

    @Test
    fun anEditionMadeByHandOffersToMakeItsPodcast() {
        show()
        waitFor("No audio for this edition yet")
        compose.onNodeWithText("Make the audio", substring = true).performClick()
        compose.idleUntil { started > 0 }
        assertEquals(1, started)
        assertNotNull(store.voice(7))
        // Asked for, it says how it's made.
        waitFor("Waiting to make the audio")
    }

    @Test
    fun partMadeItSaysHowMuch() {
        store.want(7, PodcastVoice.HEART)
        store.complete(7, 0)
        show()
        // The first article, 8 minutes to read, is 12 to hear, of 27.
        waitFor("12 min of 27 min made")
        // Then made as it's being looked at.
        store.complete(7, 1)
        store.complete(7, 2)
        store.finish(7, pages = 3)
        waitFor("Audio ready.")
    }

    @Test
    fun whileItsBeingMadeItSaysSoAndTheArticleFillsAsPiecesAreKept() {
        store.want(7, PodcastVoice.HEART)
        show()
        waitFor("Waiting to make the audio")
        // The phone charges: the first article, of four lines, has its first two made.
        store.making(7)
        waitFor("Making the audio now")
        store.lines(7, 0, 4)
        val scratch = store.scratch(7, 0, 0).apply { writeText("audio") }
        store.keep(7, store.asked(7), 0, 0, scratch, listOf(0.0, 2.0))
        // Half of its 12 minutes to hear.
        waitFor("6 min of 27 min made.")
        // Unplugged: it says it carries on later.
        store.making(null)
        waitFor("It carries on while the phone charges")
        // Another edition's being made first.
        store.making(8)
        waitFor("Waiting while another edition's audio is made")
    }

    @Test
    fun stoppingKeepsWhatsMadeAndMakeTheRestCarriesOn() {
        store.want(7, PodcastVoice.HEART)
        store.complete(7, 0)
        show()
        waitFor("Stop making")
        // Nothing to delete until audio is kept: the made pages here are only marked so.
        assertTrue(compose.onAllNodes(androidx.compose.ui.test.hasText("Delete audio", substring = true)).fetchSemanticsNodes().isEmpty())
        compose.onNodeWithText("Stop making").performClick()
        compose.idleUntil { store.stopped(7) }
        assertTrue(store.waiting().isEmpty())
        waitFor("Stopped. 12 min of 27 min made.")

        compose.onNodeWithText("Make the rest", substring = true).performClick()
        compose.idleUntil { started > 0 }
        assertFalse(store.stopped(7))
        assertEquals(listOf(7L), store.waiting())
    }

    /** Audio another edition links to stays on the phone, so deleting this edition's doesn't promise its space. */
    @Test
    fun deletingAudioAnotherEditionSharesSaysItFreesNoSpace() {
        store.want(8, PodcastVoice.HEART)
        val scratch = store.scratch(8, 0, 0).apply { writeBytes(ByteArray(3_000_000)) }
        store.keep(8, store.asked(8), 0, 0, scratch, listOf(0.0))
        store.complete(8, 0)
        store.want(7, PodcastVoice.HEART)
        assertTrue(store.reuse(8, 0, 7, 0, store.asked(7)))
        show()
        waitFor("Delete audio")
        compose.onNodeWithText("Delete audio").performClick()
        waitFor("It frees no space: another edition uses the same audio.")
    }

    /** An announcement made for this edition alone is a few seconds of audio: not "1 MB". */
    @Test
    fun audioMostlySharedSaysItFreesUnderAMegabyte() {
        store.want(8, PodcastVoice.HEART)
        val scratch = store.scratch(8, 0, 0).apply { writeBytes(ByteArray(3_000_000)) }
        store.keep(8, store.asked(8), 0, 0, scratch, listOf(0.0))
        store.complete(8, 0)
        store.want(7, PodcastVoice.HEART)
        assertTrue(store.reuse(8, 0, 7, 0, store.asked(7)))
        val own = store.scratch(7, 1, 0).apply { writeBytes(ByteArray(40_000)) }
        store.keep(7, store.asked(7), 1, 0, own, listOf(0.0))
        show()
        waitFor("Delete audio")
        compose.onNodeWithText("Delete audio").performClick()
        waitFor("It frees under 1 MB: another edition uses most of the same audio.")
    }

    @Test
    fun deletingAPodcastAsksFirstThenFreesItsSpace() {
        store.want(7, PodcastVoice.HEART)
        val scratch = store.scratch(7, 0, 0).apply { writeBytes(ByteArray(3_000_000)) }
        store.keep(7, store.asked(7), 0, 0, scratch, listOf(0.0))
        show()
        waitFor("Delete audio · 3 MB")
        compose.onNodeWithText("Delete audio · 3 MB").performClick()
        waitFor("It frees 3 MB")
        // Nothing's gone until it's confirmed.
        assertNotNull(store.voice(7))
        compose.onNodeWithText("Delete").performClick()
        // The folder goes file by file, on another thread: the voice can be gone before the audio.
        compose.idleUntil { store.voice(7) == null && store.bytes(7) == 0L }
        waitFor("No audio for this edition yet")
    }

    @Test
    fun aFinishedPodcastOffersNoStop() {
        store.want(7, PodcastVoice.HEART)
        (0..2).forEach { store.complete(7, it) }
        store.finish(7, pages = 3)
        show()
        waitFor("Audio ready.")
        assertTrue(compose.onAllNodes(androidx.compose.ui.test.hasText("Stop making")).fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun articlesLeftOutAreSaidToBe() {
        store.want(7, PodcastVoice.HEART)
        store.complete(7, 0)
        store.leaveLive(7, 1)
        show()
        waitFor("articles it left out always do")
        store.complete(7, 2)
        store.finish(7, pages = 3)
        waitFor("Audio ready. Articles left out")
    }

    @Test
    fun anEditionAllLeftOutIsntCalledReady() {
        store.want(7, PodcastVoice.HEART)
        (0..2).forEach { store.leaveLive(7, it) }
        store.finish(7, pages = 3)
        show()
        waitFor("No audio could be made for this edition")
    }

    @Test
    fun withThePhonesVoiceChosenThereIsNothing() {
        store.want(7, PodcastVoice.HEART)
        show(ListenVoice.PHONE)
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodes(androidx.compose.ui.test.hasText("audio", substring = true, ignoreCase = true)).fetchSemanticsNodes().size)
    }
}

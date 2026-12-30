package com.app.newspaperss.ui

import com.app.newspaperss.settings.Recordings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.app.newspaperss.data.EditionRepository
import com.app.newspaperss.listen.PodcastLog
import com.app.newspaperss.listen.PodcastSetup
import com.app.newspaperss.listen.PodcastStore
import com.app.newspaperss.listen.Podcasts
import com.app.newspaperss.listen.RecordingDownloads
import com.app.newspaperss.listen.RecordingStore
import com.app.newspaperss.settings.DownloadRecordings
import com.app.newspaperss.settings.ListenVoice
import com.app.newspaperss.settings.PodcastVoice
import com.app.newspaperss.settings.SettingsStore
import com.app.newspaperss.testutil.DbRule
import com.app.newspaperss.testutil.FakeHttp
import com.app.newspaperss.testutil.TestApp
import com.app.newspaperss.testutil.idleUntil
import com.app.newspaperss.testutil.installVoice
import com.app.newspaperss.testutil.kokoroInstall
import com.app.newspaperss.testutil.stopStores
import com.app.newspaperss.ui.settings.NaturalVoiceScreen
import com.app.newspaperss.ui.settings.SettingsPage
import com.app.newspaperss.ui.settings.SettingsPageScreen
import com.app.newspaperss.ui.settings.SettingsViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File

/** Settings › Listening's Download recordings: which, on what connection, the space they take, and deleting them. */
@RunWith(AndroidJUnit4::class)
@Config(application = TestApp::class)
class DownloadSettingsTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val tmp = TemporaryFolder()
    @get:Rule val dbRule = DbRule()

    private val context = ApplicationProvider.getApplicationContext<android.app.Application>()
    // Cancelled before TemporaryFolder deletes the file, as in SettingsScreenTest.
    private val storeScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val store by lazy { SettingsStore(PreferenceDataStoreFactory.create(scope = storeScope) { tmp.newFile("s.preferences_pb") }) }
    private val recordings by lazy { RecordingStore(tmp.newFolder("recordings")) }
    private val podcasts by lazy { PodcastStore(tmp.newFolder("podcasts")) }
    private val scheduled = mutableListOf<Pair<Boolean, Boolean>>()
    private var stopped = 0
    private val downloads by lazy {
        RecordingDownloads(
            EditionRepository(dbRule.db, tmp.newFolder("editions")), dbRule.db, FakeHttp(), recordings, store,
            schedule = { mobileData, replace -> scheduled += mobileData to replace }, cancel = { stopped++ },
        )
    }

    @After fun stopStore() = stopStores(storeScope)

    /** Settings › Listening, with the natural voice in use and its own page to go to if [naturalVoice]. */
    private fun show(naturalVoice: Boolean = false): SettingsViewModel {
        installVoice(context)
        val setup = if (!naturalVoice) null else {
            val install = kokoroInstall(tmp.newFolder("kokoro"))
            runBlocking { store.update { it.copy(listenVoice = ListenVoice.PODCAST, podcastPace = 1.2f) } }
            PodcastSetup(
                install, store, flowOf(null), start = {}, stop = {}, unsupported = { null }, engine = { error("not in these tests") },
                podcasts = Podcasts(podcasts, store, install) {}, log = PodcastLog(null),
            )
        }
        val vm = SettingsViewModel(store, podcast = setup, downloads = downloads) {}
        compose.setContent {
            var voicesAndAudio by remember { mutableStateOf(false) }
            if (voicesAndAudio) {
                NaturalVoiceScreen(vm, onBack = { voicesAndAudio = false })
            } else {
                SettingsPageScreen(vm, SettingsPage.LISTENING, onBack = {}, onOpenNaturalVoice = { voicesAndAudio = true })
            }
        }
        compose.idleUntil { vm.settings.value != null && (setup == null || vm.kokoro.value != null) }
        return vm
    }

    private fun waitFor(text: String) = compose.idleUntil { compose.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty() }

    private fun shown(text: String) = compose.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().size

    private fun settings() = runBlocking { store.current() }

    /** [bytes] of a recording, all of it downloaded for [edition]. */
    private fun downloaded(edition: Long, bytes: Int) = runBlocking {
        val url = "https://example.com/audio/$edition.mp3"
        recordings.open(edition) { true }
        recordings.part(edition, url).writeBytes(ByteArray(bytes))
        recordings.keep(edition, url)
    }

    @Test
    fun allOfThemOnWifiUntilTheReaderSaysOtherwise() {
        show()
        compose.onNodeWithText("Download recordings").performScrollTo().assertExists()
        compose.onNodeWithText("All").assertIsSelected()
        compose.onNodeWithText("Download over mobile data").performScrollTo().assertIsOff().assertIsEnabled().assertHeightIsAtLeast(48.dp)
        waitFor("Off, they wait for Wi-Fi.")
        // The choice it already is: nothing to ask for, and a download under way isn't started over.
        compose.onNodeWithText("All").performClick()

        compose.onNodeWithText("Only those that replace an article").performScrollTo().assertHeightIsAtLeast(48.dp).performClick()
        compose.idleUntil { settings().downloadRecordings == DownloadRecordings.REPLACING }
        compose.idleUntil { scheduled.lastOrNull() == (false to true) }

        compose.onNodeWithText("Download over mobile data").performScrollTo().performClick()
        compose.idleUntil { settings().downloadOnMobileData }
        compose.idleUntil { scheduled.lastOrNull() == (true to true) }
        compose.onNodeWithText("Download over mobile data").assertIsOn()
        waitFor("On any connection.")
        assertEquals("only the reader's two changes asked for the work", 2, scheduled.size)
    }

    @Test
    fun neverStopsTheDownloadingAndMobileDataHasNothingToDecide() {
        show()
        compose.onNodeWithText("Never").performScrollTo().performClick()

        compose.idleUntil { stopped == 1 }
        assertEquals(DownloadRecordings.NEVER, settings().downloadRecordings)
        compose.onNodeWithText("Never").assertIsSelected()
        compose.onNodeWithText("Download over mobile data").performScrollTo().assertIsNotEnabled()
        assertEquals("nothing was queued", emptyList<Pair<Boolean, Boolean>>(), scheduled)
        waitFor("Those already downloaded stay until their edition goes.")
    }

    /**
     * No recording is played, so none is downloaded: the choice says so, keeps what was chosen, and
     * a run under way is replaced by one that finds nothing to fetch.
     */
    @Test
    fun withNoKindOfRecordingTickedTheDownloadChoiceIsOffAndSaysWhy() {
        runBlocking { store.update { it.copy(recordings = Recordings.NONE.copy(episodes = true), downloadRecordings = DownloadRecordings.REPLACING) } }
        show()
        waitFor("Download over mobile data")
        compose.onNodeWithText("Transcripts").performScrollTo().performClick()
        waitFor("No kind of recording is ticked above, so nothing is downloaded.")
        compose.idleUntil { scheduled.lastOrNull() == (false to true) }
        compose.onNodeWithText("Only those that replace an article").performScrollTo().assertIsNotEnabled().assertIsSelected()
        compose.onNodeWithText("Download over mobile data").performScrollTo().assertIsNotEnabled()
        waitFor("Nothing is downloaded.")
        compose.onNodeWithText("Transcripts").performScrollTo().performClick()
        compose.idleUntil { shown("No kind of recording is ticked above") == 0 }
        assertEquals(DownloadRecordings.REPLACING, settings().downloadRecordings)
        compose.onNodeWithText("All").performScrollTo().assertIsEnabled().performClick()
        compose.idleUntil { settings().downloadRecordings == DownloadRecordings.ALL }
    }

    /** No natural voice, so no Voices and audio page: the space downloads take, and deleting them, are on Listening itself. */
    @Test
    fun withoutTheNaturalVoiceListeningShowsTheSpaceAndDeletesThem() {
        downloaded(7, 3_000_000)
        // One still arriving takes space too.
        runBlocking { recordings.open(8) { true } }
        recordings.part(8, "https://example.com/audio/8.mp3").writeBytes(ByteArray(1_000_000))
        show()

        waitFor("Downloaded recordings take 4 MB. Each goes with its edition.")
        assertEquals("nothing was made in a natural voice to call all audio", 0, shown("Delete all audio"))
        compose.onNodeWithText("Delete downloaded recordings").performScrollTo().assertHeightIsAtLeast(48.dp).performClick()
        waitFor("It frees 4 MB. Recordings play from the web")
        compose.onNodeWithText("Delete").performClick()

        compose.idleUntil { recordings.bytes() == 0L }
        assertNull(recordings.file(7, "https://example.com/audio/7.mp3"))
        // Nothing left to delete: the button and its line go.
        compose.idleUntil { shown("Delete downloaded recordings") == 0 && shown("Downloaded recordings take") == 0 }
    }

    @Test
    fun withTheNaturalVoiceItsPagesDeleteAllAudioCountsAndDeletesBoth() {
        downloaded(7, 3_000_000)
        podcasts.want(7, PodcastVoice.HEART)
        podcasts.keep(7, podcasts.asked(7), 0, 0, podcasts.scratch(7, 0, 0).apply { writeBytes(ByteArray(5_000_000)) }, listOf(0.0))
        show(naturalVoice = true)

        waitFor("Heart · 8 MB of audio")
        assertEquals("deleting is on the natural voice's page, once", 0, shown("Delete all audio") + shown("Delete downloaded recordings"))
        compose.onNodeWithText("Voices and audio").performScrollTo().performClick()
        waitFor("Audio takes 8 MB: 5 MB made in the natural voice, and 3 MB of downloaded recordings.")
        compose.onNodeWithText("Delete all audio").performScrollTo().performClick()
        waitFor("It frees 8 MB. Editions play in your phone's voice, and Kokoro stays, so the audio can be made again. Recordings play from the web")
        compose.onNodeWithText("Delete").performClick()

        compose.idleUntil { recordings.bytes() == 0L && podcasts.bytes() == 0L }
        compose.idleUntil { shown("Delete all audio") == 0 }
    }

    /** With the natural voice in use and only downloads on the phone, its page still deletes them, by their own name. */
    @Test
    fun onTheNaturalVoicesPageDownloadsAloneAreNamedForWhatTheyAre() {
        downloaded(7, 3_000_000)
        show(naturalVoice = true)

        waitFor("Heart · 3 MB of audio")
        compose.onNodeWithText("Voices and audio").performScrollTo().performClick()
        waitFor("Downloaded recordings take 3 MB.")
        compose.onNodeWithText("Delete downloaded recordings").performScrollTo().performClick()
        compose.onNodeWithText("Delete").performClick()
        compose.idleUntil { recordings.bytes() == 0L }
    }
}

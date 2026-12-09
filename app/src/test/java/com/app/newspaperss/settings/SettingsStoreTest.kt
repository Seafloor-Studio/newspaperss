package com.app.newspaperss.settings

import com.app.newspaperss.testutil.TestDataStores
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.app.newspaperss.core.edition.Ordering
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.DayOfWeek
import java.time.LocalTime

class SettingsStoreTest {
    @get:Rule val tmp = TemporaryFolder()
    @get:Rule val stores = TestDataStores()

    private val dataStore by lazy { stores.preferences("s") }
    private val store by lazy { SettingsStore(dataStore) }

    @Test
    fun everyFieldSurvivesARoundTrip() = runTest {
        store.update {
            it.copy(
                edition = it.edition.copy(minutes = 45, maxPerSource = 2, ordering = Ordering.SHUFFLE, wordsPerMinute = 300),
                scheduleEnabled = true,
                schedule = it.schedule.copy(time = LocalTime.of(7, 15), days = setOf(DayOfWeek.SUNDAY)),
                delivery = DeliveryMethod.FOLDER,
                folderUri = "content://tree/x",
                folderName = "Books",
                previewTextSize = PreviewTextSize.LARGER,
                kindleEmail = "me_42@kindle.com",
                mailApp = "com.example.mail",
                feedsFrom = FeedsFrom.SERVER,
                listenSpeed = 1.5f,
                listenVoice = ListenVoice.PODCAST,
                podcastVoice = PodcastVoice.GEORGE,
                podcastPace = 1.8f,
                keepEditions = 30,
            )
        }
        val s = store.current()
        assertEquals(45, s.edition.minutes)
        assertEquals(2, s.edition.maxPerSource)
        assertEquals(Ordering.SHUFFLE, s.edition.ordering)
        assertEquals(300, s.edition.wordsPerMinute)
        assertEquals(true, s.scheduleEnabled)
        assertEquals(LocalTime.of(7, 15), s.schedule.time)
        assertEquals(setOf(DayOfWeek.SUNDAY), s.schedule.days)
        assertEquals(DeliveryMethod.FOLDER, s.delivery)
        assertEquals("content://tree/x", s.folderUri)
        assertEquals("Books", s.folderName)
        assertEquals(PreviewTextSize.LARGER, s.previewTextSize)
        assertEquals("me_42@kindle.com", s.kindleEmail)
        assertEquals("com.example.mail", s.mailApp)
        assertEquals(FeedsFrom.SERVER, s.feedsFrom)
        assertEquals(1.5f, s.listenSpeed)
        assertEquals(ListenVoice.PODCAST, s.listenVoice)
        assertEquals(PodcastVoice.GEORGE, s.podcastVoice)
        assertEquals(1.8f, s.podcastPace)
        assertEquals(30, s.keepEditions)
    }

    /** An install from before the choice keeps 14 editions, as it always did; so does a number this version doesn't offer. */
    @Test
    fun withNothingChosenFourteenEditionsAreKeptAndSoForANumberNotOffered() = runTest {
        assertEquals(14, store.current().keepEditions)
        dataStore.edit { it[androidx.datastore.preferences.core.intPreferencesKey("editions_kept")] = 3 }
        assertEquals(14, store.current().keepEditions)
    }

    /**
     * The number kept is in the settings file itself, which is what a restart reads and what
     * Android's backup carries to a new phone: a store opened on a copy of the file has it.
     */
    @Test
    fun theNumberOfEditionsKeptIsInTheSettingsFileARestartOrARestoreReads() = runTest {
        store.update { it.copy(keepEditions = 7) }

        stores.file("s").copyTo(stores.file("restored"))

        assertEquals(7, SettingsStore(stores.preferences("restored")).current().keepEditions)
    }

    /** All of them, on Wi-Fi only, until the reader says otherwise; a choice this version doesn't know is the default. */
    @Test
    fun howRecordingsAreDownloadedIsKept() = runTest {
        assertEquals(DownloadRecordings.ALL, store.current().downloadRecordings)
        assertFalse(store.current().downloadOnMobileData)

        store.update { it.copy(downloadRecordings = DownloadRecordings.REPLACING, downloadOnMobileData = true) }
        assertEquals(DownloadRecordings.REPLACING, store.current().downloadRecordings)
        assertTrue(store.current().downloadOnMobileData)
        store.update { it.copy(downloadRecordings = DownloadRecordings.NEVER) }
        assertEquals(DownloadRecordings.NEVER, store.current().downloadRecordings)

        dataStore.edit { it[stringPreferencesKey("listen_download_recordings")] = "ONLY_STARRED" }
        assertEquals(DownloadRecordings.ALL, store.current().downloadRecordings)
    }

    /** An episode notes choice survives, and the old on/off switch for episodes at the end carries over. */
    @Test
    fun theNotesEpisodeChoiceIsKeptAndTheOldSwitchCarriesOver() = runTest {
        assertEquals(NotesEpisode.AFTER_THE_EDITION, store.current().recordings.notes)
        dataStore.edit { it[androidx.datastore.preferences.core.booleanPreferencesKey("listen_play_at_the_end")] = false }
        assertEquals("switched off before", NotesEpisode.OFF, store.current().recordings.notes)

        store.update { it.copy(recordings = it.recordings.copy(notes = NotesEpisode.AFTER_THE_EDITION)) }
        assertEquals(NotesEpisode.AFTER_THE_EDITION, store.current().recordings.notes)
        assertTrue(store.current().recordings.playAtTheEnd)
        store.update { it.copy(recordings = it.recordings.copy(notes = NotesEpisode.OFF)) }
        assertFalse(store.current().recordings.playAtTheEnd)
    }

    /**
     * The old switch for every recording, off, leaves every kind unticked, so the voice still reads
     * every post, though each kind was stored ticked under it, as every write stored them all;
     * once a kind is ticked again, the old switch is gone and no longer holds them off.
     */
    @Test
    fun theOldSwitchForAllRecordingsCarriesOverAsNoneTicked() = runTest {
        dataStore.edit {
            it[androidx.datastore.preferences.core.booleanPreferencesKey("listen_play_recordings")] = false
            it[androidx.datastore.preferences.core.booleanPreferencesKey("listen_play_readings")] = true
            it[androidx.datastore.preferences.core.booleanPreferencesKey("listen_play_episodes")] = true
            it[androidx.datastore.preferences.core.stringPreferencesKey("listen_notes_episode")] = "AFTER_THE_EDITION"
        }
        assertEquals(Recordings.NONE, store.current().recordings)

        store.update { it.copy(recordings = it.recordings.copy(episodes = true)) }
        assertEquals(Recordings.NONE.copy(episodes = true), store.current().recordings)
    }

    @Test
    fun anUpgradeWithATtrssAccountLandsInTheServerSetupAndWithoutOneOnThePhone() = runTest {
        assertNull("unset before it's settled", store.current().feedsFrom)
        assertEquals(FeedsFrom.SERVER, store.settleFeedsFrom { true })
        assertEquals(FeedsFrom.SERVER, store.current().feedsFrom)

        val other = SettingsStore(stores.preferences("other"))
        assertEquals(FeedsFrom.PHONE, other.settleFeedsFrom { false })
        assertEquals(FeedsFrom.PHONE, other.current().feedsFrom)
    }

    @Test
    fun onceSettledTheSetupIsntGuessedAgain() = runTest {
        store.settleFeedsFrom { false }
        var asked = false
        assertEquals("a tt-rss account added later doesn't switch it", FeedsFrom.PHONE, store.settleFeedsFrom { asked = true; true })
        assertFalse(asked)
        store.update { it.copy(feedsFrom = FeedsFrom.SERVER) }
        assertEquals("nor does one removed", FeedsFrom.SERVER, store.settleFeedsFrom { false })
        store.update { it.copy(edition = it.edition.copy(minutes = 20)) }
        assertEquals("other changes keep it", FeedsFrom.SERVER, store.current().feedsFrom)
    }

    @Test
    fun beforeItsSettledTheSetupFollowsTheAccount() {
        assertEquals(FeedsFrom.SERVER, Settings().feedsFrom(hasServer = true))
        assertEquals(FeedsFrom.PHONE, Settings().feedsFrom(hasServer = false))
        assertEquals(FeedsFrom.PHONE, Settings(feedsFrom = FeedsFrom.PHONE).feedsFrom(hasServer = true))
    }

    @Test
    fun emailToKindleSurvivesARoundTripAndAskEachTimeStaysUnset() = runTest {
        store.update { it.copy(delivery = DeliveryMethod.KINDLE_EMAIL, kindleEmail = "me_42@kindle.com", mailApp = "com.example.mail") }
        store.update { it.copy(mailApp = null) }
        val s = store.current()
        assertEquals(DeliveryMethod.KINDLE_EMAIL, s.delivery)
        assertEquals(KindleEmail("me_42@kindle.com", null), s.kindleEmailTarget)
    }

    @Test
    fun aDeliveryThisVersionDoesntKnowReadsAsSharing() = runTest {
        dataStore.edit { it[stringPreferencesKey("delivery_method")] = "CARRIER_PIGEON" }
        assertEquals(DeliveryMethod.SHARE, store.current().delivery)
    }

    @Test
    fun emailDeliveryWithoutAUsableAddressSharesInstead() {
        val email = Settings(delivery = DeliveryMethod.KINDLE_EMAIL, kindleEmail = " me_42@kindle.com ")
        assertEquals("me_42@kindle.com", email.kindleEmailTarget?.address)
        assertNull(email.copy(kindleEmail = null).kindleEmailTarget)
        assertNull(email.copy(kindleEmail = "me_42@kindle").kindleEmailTarget)
        assertNull("an address left from before isn't used once another delivery is chosen", email.copy(delivery = DeliveryMethod.SHARE).kindleEmailTarget)
    }

    @Test
    fun kindleAddressesAreCheckedLightly() {
        assertTrue(KindleAddress.isValid("first.last_7@kindle.com"))
        assertTrue("any domain is an address; it's only warned about", KindleAddress.isValid("me@example.org"))
        listOf("", "me", "me@", "@kindle.com", "me@kindle", "me@@kindle.com", "me @kindle.com").forEach { assertFalse(it, KindleAddress.isValid(it)) }
        assertTrue(KindleAddress.looksLikeKindle("Me@Kindle.com"))
        assertTrue(KindleAddress.looksLikeKindle("me@kindle.cn"))
        assertFalse(KindleAddress.looksLikeKindle("me@gmail.com"))
    }

    @Test
    fun aTextSizeThisVersionDoesntKnowReadsAsDefault() = runTest {
        // Written by a newer version that has more sizes, then the app downgraded.
        dataStore.edit { it[stringPreferencesKey("preview_text_size")] = "HUGE" }
        assertEquals(PreviewTextSize.DEFAULT, store.current().previewTextSize)
    }

    @Test
    fun clearingTheFolderRemovesIt() = runTest {
        store.update { it.copy(folderUri = "content://tree/x", folderName = "Books") }
        store.update { it.copy(folderUri = null, folderName = null) }
        assertNull(store.current().folderUri)
    }

    @Test
    fun noDaysChosenStaysNoDays() = runTest {
        store.update { it.copy(schedule = it.schedule.copy(days = emptySet())) }
        assertEquals(emptySet<DayOfWeek>(), store.current().schedule.days)
    }
}

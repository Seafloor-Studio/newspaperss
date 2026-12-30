package com.app.newspaperss.ui

import com.app.newspaperss.core.extract.ContentMode
import com.app.newspaperss.data.PublicationEntity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.app.newspaperss.core.feed.FeedFinder
import com.app.newspaperss.data.AesGcmCipher
import com.app.newspaperss.data.AppDatabase
import com.app.newspaperss.data.ArticleEntity
import com.app.newspaperss.data.SourceKind
import com.app.newspaperss.data.SourceRepository
import com.app.newspaperss.data.StoredAccount
import com.app.newspaperss.data.TtrssAccountStore
import com.app.newspaperss.data.TtrssRepository
import com.app.newspaperss.data.connect
import com.app.newspaperss.data.insertNew
import com.app.newspaperss.settings.FeedsFrom
import com.app.newspaperss.settings.SettingsStore
import com.app.newspaperss.testutil.stopStores
import com.app.newspaperss.testutil.FakeHttp
import com.app.newspaperss.testutil.FakeTtrss
import com.app.newspaperss.testutil.TestApp
import com.app.newspaperss.testutil.closeAfter
import com.app.newspaperss.testutil.idleUntil
import com.app.newspaperss.testutil.testCipher
import com.app.newspaperss.ui.settings.FeedsFromViewModel
import com.app.newspaperss.ui.settings.SettingsPage
import com.app.newspaperss.ui.settings.SettingsPageScreen
import com.app.newspaperss.ui.settings.SettingsScreen
import com.app.newspaperss.ui.settings.SettingsViewModel
import com.app.newspaperss.ui.sources.SourcesScreen
import com.app.newspaperss.ui.sources.SourcesViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import androidx.lifecycle.SavedStateHandle
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** Settings › Where your feeds live, and the server setup's sign-in state on Sources. */
@RunWith(AndroidJUnit4::class)
@Config(application = TestApp::class)
class FeedsFromTest {
    @get:Rule(order = 0) val closeDb = closeAfter { db.close() }
    @get:Rule(order = 1) val tmp = TemporaryFolder()
    @get:Rule(order = 2) val compose = createComposeRule()

    private val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java)
        .allowMainThreadQueries().build()
    private val http = FakeHttp()
    private val server = FakeTtrss(http)
    // Cancelled before TemporaryFolder deletes the files: a write still running after that fails
    // its rename, and the error lands in whichever test is running then.
    private val storeScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val store by lazy { SettingsStore(PreferenceDataStoreFactory.create(scope = storeScope) { tmp.newFile("s.preferences_pb") }) }
    private val accountData by lazy { PreferenceDataStoreFactory.create(scope = storeScope) { tmp.newFile("ttrss.preferences_pb") } }
    private val accounts by lazy { TtrssAccountStore(accountData, testCipher()) }
    private val sources = SourceRepository(db)
    private val ttrss by lazy { TtrssRepository(db, http, accounts, sources) }
    private var syncs = 0

    @After fun stopStore() = stopStores(storeScope)

    private fun visible(text: String) = compose.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()
    private fun waitFor(text: String) = compose.idleUntil { visible(text) }
    private fun waitGone(text: String) = compose.idleUntil { !visible(text) }

    /** Settings from its summary, as the app shows it, with Back to the summary. */
    private fun showSettings(page: SettingsPage? = null): FeedsFromViewModel {
        val settingsVm = SettingsViewModel(store, ttrss.observeStatus()) {}
        val feedsVm = FeedsFromViewModel(store, ttrss) { syncs++ }
        compose.setContent {
            var open by remember { mutableStateOf(page) }
            when (val p = open) {
                null -> SettingsScreen(settingsVm, onOpen = { open = it })
                else -> SettingsPageScreen(settingsVm, p, onBack = { open = null }, feedsFrom = feedsVm)
            }
        }
        compose.idleUntil { settingsVm.settings.value != null }
        return feedsVm
    }

    private fun signedIn(category: Int? = null): Long = runBlocking {
        server.categories[4] = "Ideas"
        assertNull(ttrss.connect("rss.example.com/tt-rss", server.user, server.password))
        store.update { it.copy(feedsFrom = FeedsFrom.SERVER) }
        val id = db.sources().ofKind(SourceKind.TTRSS).single().id
        if (category != null) db.sources().setTtrssCategory(id, category, server.categories[category])
        id
    }

    private fun signInWith(password: String) {
        val fields = compose.onAllNodes(hasSetTextAction())
        fields[0].performTextInput("rss.example.com/tt-rss")
        fields[1].performTextInput(server.user)
        fields[2].performTextInput(password)
        compose.onNodeWithText("Sign in").performClick()
    }

    /** What Android keeps of a screen's SavedStateHandle when it ends the app, read back as a new one. */
    private fun afterProcessDeath(saved: SavedStateHandle) = SavedStateHandle(saved.keys().associateWith { saved.get<Any?>(it) })

    @Test
    fun theSignInsAddressAndUsernameSurviveAndroidEndingTheAppButNotThePassword() {
        val saved = SavedStateHandle()
        val first = FeedsFromViewModel(store, ttrss, saved = saved) {}
        first.openSignIn()
        compose.idleUntil { first.form.value != null }
        first.editSignIn(first.form.value!!.copy(address = "rss.example.com/tt-rss", user = "reader", password = "secret"))
        compose.idleUntil { "reader" in saved.keys().map { saved.get<Any?>(it) } }
        assertFalse("never the password", "secret" in saved.keys().map { saved.get<Any?>(it) })

        val settingsVm = SettingsViewModel(store, ttrss.observeStatus()) {}
        val restored = FeedsFromViewModel(store, ttrss, saved = afterProcessDeath(saved)) {}
        compose.setContent { SettingsPageScreen(settingsVm, SettingsPage.FEEDS, onBack = {}, feedsFrom = restored) }
        waitFor("Server address")
        compose.onNode(hasSetTextAction() and hasText("rss.example.com/tt-rss")).assertExists()
        compose.onNode(hasSetTextAction() and hasText("reader")).assertExists()
        assertEquals("", restored.form.value?.password)

        // Closed, it isn't back the next time Android ends the app.
        val restoredSaved = afterProcessDeath(saved)
        val again = FeedsFromViewModel(store, ttrss, saved = restoredSaved) {}
        again.closeSignIn()
        compose.idleUntil { "reader" !in restoredSaved.keys().map { restoredSaved.get<Any?>(it) } }
        assertEquals(null, FeedsFromViewModel(store, ttrss, saved = afterProcessDeath(restoredSaved)) {}.form.value)
    }

    @Test
    fun thePhoneSetupSaysSoAndChoosingTheServerSignsInFirst() {
        runBlocking { store.update { it.copy(feedsFrom = FeedsFrom.PHONE) } }
        showSettings()
        waitFor("Sites you pick")
        compose.onNodeWithText("Where your feeds live").performScrollTo().performClick()
        waitFor("On my own RSS server")
        compose.onNodeWithText("I pick my own sites").assertIsSelected()
        compose.onNodeWithText("Import from another reader", substring = true).assertExists()

        compose.onNodeWithText("On my own RSS server").performClick()
        waitFor("Sign in to your tt-rss")
        assertEquals("nothing changes before signing in", FeedsFrom.PHONE, runBlocking { store.current().feedsFrom })
        signInWith("wrong")
        waitFor("didn't accept that username and password")
        assertEquals(FeedsFrom.PHONE, runBlocking { store.current().feedsFrom })

        compose.onAllNodes(hasSetTextAction())[2].performTextReplacement(server.password)
        compose.onNodeWithText("Sign in").performClick()
        waitFor("Signed in as reader")
        assertEquals(FeedsFrom.SERVER, runBlocking { store.current().feedsFrom })
        compose.onNodeWithText("On my own RSS server").assertIsSelected()
        compose.onNodeWithText("Tiny Tiny RSS · rss.example.com").assertExists()
        compose.onNodeWithText("Import from another reader", substring = true).assertDoesNotExist()
        assertEquals("a sync is asked for so the articles arrive", 1, syncs)
    }

    @Test
    fun backFromSigningInLeavesThePageAsItWas() {
        runBlocking { store.update { it.copy(feedsFrom = FeedsFrom.PHONE) } }
        showSettings(SettingsPage.FEEDS)
        waitFor("On my own RSS server")
        compose.onNodeWithText("On my own RSS server").performClick()
        waitFor("Sign in to your tt-rss")
        compose.onNode(androidx.compose.ui.test.hasContentDescription("Back")).performClick()
        waitGone("Sign in to your tt-rss")
        compose.onNodeWithText("I pick my own sites").assertIsSelected()
    }

    @Test
    fun switchingToThePhoneSaysWhatHappensAndThenRemovesTheAccount() {
        // The paper takes category 4 and its feeds were never listed: leaving lists them first.
        val id = signedIn(category = 4)
        server.feeds[7] = FakeTtrss.Feed("A Blog", "https://blog.example/feed", categoryId = 4)
        server.feeds[8] = FakeTtrss.Feed("Quiet", "https://quiet.example/feed", categoryId = 4)
        server.feeds[9] = FakeTtrss.Feed("Just subscribed", "", categoryId = 4)
        server.feeds[10] = FakeTtrss.Feed("Other", "https://other.example/feed", categoryId = 0)
        server.feeds[11] = FakeTtrss.Feed("Both", "http://both.example/feed", categoryId = 4)
        runBlocking {
            db.articles().insertNew(listOf(ArticleEntity(sourceId = id, guid = "ttrss:1", url = "https://news.example/1", title = "Waiting", originId = "1")))
            db.sources().savePublication(PublicationEntity(id, "7", maxArticles = 2, chosenMode = ContentMode.FEED, recordingsOff = true))
            db.sources().savePublication(PublicationEntity(id, "8", leftOut = true))
            // Already on the phone, under a slightly different address, and paused there.
            db.sources().setPaused(sources.addFeed("https://www.both.example/feed/", "Both"), true)
        }
        showSettings(SettingsPage.FEEDS)
        waitFor("Signed in as reader")

        compose.onNodeWithText("I pick my own sites").performClick()
        waitFor("Pick your own sites instead?")
        compose.onNode(isDialog()).assertExists()
        compose.onNodeWithText("Your feeds come along", substring = true).assertExists()
        compose.onNodeWithText("Cancel").performClick()
        waitGone("Pick your own sites instead?")
        assertEquals("cancelling changes nothing", FeedsFrom.SERVER, runBlocking { store.current().feedsFrom })
        assertEquals(2, runBlocking { db.sources().all() }.size)

        compose.onNodeWithText("I pick my own sites").performClick()
        waitFor("Stop using tt-rss")
        compose.onNodeWithText("Stop using tt-rss").performClick()
        compose.idleUntil { runBlocking { store.current().feedsFrom } == FeedsFrom.PHONE }
        waitFor("2 feeds from tt-rss are on this phone now. 1 was here already. 1 feed had no address yet: add it in Sources.")
        val phone = runBlocking { db.sources().all() }.associateBy { it.url }
        assertEquals("the paper's feeds came; not one outside its category", setOf("https://blog.example/feed", "https://quiet.example/feed", "https://www.both.example/feed/"), phone.keys)
        assertTrue(phone.values.all { it.kind == SourceKind.FEED })
        val blog = phone.getValue("https://blog.example/feed")
        assertEquals("A Blog", blog.title)
        assertEquals(false, blog.paused)
        val settings = runBlocking { db.sources().publication(blog.id, PublicationEntity.OWN) }!!
        assertEquals("with its settings", 2 to ContentMode.FEED, settings.maxArticles to settings.chosenMode)
        assertTrue("its recordings stay off", settings.recordingsOff)
        assertEquals("left out comes paused", true, phone.getValue("https://quiet.example/feed").paused)
        assertEquals("one already here stays as the reader left it", true, phone.getValue("https://www.both.example/feed/").paused)
        assertTrue("its articles go with it", runBlocking { db.articles().byIds(listOf(1L, 2L, 3L)) }.isEmpty())
        assertEquals(StoredAccount.None, runBlocking { accounts.load() })
        waitGone("Your tt-rss")
        compose.onNodeWithText("I pick my own sites").assertIsSelected()
    }

    /** tt-rss not answering when leaving: the feeds of its last list come, and the message says so. */
    @Test
    fun leavingWhileTtrssIsDownBringsTheLastListedFeeds() {
        val id = signedIn()
        runBlocking {
            db.sources().savePublication(PublicationEntity(id, "7", listed = true, feedUrl = "https://blog.example/feed", title = "A Blog"))
            db.sources().savePublication(PublicationEntity(id, "10", outsideCategory = true, feedUrl = "https://other.example/feed"))
        }
        http.unreachable += server.apiUrl
        showSettings(SettingsPage.FEEDS)
        waitFor("Signed in as reader")

        compose.onNodeWithText("I pick my own sites").performClick()
        waitFor("Stop using tt-rss")
        compose.onNodeWithText("Stop using tt-rss").performClick()

        waitFor("1 feed from tt-rss is on this phone now. tt-rss didn't answer, so these are the feeds as it last listed them.")
        assertEquals(listOf("https://blog.example/feed"), runBlocking { db.sources().all() }.map { it.url })
        assertEquals("unpaused once signed out", false, runBlocking { db.sources().all() }.single().paused)
    }

    @Test
    fun choosingThePhoneWithNoAccountSwitchesAtOnceAndClearsAnyLeftoverLogin() {
        runBlocking {
            store.update { it.copy(feedsFrom = FeedsFrom.SERVER) }
            // A sign-in cut short between saving the login and adding its source.
            accounts.save(com.app.newspaperss.data.TtrssAccount(server.apiUrl, server.user, server.password))
        }
        showSettings(SettingsPage.FEEDS)
        waitFor("Until you do")
        compose.onNodeWithText("I pick my own sites").performClick()
        compose.idleUntil { runBlocking { store.current().feedsFrom } == FeedsFrom.PHONE }
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.idleUntil { runBlocking { accounts.load() } == StoredAccount.None }
    }

    @Test
    fun theAccountsSettingsAreOnThePage() {
        val id = signedIn()
        showSettings(SettingsPage.FEEDS)
        waitFor("All your unread articles")

        compose.onNodeWithText("Change").performScrollTo().performClick()
        waitFor("Ideas")
        compose.onNodeWithText("Special").assertDoesNotExist()
        compose.onNodeWithText("Ideas").performClick()
        compose.idleUntil { syncs == 1 && visible("Ideas") }
        assertEquals(4, runBlocking { db.sources().byId(id)!!.ttrssCategoryId })

        compose.onNodeWithText("Mark skipped and expired articles read in tt-rss").performScrollTo().performClick()
        waitFor("are marked read in tt-rss too")
        assertEquals(true, runBlocking { db.sources().byId(id)!!.markExpiredRead })

        // A read in tt-rss counts as read until the reader says it's how she skips.
        waitFor("shows here as ✓ Read")
        compose.onNode(hasText("Read") and isSelectable()).assertIsSelected()
        // TalkBack lands on a choice without the line above it: each says what it's a choice of.
        compose.onNode(hasContentDescription("Read in tt-rss counts as read") and isSelectable()).assertIsSelected()
        compose.onNode(hasContentDescription("Read in tt-rss counts as skipped") and isSelectable()).assertExists()
        compose.onNode(hasText("Read in tt-rss counts as") and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)).assertExists()
        compose.onNode(hasText("Skipped") and isSelectable()).performScrollTo().performClick()
        waitFor("shows here as ○ Skipped")
        assertEquals(true, runBlocking { db.sources().byId(id)!!.readThereIsSkipped })
        compose.onNode(hasText("Skipped") and isSelectable()).assertIsSelected()
        compose.onNode(hasText("Read") and isSelectable()).performClick()
        compose.idleUntil { runBlocking { db.sources().byId(id)!!.readThereIsSkipped } == false }

        compose.onNodeWithText("Starred in tt-rss goes in the paper").performScrollTo().performClick()
        waitFor("goes in your next edition, once")
        assertEquals(true, runBlocking { db.sources().byId(id)!!.takeTtrssStars })

        compose.onNodeWithText("Sync read status with tt-rss").performScrollTo().performClick()
        waitFor("keep their own read and unread")
        assertEquals(false, runBlocking { db.sources().byId(id)!!.markReadOnServer })
        // Without read sync neither would do anything, so they aren't offered.
        compose.onNodeWithText("Mark skipped and expired articles read in tt-rss").assertDoesNotExist()
        compose.onNodeWithText("Read in tt-rss counts as").assertDoesNotExist()
    }

    @Test
    fun startingFreshAsksFirstThenCatchesUpTtrss() {
        signedIn()
        showSettings(SettingsPage.FEEDS)
        waitFor("Back after a break?")

        compose.onNodeWithText("Start fresh").performScrollTo().performClick()
        waitFor("NewspapeRSS can't undo this")
        compose.onNodeWithText("Cancel").performClick()
        compose.waitForIdle()
        assertTrue("backing out asks nothing of tt-rss", server.caughtUp.isEmpty())

        compose.onNodeWithText("Start fresh").performScrollTo().performClick()
        waitFor("NewspapeRSS can't undo this")
        compose.onNodeWithText("Mark as read").performClick()
        waitFor("only the last two weeks unread")
        assertEquals(1, server.caughtUp.size)
        assertEquals("the next sync takes what's still unread", 1, syncs)
    }

    @Test
    fun signingInAgainAsTheSameUserKeepsTheCategoryAndFillsInTheLogin() {
        val id = signedIn(category = 4)
        showSettings(SettingsPage.FEEDS)
        waitFor("Sign in again")
        compose.onNodeWithText("Sign in again").performScrollTo().performClick()
        waitFor("Sign in to your tt-rss")
        compose.onNodeWithText("https://rss.example.com/tt-rss").assertExists()
        compose.onNodeWithText(server.user).assertExists()

        compose.onAllNodes(hasSetTextAction())[2].performTextInput(server.password)
        compose.onNodeWithText("Sign in").performClick()
        waitGone("Sign in to your tt-rss")
        assertEquals(4, runBlocking { db.sources().byId(id)!!.ttrssCategoryId })
    }

    @Test
    fun theServerSetupWithNoAccountAsksToSignInOnSettingsAndSources() {
        runBlocking { store.update { it.copy(feedsFrom = FeedsFrom.SERVER) } }
        showSettings()
        waitFor("Not signed in. Tap to sign in.")
        compose.onNodeWithText("Where your feeds live").performScrollTo().performClick()
        waitFor("Until you do, your paper has only what's on this phone")
        compose.onNodeWithText("Sign in").performClick()
        waitFor("Sign in to your tt-rss")
    }

    @Test
    fun sourcesSaysToSignInUntilTheAccountWorks() {
        runBlocking { store.update { it.copy(feedsFrom = FeedsFrom.SERVER) } }
        var opened = false
        val vm = SourcesViewModel(sources, FeedFinder(http), ttrss, settings = store) {}
        compose.setContent { SourcesScreen(vm, onOpenAccount = { opened = true }) }
        waitFor("Sign in to your tt-rss")
        compose.onNodeWithText("Sign in").performClick()
        assertTrue(opened)

        signedIn()
        waitGone("Sign in to your tt-rss")
    }

    /** Nothing in the app leaves a whole account out, so one an older version paused needs a way back. */
    @Test
    fun anAccountLeftOutCanBeBroughtBack() {
        val id = signedIn()
        runBlocking { sources.setLeftOut(id, true) }
        showSettings(SettingsPage.FEEDS)
        waitFor("Left out of your paper: nothing comes from your tt-rss")
        compose.onNodeWithText("Bring back").performScrollTo().performClick()
        compose.idleUntil { runBlocking { db.sources().byId(id)!!.paused } == false }
        waitGone("Left out of your paper: nothing comes from your tt-rss")
        assertEquals(1, syncs)
    }

    @Test
    fun thePhoneSetupNeverAsksToSignIn() {
        runBlocking { store.update { it.copy(feedsFrom = FeedsFrom.PHONE) } }
        val vm = SourcesViewModel(sources, FeedFinder(http), ttrss, settings = store) {}
        compose.setContent { SourcesScreen(vm) }
        waitFor("No sources yet")
        compose.onNodeWithText("Sign in to your tt-rss").assertDoesNotExist()
    }

    @Test
    fun aPasswordThePhoneCantReadAnyMoreShowsOnTheRowAndThePage() {
        signedIn()
        val lostKey = TtrssAccountStore(accountData, AesGcmCipher { javax.crypto.spec.SecretKeySpec(ByteArray(32) { 7 }, "AES") })
        val settingsVm = SettingsViewModel(store, TtrssRepository(db, http, lostKey, sources).observeStatus()) {}
        compose.setContent { SettingsScreen(settingsVm, onOpen = {}) }
        waitFor("Can't sign in to tt-rss. Tap to sign in again.")
        compose.onNodeWithText("Your tt-rss · rss.example.com").assertExists()
    }

    @Test
    fun aRefusedPasswordShowsOnThePage() {
        val id = signedIn()
        runBlocking { db.sources().recordFailure(id, java.time.Instant.now(), "tt-rss didn't accept that username and password.") }
        showSettings(SettingsPage.FEEDS)
        waitFor("Can't sign in: tt-rss didn't accept that username and password.")
    }
}

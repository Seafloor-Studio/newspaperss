package com.app.newspaperss.ui

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.app.newspaperss.core.feed.FeedFinder
import com.app.newspaperss.core.feed.StarterPacks
import com.app.newspaperss.data.AppDatabase
import com.app.newspaperss.data.SourceKind
import com.app.newspaperss.data.SourceRepository
import com.app.newspaperss.data.TtrssAccountStore
import com.app.newspaperss.data.TtrssRepository
import com.app.newspaperss.testutil.stopStores
import com.app.newspaperss.testutil.FakeTtrss
import com.app.newspaperss.testutil.closeAfter
import com.app.newspaperss.testutil.testCipher
import com.app.newspaperss.settings.DeliveryMethod
import com.app.newspaperss.settings.Device
import com.app.newspaperss.settings.KindleEmail
import com.app.newspaperss.testutil.MAIL_APP
import com.app.newspaperss.testutil.installApp
import com.app.newspaperss.settings.Settings
import com.app.newspaperss.settings.SettingsStore
import com.app.newspaperss.testutil.FakeHttp
import com.app.newspaperss.testutil.TestApp
import com.app.newspaperss.testutil.idleUntil
import com.app.newspaperss.testutil.rss
import com.app.newspaperss.ui.onboarding.OnboardingScreen
import com.app.newspaperss.ui.onboarding.OnboardingViewModel
import com.app.newspaperss.ui.onboarding.Step
import com.app.newspaperss.settings.FeedsFrom
import com.app.newspaperss.ui.onboarding.FeedsAnswer
import com.app.newspaperss.ui.onboarding.FileImport
import com.app.newspaperss.data.StoredAccount
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Rule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(application = TestApp::class)
class OnboardingTest {
    @get:Rule(order = 0) val closeDb = closeAfter { db.close() }
    @get:Rule(order = 1) val tmp = TemporaryFolder()
    @get:Rule(order = 2) val compose = createComposeRule()

    private val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java)
        .allowMainThreadQueries().build()
    private val http = FakeHttp()
    // Cancelled before TemporaryFolder deletes the files: a write still running after that fails
    // its rename, and the error lands in whichever test is running then.
    private val storeScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val store by lazy { SettingsStore(PreferenceDataStoreFactory.create(scope = storeScope) { tmp.newFile("s.preferences_pb") }) }
    private var finished: Settings? = null
    private val accounts by lazy { TtrssAccountStore(PreferenceDataStoreFactory.create(scope = storeScope) { tmp.newFile("ttrss.preferences_pb") }, testCipher()) }

    @After fun stopStore() = stopStores(storeScope)
    private var now = Instant.parse("2026-09-29T06:00:00Z")
    private val clock = object : Clock() {
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId?) = this
        override fun instant() = now
    }
    private val ttrss by lazy { TtrssRepository(db, http, accounts, SourceRepository(db), clock) }
    private val vm by lazy { OnboardingViewModel(store, SourceRepository(db), FeedFinder(http), ttrss) { finished = it } }

    private fun click(text: String) = compose.onNodeWithText(text).performClick()
    private fun scrollAndClick(text: String) = compose.onNodeWithText(text).performScrollTo().performClick()
    private fun visible(text: String) = compose.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()
    private fun stepIs(text: String) = compose.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, text)).fetchSemanticsNodes().isNotEmpty()

    /** At the fork: picking sites on this phone. Saving the choice finishes off the main thread. */
    private fun choosePhone() {
        click("I'll pick some sites")
        compose.idleUntil { vm.state.value.step == Step.SOURCES || visible("Pick a few to start") }
    }

    @Test
    fun aKindleReaderSetsUpEmailToTheirKindleAndGetsADailyEdition() {
        installApp(ApplicationProvider.getApplicationContext())
        compose.setContent { OnboardingScreen(vm) }
        click("Get started")
        scrollAndClick("Kindle")
        compose.onNodeWithText("Send it straight to your Kindle").assertExists()
        compose.onNodeWithText("Next").assertIsNotEnabled()

        compose.onNodeWithText("Needed to go on.", substring = true).assertExists()
        val field = compose.onNode(hasSetTextAction() and hasText("Your Kindle's email address"))
        field.performTextInput("me_42@kindle")
        // Still typing: no error yet, but it says why Next waits.
        compose.onNodeWithText("That isn't a whole email address yet.").assertDoesNotExist()
        compose.onNodeWithText("Needed to go on.", substring = true).assertExists()
        compose.onNodeWithText("Next").assertIsNotEnabled()

        field.performImeAction()
        compose.onNodeWithText("That isn't a whole email address yet.").assertExists()
        field.assert(SemanticsMatcher.expectValue(SemanticsProperties.Error, "That isn't a whole email address yet."))
        compose.onNode(hasText("That isn't a whole email address yet.") and SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion)).assertExists()

        field.performTextInput(".com")
        compose.onNodeWithText("That isn't a whole email address yet.").assertDoesNotExist()
        compose.onNodeWithText("Find it on Amazon", substring = true).assertExists()
        compose.onNodeWithText("Needed to go on.", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Next").assertIsEnabled()

        compose.onNodeWithText("Ask each time").performScrollTo().performClick()
        click("Example Mail")
        click("Next")
        choosePhone()
        val science = StarterPacks.all.first { it.name == "Science" }
        compose.onNodeWithContentDescription("All of Science").performScrollTo().performClick()
        click("Next")
        // Timed runs also notify when an edition couldn't be made or sent: no promise of "nothing else".
        compose.onNodeWithText("or to say why there isn't one", substring = true).assertExists()
        compose.onNodeWithText("Nothing else", substring = true).assertDoesNotExist()
        click("Make my first edition")

        compose.idleUntil { finished != null }
        val s = finished!!
        assertEquals(true, s.onboarded)
        assertEquals(Device.KINDLE, s.device)
        assertEquals(DeliveryMethod.KINDLE_EMAIL, s.delivery)
        assertEquals(KindleEmail("me_42@kindle.com", MAIL_APP), s.kindleEmailTarget)
        assertEquals(true, s.scheduleEnabled)
        assertEquals(FeedsFrom.PHONE, s.feedsFrom)
        val urls = runBlocking { db.sources().all() }.map { it.url }.toSet()
        assertEquals(science.feeds.map { it.url }.toSet(), urls)
        assertEquals("starter feeds keep their names", "Quanta Magazine", runBlocking { db.sources().byUrl(science.feeds.first().url)!!.title })
    }

    @Test
    fun anAddressThatIsntAKindlesIsQueriedButAllowed() {
        compose.setContent { OnboardingScreen(vm) }
        click("Get started")
        scrollAndClick("Kindle")
        compose.onNode(hasSetTextAction() and hasText("Your Kindle's email address")).performTextInput("me@example.org")
        compose.onNodeWithText("Kindle addresses end in @kindle.com", substring = true).assertExists()
        compose.onNodeWithText("Next").assertIsEnabled()
    }

    @Test
    fun setupSaysHowAKindleGetsItsEditionAndWhenOneCountsAsSent() {
        compose.setContent { OnboardingScreen(vm) }
        click("Get started")
        scrollAndClick("Kindle")
        compose.onNodeWithText("counts as sent once you send it to your mail app", substring = true).performScrollTo().assertExists()

        scrollAndClick("Use the Kindle app instead")
        compose.onNodeWithText("same Amazon account as your Kindle", substring = true).performScrollTo().assertExists()
        compose.onNodeWithText("Library \u203a Docs", substring = true).assertExists()
        compose.onNodeWithText("counts as sent once you choose the Kindle app", substring = true).performScrollTo().assertExists()
        compose.onNodeWithText("Didn't arrive? Mark as not sent", substring = true).assertExists()

        scrollAndClick("Kobo")
        compose.onNodeWithText("counts as sent once you choose Dropbox", substring = true).performScrollTo().assertExists()
    }

    @Test
    fun aKindleReaderCanUseTheKindleAppInstead() {
        compose.setContent { OnboardingScreen(vm) }
        click("Get started")
        scrollAndClick("Kindle")
        compose.onNode(hasSetTextAction() and hasText("Your Kindle's email address")).performTextInput("me_42@kindle.com")
        scrollAndClick("Use the Kindle app instead")

        compose.onNodeWithText("Send to Kindle", substring = true).assertExists()
        compose.onNodeWithText("Send it straight to your Kindle").assertDoesNotExist()
        vm.toggleFeed(StarterPacks.all.first().feeds.first().url)
        click("Next")
        choosePhone()
        click("Next")
        click("Make my first edition")

        compose.idleUntil { finished != null }
        assertEquals(DeliveryMethod.SHARE, finished!!.delivery)
        assertNull("an address typed before changing their mind isn't kept", finished!!.kindleEmail)
    }

    @Test
    fun aKindleReaderWhoChoseTheAppCanComeBackToEmail() {
        vm.next()
        vm.chooseDevice(Device.KINDLE)
        vm.useKindleApp()
        assertTrue(vm.state.value.canContinue)
        compose.setContent { OnboardingScreen(vm) }
        scrollAndClick("Email it to your Kindle instead")
        compose.onNodeWithText("Send it straight to your Kindle").assertExists()
        compose.onNodeWithText("Next").assertIsNotEnabled()
    }

    @Test
    fun someoneLeavingPocketCanStartWithTheirSavedLinksAlone() {
        val pocketVm = OnboardingViewModel(store, SourceRepository(db), FeedFinder(http), savedLinks = flowOf(2)) { finished = it }
        val readingVm = com.app.newspaperss.ui.readinglist.ReadingListViewModel(com.app.newspaperss.data.ReadingListRepository(db))
        compose.setContent { OnboardingScreen(pocketVm, readingList = readingVm) }
        click("Get started")
        scrollAndClick("Kobo")
        click("Next")
        click("I'll pick some sites")
        compose.idleUntil { pocketVm.state.value.step == Step.SOURCES }

        compose.onNodeWithText("2 saved links waiting", substring = true).performScrollTo().assertExists()
        click("Next")
        click("Make my first edition")

        compose.idleUntil { finished != null }
        assertEquals(true, finished!!.onboarded)
        assertEquals("no feeds needed", emptyList<String>(), runBlocking { db.sources().all() }.map { it.url })
    }

    @Test
    fun withNeitherSitesNorSavedLinksTheresNothingToMakeAPaperFrom() {
        vm.chooseDevice(Device.KOBO)
        vm.next(); vm.next()
        vm.answer(FeedsAnswer.SITES)
        compose.idleUntil { vm.state.value.step == Step.SOURCES }
        assertFalse(vm.state.value.canContinue)
    }

    /** Up to the sign-in step on the server path, with [server]'s feeds in two categories. */
    private fun toSignIn(server: FakeTtrss) {
        server.categories[3] = "News"
        server.feeds[1] = FakeTtrss.Feed("Harbour Ledger", "https://harbour.example/feed", categoryId = 3)
        server.feeds[2] = FakeTtrss.Feed("Night Bus Notes", "https://nightbus.example/feed", categoryId = 3)
        server.feeds[3] = FakeTtrss.Feed("Ferry Times", "https://ferry.example/feed")
        compose.setContent { OnboardingScreen(vm) }
        click("Get started")
        scrollAndClick("Kobo")
        click("Next")
        click("On my own RSS server")
        compose.idleUntil { visible("Sign in to your tt-rss") }
    }

    private fun typeLogin(password: String) {
        val fields = compose.onAllNodes(hasSetTextAction())
        fields[0].performTextInput("rss.example.com/tt-rss")
        fields[1].performTextInput("reader")
        fields[2].performTextInput(password)
    }

    @Test
    fun aTtrssReaderSignsInSeesWhatsThereAndAddsExtrasButNoStarterPacks() {
        val server = FakeTtrss(http)
        vm.toggleFeed(StarterPacks.all.first().feeds.first().url)
        toSignIn(server)
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Step 3 of 5")).assertExists()
        assertEquals("the choice is saved before signing in", FeedsFrom.SERVER, runBlocking { store.current().feedsFrom })

        server.apiEnabled = false
        typeLogin(server.password)
        click("Sign in")
        compose.idleUntil { visible("Enable the API in tt-rss preferences") }
        compose.onNodeWithText("rss.example.com/tt-rss").assertExists()

        server.apiEnabled = true
        click("Sign in")
        compose.idleUntil { visible("Found 3 feeds in 2 categories") }
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Step 3 of 5")).assertExists()
        click("Next")

        compose.onNodeWithText("Also on this phone").assertExists()
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Step 4 of 5")).assertExists()
        scrollAndClick("Arts & Letters Daily")
        click("Next")
        click("Make my first edition")
        compose.idleUntil { finished != null }

        assertEquals(FeedsFrom.SERVER, finished!!.feedsFrom)
        assertEquals(
            "the account and the curated list, not the starter feed picked before choosing the server",
            setOf(SourceKind.TTRSS, SourceKind.LIST), runBlocking { db.sources().all() }.map { it.kind }.toSet(),
        )
    }

    @Test
    fun aWrongPasswordSaysSoAndKeepsWhatWasTyped() {
        val server = FakeTtrss(http)
        toSignIn(server)
        typeLogin("wrong")
        click("Sign in")
        compose.idleUntil { visible("didn't accept that username and password") }
        compose.onNodeWithText("rss.example.com/tt-rss").assertExists()
        compose.onNodeWithText("reader").assertExists()
        assertTrue(runBlocking { db.sources().all() }.isEmpty())
    }

    @Test
    fun aRightPasswordJustAfterAWrongOneSaysToWaitAndThenWorks() {
        val server = FakeTtrss(http).apply { lockoutClock = clock }
        toSignIn(server)
        typeLogin("wrong")
        click("Sign in")
        compose.idleUntil { visible("didn't accept that username and password") }
        assertFalse(visible("wait 5 seconds"))

        now += Duration.ofSeconds(2)
        compose.onAllNodes(hasSetTextAction())[2].performTextReplacement(server.password)
        click("Sign in")
        compose.idleUntil { visible("wait 5 seconds and try again") }

        now += Duration.ofSeconds(6)
        click("Sign in")
        compose.idleUntil { visible("Found 3 feeds in 2 categories") }
    }

    @Test
    fun goingBackAfterSigningInAndChoosingThePhoneSignsOut() {
        val server = FakeTtrss(http)
        toSignIn(server)
        typeLogin(server.password)
        click("Sign in")
        compose.idleUntil { visible("Found 3 feeds") }
        click("Next")
        click("Back")
        click("Back")
        compose.onNodeWithText("Where do your feeds live now?").assertExists()

        choosePhone()
        compose.idleUntil { runBlocking { db.sources().all() }.isEmpty() }
        assertEquals("no half-made account is left", StoredAccount.None, runBlocking { accounts.load() })
        assertEquals(FeedsFrom.PHONE, runBlocking { store.current().feedsFrom })
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Step 3 of 4")).assertExists()
        compose.onNodeWithText("Pick a few to start", substring = true).assertExists()
    }

    @Test
    fun goingBackAfterSigningInAndKeepingTheServerStaysSignedIn() {
        val server = FakeTtrss(http)
        toSignIn(server)
        typeLogin(server.password)
        click("Sign in")
        compose.idleUntil { visible("Found 3 feeds") }
        click("Back")
        click("On my own RSS server")
        compose.idleUntil { visible("Found 3 feeds") }
        assertEquals(listOf(SourceKind.TTRSS), runBlocking { db.sources().all() }.map { it.kind })
    }

    @Test
    fun sitesAddedOnThePhonePathGoWhenTheServerIsChosenAndItSaysSo() {
        compose.setContent { OnboardingScreen(vm) }
        click("Get started")
        scrollAndClick("Kobo")
        click("Next")
        choosePhone()
        runBlocking { SourceRepository(db).addFeed("https://a.example/feed", "A") }
        click("Back")
        compose.idleUntil { vm.state.value.phoneFeeds == 1 }
        click("On my own RSS server")
        compose.onNodeWithText("Remove the 1 site you added?").assertExists()
        click("Keep them")
        assertEquals("a tap that wasn't meant loses nothing", Step.FEEDS_FROM, vm.state.value.step)
        assertEquals(1, runBlocking { db.sources().all() }.size)
        click("On my own RSS server")
        click("Remove and use my server")
        compose.idleUntil { visible("Sign in to your tt-rss") }
        assertTrue("never mixed", runBlocking { db.sources().all() }.isEmpty())
    }

    @Test
    fun whileSigningInTheReaderCantLeaveForThePhoneAndStrandTheAccount() {
        val server = FakeTtrss(http)
        val answer = kotlinx.coroutines.CompletableDeferred<Unit>()
        val answers = http.onPost
        http.onPost = { url, body -> answer.await(); answers(url, body) }
        vm.next(); vm.chooseDevice(Device.KOBO); vm.next()
        vm.answer(FeedsAnswer.SERVER)
        compose.idleUntil { vm.state.value.step == Step.SIGN_IN }
        vm.editSignIn(vm.state.value.signIn.copy(address = "rss.example.com/tt-rss", user = server.user, password = server.password))
        vm.signIn()
        compose.idleUntil { vm.state.value.signIn.testing }

        vm.usePhoneInstead()
        vm.back()
        assertEquals(Step.SIGN_IN, vm.state.value.step)
        assertEquals(FeedsFrom.SERVER, vm.state.value.feedsFrom)

        answer.complete(Unit)
        compose.idleUntil { vm.state.value.signedIn }
        assertEquals(FeedsFrom.SERVER, runBlocking { store.current().feedsFrom })
    }

    @Test
    fun useThisPhoneInsteadLeavesTheSignInForThePhonesSources() {
        val server = FakeTtrss(http)
        toSignIn(server)
        scrollAndClick("Use this phone instead")
        compose.idleUntil { visible("Pick a few to start") }
        assertEquals(FeedsFrom.PHONE, runBlocking { store.current().feedsFrom })
    }

    @Test
    fun aSignInSurvivesTheAppBeingKilled() {
        val server = FakeTtrss(http)
        val handle = androidx.lifecycle.SavedStateHandle()
        val first = OnboardingViewModel(store, SourceRepository(db), FeedFinder(http), ttrss, handle) {}
        first.next(); first.chooseDevice(Device.KOBO); first.next()
        first.answer(FeedsAnswer.SERVER)
        compose.idleUntil { first.state.value.step == Step.SIGN_IN }
        first.editSignIn(first.state.value.signIn.copy(address = "rss.example.com/tt-rss", user = server.user, password = server.password))
        first.signIn()
        compose.idleUntil { handle.get<Int>("onboarding.foundFeeds") != null }
        assertNull("the password isn't kept with the rest", handle.keys().firstOrNull { "password" in it })

        val restored = OnboardingViewModel(
            store, SourceRepository(db), FeedFinder(http), ttrss,
            androidx.lifecycle.SavedStateHandle(handle.keys().associateWith { handle.get<Any>(it) }),
        ) {}
        compose.idleUntil { restored.state.value.signedIn }
        val s = restored.state.value
        assertEquals(Step.SIGN_IN, s.step)
        assertEquals(FeedsFrom.SERVER, s.feedsFrom)
        assertEquals(5, s.path.size)
        assertEquals("rss.example.com/tt-rss", s.signIn.address)
        assertTrue(s.canContinue)
    }

    @Test
    fun anOpmlImportCountsAsSourcesAndAnEarlierResultDoesntHideTheCount() {
        compose.setContent { OnboardingScreen(vm) }
        click("Get started")
        scrollAndClick("Kobo")
        click("Next")
        choosePhone()

        val resolver = ApplicationProvider.getApplicationContext<android.content.Context>().contentResolver
        vm.importOpml(resolver, android.net.Uri.fromFile(tmp.newFile("empty.opml").apply { writeText("<opml version=\"2.0\"><body/></opml>") }))
        compose.idleUntil { visible("No sites in that file") }
        val opml = tmp.newFile("feeds.opml").apply {
            writeText("""<opml version="2.0"><body><outline type="rss" text="A" xmlUrl="https://a.example/feed"/><outline type="rss" text="B" xmlUrl="https://b.example/feed"/></body></opml>""")
        }
        vm.importOpml(resolver, android.net.Uri.fromFile(opml))
        compose.idleUntil { visible("2 sources added") }

        click("Next")
        click("Make my first edition")
        compose.idleUntil { finished != null }
        assertEquals(setOf("https://a.example/feed", "https://b.example/feed"), runBlocking { db.sources().all() }.map { it.url }.toSet())
    }

    @Test
    fun youCantGoOnWithoutADeviceOrASource() {
        vm.next()
        vm.next()
        assertEquals(Step.DEVICE, vm.state.value.step)
        vm.chooseDevice(Device.OTHER)
        vm.next()
        vm.next()
        assertEquals("nor without saying where the sites come from", Step.FEEDS_FROM, vm.state.value.step)
        vm.answer(FeedsAnswer.SITES)
        compose.idleUntil { vm.state.value.step == Step.SOURCES }
        vm.next()
        assertEquals(Step.SOURCES, vm.state.value.step)
        assertFalse(vm.state.value.canContinue)
    }

    @Test
    fun aSiteWithNoFeedCanGoToTheReadingListInstead() {
        http.page("https://plain.example/essay", "<html><head><title>An essay</title></head><body><p>Words.</p></body></html>")
        val readingList = com.app.newspaperss.data.ReadingListRepository(db)
        val readingVm = com.app.newspaperss.ui.readinglist.ReadingListViewModel(readingList)
        compose.setContent { OnboardingScreen(vm, readingList = readingVm) }
        click("Get started")
        scrollAndClick("Kobo")
        click("Next")
        choosePhone()

        compose.onNode(hasSetTextAction()).performScrollTo().performTextInput("plain.example/essay")
        scrollAndClick("Add")
        compose.idleUntil { visible("Save this page to your reading list instead") }
        scrollAndClick("Save this page to your reading list instead")

        compose.idleUntil { visible("Saved to your reading list") }
        assertEquals(listOf("https://plain.example/essay"), runBlocking { db.articles().allForSource(readingList.sourceId()) }.map { it.url })
        assertFalse("the dead end is gone", visible("Save this page to your reading list instead"))
        assertEquals("", vm.state.value.pasted)
    }

    /** The status under the field is announced, not a live region: empty, a live region is a stop with nothing to say. */
    @Test
    fun talkBackHearsAPageSavedInsteadOnce() {
        val access = org.robolectric.Shadows.shadowOf(
            ApplicationProvider.getApplicationContext<TestApp>().getSystemService(android.view.accessibility.AccessibilityManager::class.java),
        )
        access.setEnabled(true)
        http.page("https://plain.example/essay", "<html><head><title>An essay</title></head><body><p>Words.</p></body></html>")
        val readingList = com.app.newspaperss.data.ReadingListRepository(db)
        val readingVm = com.app.newspaperss.ui.readinglist.ReadingListViewModel(readingList)
        val restore = androidx.compose.ui.test.junit4.StateRestorationTester(compose)
        restore.setContent { OnboardingScreen(vm, readingList = readingVm) }
        click("Get started")
        scrollAndClick("Kobo")
        click("Next")
        choosePhone()
        // Only the import's line, there from the start and empty, so its first words are a change TalkBack hears.
        assertEquals(listOf(""), compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion)).fetchSemanticsNodes().map { it.config.getOrElseNullable(SemanticsProperties.Text) { null }?.joinToString { t -> t.text }.orEmpty() })

        compose.onNode(hasSetTextAction()).performScrollTo().performTextInput("plain.example/essay")
        scrollAndClick("Add")
        compose.idleUntil { visible("Save this page to your reading list instead") }
        scrollAndClick("Save this page to your reading list instead")
        compose.idleUntil { visible("Saved to your reading list") }

        fun saidSaved() = access.sentAccessibilityEvents
            .filter { it.eventType == android.view.accessibility.AccessibilityEvent.TYPE_ANNOUNCEMENT }
            .count { it.text.joinToString() == "Saved to your reading list" }
        // "Checking…" passes within a frame here, where the fake network answers at once.
        assertEquals(1, saidSaved())

        restore.emulateSavedInstanceStateRestore()
        compose.waitForIdle()
        assertEquals("not again after turning the phone", 1, saidSaved())
        click("Back")
        choosePhone()
        assertEquals(Step.SOURCES, vm.state.value.step)
        assertEquals("not again coming back to the step", 1, saidSaved())
    }

    /** Focus stays on Add, so a search's result is said, not only shown at the field or among the feeds. */
    @Test
    fun talkBackHearsWhatASearchFoundOrWhyNot() {
        val access = org.robolectric.Shadows.shadowOf(
            ApplicationProvider.getApplicationContext<TestApp>().getSystemService(android.view.accessibility.AccessibilityManager::class.java),
        )
        access.setEnabled(true)
        http.page("https://blog.example", "<html><head><link rel=alternate type=application/rss+xml href=/feed title=Blog></head></html>")
        http.page("https://blog.example/feed", rss("Blog"))
        val restore = androidx.compose.ui.test.junit4.StateRestorationTester(compose)
        restore.setContent { OnboardingScreen(vm) }
        click("Get started")
        scrollAndClick("Kobo")
        click("Next")
        choosePhone()
        fun said(text: String) = access.sentAccessibilityEvents
            .filter { it.eventType == android.view.accessibility.AccessibilityEvent.TYPE_ANNOUNCEMENT }
            .count { it.text.joinToString() == text }

        compose.onNode(hasSetTextAction()).performScrollTo().performTextInput("blog.example")
        scrollAndClick("Add")
        compose.idleUntil { said("Found Blog. It's ticked below.") == 1 }

        compose.onNode(hasSetTextAction()).performScrollTo().performTextInput("gone.example")
        scrollAndClick("Add")
        compose.idleUntil { vm.state.value.findError != null }
        val reason = vm.state.value.findError!!
        assertTrue("the reason is shown at the field", visible(reason))
        assertEquals(1, said(reason))

        restore.emulateSavedInstanceStateRestore()
        compose.waitForIdle()
        assertEquals("not again after turning the phone", 1, said(reason))
        assertEquals(1, said("Found Blog. It's ticked below."))

        // Answered without the network, so "Checking…" never shows between the two.
        compose.onNode(hasSetTextAction()).performScrollTo().performTextReplacement("not an address")
        scrollAndClick("Add")
        compose.idleUntil { said("That doesn't look like a web address.") == 1 }
        scrollAndClick("Add")
        compose.idleUntil { said("That doesn't look like a web address.") == 2 }
    }

    @Test
    fun aSaveAnsweredAfterTheReaderTypedAgainLeavesWhatTheyTyped() {
        http.page("https://plain.example/essay", "<html><head><title>An essay</title></head><body><p>Words.</p></body></html>")
        vm.editPasted("plain.example/essay")
        vm.findPasted()
        compose.idleUntil { vm.state.value.findPage != null }
        val page = vm.state.value.findPage!!
        vm.savingInstead(page)
        assertNull("no second tap", vm.state.value.findPage)

        vm.editPasted("another.example")
        vm.savedInstead(page, added = true)
        assertEquals("another.example", vm.state.value.pasted)
        assertNull(vm.state.value.findNote)
    }

    @Test
    fun aPastedWebsiteIsFoundAndChosen() {
        http.page("https://blog.example", "<html><head><link rel=alternate type=application/rss+xml href=/feed title=Blog></head></html>")
        http.page("https://blog.example/feed", rss("Blog"))
        vm.editPasted("blog.example")
        vm.findPasted()
        compose.idleUntil { vm.state.value.found.isNotEmpty() }
        assertEquals(setOf("https://blog.example/feed"), vm.state.value.chosen)
    }

    /** Shaped like xkcd: two links titled only by their format, which would otherwise both read as the site. */
    @Test
    fun twoUntitledFeedsOfOneSiteReadDifferently() {
        http.page(
            "https://comic.example",
            "<html><head><link rel=alternate type=application/atom+xml title=\"Atom 1.0\" href=/atom.xml>" +
                "<link rel=alternate type=application/rss+xml title=\"RSS 2.0\" href=/rss.xml></head></html>",
        )
        vm.editPasted("comic.example")
        vm.findPasted()
        compose.idleUntil { vm.state.value.found.isNotEmpty() }
        assertEquals(listOf("comic.example/atom.xml", "comic.example/rss.xml"), vm.state.value.found.map { it.title })
    }

    @Test
    fun talkBackHearsWhichStepThisIsNotAPercentage() {
        compose.setContent { OnboardingScreen(vm) }
        vm.next()
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Step 1 of 4")).assertExists()
        vm.chooseDevice(Device.KOBO)
        vm.next()
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Step 2 of 4")).assertExists()
    }

    @Test
    fun theStepCountFollowsThePathChosen() {
        compose.setContent { OnboardingScreen(vm) }
        vm.next(); vm.chooseDevice(Device.KOBO); vm.next()
        compose.idleUntil { stepIs("Step 2 of 4") }
        vm.answer(FeedsAnswer.SERVER)
        compose.idleUntil { vm.state.value.step == Step.SIGN_IN && stepIs("Step 3 of 5") }
        vm.back()
        vm.answer(FeedsAnswer.SITES)
        compose.idleUntil { vm.state.value.step == Step.SOURCES && stepIs("Step 3 of 4") }
        vm.next()
        assertEquals("no sources yet, so it waits", Step.SOURCES, vm.state.value.step)
        vm.back()
        vm.answer(FeedsAnswer.OTHER_APP)
        compose.idleUntil { vm.state.value.step == Step.IMPORT && stepIs("Step 3 of 5") }
        vm.next()
        compose.idleUntil { vm.state.value.step == Step.SOURCES && stepIs("Step 4 of 5") }
    }

    @Test
    fun koreaderWithAFolderGetsFolderDelivery() {
        vm.chooseDevice(Device.KOREADER)
        vm.chooseFolder("content://tree/books", "Books")
        vm.toggleFeed(StarterPacks.all.first().feeds.first().url)
        vm.finish()
        compose.idleUntil { finished != null }
        assertEquals(DeliveryMethod.FOLDER, finished!!.delivery)
        assertEquals("Books", finished!!.folderName)
    }

    @Test
    fun choicesSurviveTheAppBeingKilled() {
        val handle = androidx.lifecycle.SavedStateHandle()
        val first = OnboardingViewModel(store, SourceRepository(db), FeedFinder(http), saved = handle) {}
        first.next()
        first.chooseDevice(Device.KOREADER)
        first.chooseFolder("content://tree/books", "Books")
        first.editKindleEmail("me_42@kindle.com")
        first.chooseMailApp(MAIL_APP)
        first.useKindleApp()
        first.toggleFeed(StarterPacks.all.first().feeds.first().url)
        first.setMinutes(45)
        compose.idleUntil { handle.get<Int>("onboarding.minutes") == 45 }

        // A new process gets the same saved handle and nothing else.
        val restored = OnboardingViewModel(store, SourceRepository(db), FeedFinder(http), saved = androidx.lifecycle.SavedStateHandle(handle.keys().associateWith { handle.get<Any>(it) })) {}.state.value

        assertEquals(Step.DEVICE, restored.step)
        assertEquals(Device.KOREADER, restored.device)
        assertEquals("Books", restored.folderName)
        assertEquals(setOf(StarterPacks.all.first().feeds.first().url), restored.chosen)
        assertEquals(45, restored.minutes)
        assertEquals("me_42@kindle.com", restored.kindleEmail)
        assertEquals(MAIL_APP, restored.mailApp)
        assertFalse(restored.kindleByEmail)
    }

    @Test
    fun anAddressThatLooksFinishedButIsntIsFlaggedWithoutLeavingTheField() {
        compose.setContent { OnboardingScreen(vm) }
        click("Get started")
        scrollAndClick("Kindle")
        compose.onNode(hasSetTextAction() and hasText("Your Kindle's email address")).performTextInput("me@@kindle.com")
        compose.onNodeWithText("That isn't a whole email address yet.").assertExists()
    }

    private val resolver get() = ApplicationProvider.getApplicationContext<android.content.Context>().contentResolver
    private fun opml(name: String, vararg urls: String) = android.net.Uri.fromFile(
        tmp.newFile(name).apply {
            writeText("<opml version=\"2.0\"><body>" + urls.joinToString("") { "<outline type=\"rss\" text=\"$it\" xmlUrl=\"$it\"/>" } + "</body></opml>")
        },
    )

    /** Up to the import step, the question answered with another reader app. */
    private fun toImport() {
        compose.setContent { OnboardingScreen(vm) }
        click("Get started")
        scrollAndClick("Kobo")
        click("Next")
        click("In another reader app")
        compose.idleUntil { vm.state.value.step == Step.IMPORT }
    }

    @Test
    fun eachAnswerIsOneButtonThatTalkBackReadsWhole() {
        compose.setContent { OnboardingScreen(vm) }
        vm.next(); vm.chooseDevice(Device.KOBO); vm.next()
        compose.onNodeWithText("Next").assertDoesNotExist()
        listOf(
            "I'll pick some sites" to "Most people start here.",
            "On my own RSS server" to "Tiny Tiny RSS.",
            "In another reader app" to "Feedly, Inoreader and others",
        ).forEach { (title, detail) ->
            compose.onNode(
                hasText(title) and hasText(detail, substring = true) and hasClickAction() and
                    SemanticsMatcher.expectValue(SemanticsProperties.Role, androidx.compose.ui.semantics.Role.Button),
            ).assertExists()
        }
        compose.onNodeWithText("You can change this later in Settings.").assertExists()
    }

    @Test
    fun aReaderFromAnotherAppBringsTheirListThenPicksMore() {
        toImport()
        assertEquals(FeedsFrom.PHONE, runBlocking { store.current().feedsFrom })
        assertTrue(stepIs("Step 3 of 5"))
        compose.onNodeWithText("Skip").assertIsEnabled()

        vm.importOpml(resolver, opml("feeds.opml", "https://a.example/feed", "https://b.example/feed"))
        compose.idleUntil { visible("Added 2 sites.") }
        click("Next")
        compose.idleUntil { vm.state.value.step == Step.SOURCES }
        assertTrue(stepIs("Step 4 of 5"))
        // From the sources the step watches, which catch up with the import a moment later.
        compose.idleUntil { vm.state.value.canContinue }

        click("Back")
        assertEquals(Step.IMPORT, vm.state.value.step)
        click("Next")
        click("Next")
        click("Make my first edition")
        compose.idleUntil { finished != null }
        assertEquals(FeedsFrom.PHONE, finished!!.feedsFrom)
        assertEquals(setOf("https://a.example/feed", "https://b.example/feed"), runBlocking { db.sources().all() }.map { it.url }.toSet())
    }

    @Test
    fun aFileThatCantBeReadSaysSoAndCanBeSkippedForTheStarterPacks() {
        toImport()
        vm.importOpml(resolver, android.net.Uri.fromFile(java.io.File(tmp.root, "missing.opml")))
        compose.idleUntil { visible("Couldn't read that file.") }
        compose.onNodeWithText("Try again").assertIsEnabled()
        click("Skip")
        compose.idleUntil { visible("Pick a few to start") }
        assertTrue(stepIs("Step 4 of 5"))
    }

    @Test
    fun aFileWithNothingNewSaysSoRatherThanAdded() {
        runBlocking { SourceRepository(db).addFeed("https://a.example/feed", "A") }
        toImport()
        vm.importOpml(resolver, opml("none.opml"))
        compose.idleUntil { visible("No sites in that file.") }
        vm.importOpml(resolver, opml("known.opml", "https://a.example/feed", "https://a.example/feed"))
        compose.idleUntil { visible("All the sites in that file are added already.") }
        vm.importOpml(resolver, opml("some.opml", "https://a.example/feed", "https://b.example/feed"))
        compose.idleUntil { visible("Added 1 site. The other one was added already.") }
        assertEquals(2, runBlocking { db.sources().all() }.size)
    }

    /** One import, two steps: a file that failed on the first isn't the second's news, and one that fails there leaves the count. */
    @Test
    fun aFileSkippedPastSaysNothingOnTheSourcesStepAndALaterFailureKeepsTheCount() {
        toImport()
        vm.importOpml(resolver, android.net.Uri.fromFile(java.io.File(tmp.root, "missing.opml")))
        compose.idleUntil { visible("Couldn't read that file") }
        click("Skip")
        compose.idleUntil { visible("Pick a few to start") }
        assertFalse(visible("Couldn't read that file"))

        vm.importOpml(resolver, opml("feeds.opml", "https://a.example/feed"))
        compose.idleUntil { visible("1 source added") }
        vm.importOpml(resolver, android.net.Uri.fromFile(java.io.File(tmp.root, "missing.opml")))
        compose.idleUntil { visible("Couldn't read that file") }
        assertTrue(visible("1 source added"))
    }

    @Test
    fun theImportStepAndItsResultSurviveTheAppBeingKilled() {
        val handle = androidx.lifecycle.SavedStateHandle()
        val first = OnboardingViewModel(store, SourceRepository(db), FeedFinder(http), saved = handle) {}
        first.next(); first.chooseDevice(Device.KOBO); first.next()
        first.answer(FeedsAnswer.OTHER_APP)
        compose.idleUntil { first.state.value.step == Step.IMPORT }
        first.importOpml(resolver, opml("feeds.opml", "https://a.example/feed"))
        compose.idleUntil { handle.get<IntArray>("onboarding.import") != null }

        val restored = OnboardingViewModel(
            store, SourceRepository(db), FeedFinder(http),
            saved = androidx.lifecycle.SavedStateHandle(handle.keys().associateWith { handle.get<Any>(it) }),
        ) {}
        compose.idleUntil { restored.state.value.phoneFeeds == 1 }
        val s = restored.state.value
        assertEquals(Step.IMPORT, s.step)
        assertEquals(5, s.path.size)
        assertEquals(FileImport.Done(inFile = 1, added = 1), s.fileImport)
        restored.next()
        assertEquals(Step.SOURCES, restored.state.value.step)
        assertTrue(restored.state.value.canContinue)
    }

    @Test
    fun goingBackFromTheImportAndChoosingTheServerRemovesTheImportedSites() {
        toImport()
        vm.importOpml(resolver, opml("feeds.opml", "https://a.example/feed"))
        compose.idleUntil { visible("Added 1 site.") }
        click("Back")
        compose.idleUntil { vm.state.value.phoneFeeds == 1 }
        click("On my own RSS server")
        click("Remove and use my server")
        compose.idleUntil { visible("Sign in to your tt-rss") }
        assertTrue("never mixed", runBlocking { db.sources().all() }.isEmpty())
        assertTrue(stepIs("Step 3 of 5"))

        click("Back")
        click("In another reader app")
        compose.idleUntil { vm.state.value.step == Step.IMPORT }
        assertFalse("the earlier file's result went with its sites", visible("Added 1 site."))
        compose.onNodeWithText("Skip").assertExists()
    }

    @Test
    fun anImportStillReadingWhenTheServerIsChosenAddsNothing() {
        // A pipe: reading it waits until the test writes, as a slow cloud file would.
        val fifo = java.io.File(tmp.root, "slow.opml")
        assertEquals(0, ProcessBuilder("mkfifo", fifo.path).start().waitFor())
        vm.next(); vm.chooseDevice(Device.KOBO); vm.next()
        vm.answer(FeedsAnswer.OTHER_APP)
        compose.idleUntil { vm.state.value.step == Step.IMPORT }
        vm.importOpml(resolver, android.net.Uri.fromFile(fifo))
        assertEquals(FileImport.Reading, vm.state.value.fileImport)

        vm.back()
        vm.answer(FeedsAnswer.SERVER)
        compose.idleUntil { vm.state.value.step == Step.SIGN_IN }
        // Only now does the file arrive: the reader didn't wait for it.
        Thread { fifo.writeText("""<opml version="2.0"><body><outline type="rss" text="A" xmlUrl="https://a.example/feed"/></body></opml>""") }.start()
        compose.idleUntil { vm.state.value.fileImport == null }
        assertTrue("never mixed", runBlocking { db.sources().all() }.none { it.kind == SourceKind.FEED })
        assertEquals(FeedsFrom.SERVER, runBlocking { store.current().feedsFrom })
    }
}

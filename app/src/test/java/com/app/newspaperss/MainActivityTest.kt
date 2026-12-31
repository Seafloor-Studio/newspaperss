package com.app.newspaperss

import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import com.app.newspaperss.core.epub.EditionArticle
import com.app.newspaperss.data.PublicationEntity
import com.app.newspaperss.data.SourceKind
import com.app.newspaperss.data.SourceRepository
import com.app.newspaperss.testutil.writeEpub
import java.io.File
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.app.newspaperss.testutil.TestApp
import com.app.newspaperss.testutil.idleUntil
import kotlinx.coroutines.runBlocking
import androidx.work.testing.WorkManagerTestInitHelper
import org.junit.After
import org.junit.Assert.assertEquals
import com.app.newspaperss.data.EditionContent
import com.app.newspaperss.data.FeedMoves
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import com.app.newspaperss.settings.FeedsFrom
import com.app.newspaperss.data.ArticleEntity
import com.app.newspaperss.data.ArticleState
import com.app.newspaperss.data.EditionArticleEntity
import com.app.newspaperss.data.EditionEntity
import com.app.newspaperss.data.EditionStatus
import com.app.newspaperss.data.SourceEntity
import java.time.Instant
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.isDisplayed
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import android.os.Build
import androidx.compose.ui.test.isSelected
import com.app.newspaperss.core.listen.KokoroFile
import com.app.newspaperss.settings.ListenVoice
import com.app.newspaperss.testutil.finishDownload

@RunWith(AndroidJUnit4::class)
@Config(application = TestApp::class)
class MainActivityTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val app = ApplicationProvider.getApplicationContext<TestApp>()

    @Before fun workManager() = WorkManagerTestInitHelper.initializeTestWorkManager(app)

    @After fun closeWork() = WorkManagerTestInitHelper.closeWorkDatabase()

    private fun launchWith(onboarded: Boolean) {
        runBlocking { app.container.settings.update { it.copy(onboarded = onboarded) } }
        ActivityScenario.launch(MainActivity::class.java)
    }

    private fun shows(text: String) = compose.idleUntil {
        compose.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()
    }

    @Test
    fun thePlayersNotificationOpensTheArticleBeingReadAndSoDoesTappingItAgain() {
        runBlocking { app.container.settings.update { it.copy(onboarded = true) } }
        val id = listenedEdition()
        app.container.listen.start(id)
        compose.idleUntil { app.container.listen.state.value.pages.isNotEmpty() }
        val open = android.content.Intent(app, MainActivity::class.java).putExtra(MainActivity.EXTRA_OPEN, MainActivity.OPEN_LISTENING)
        val scenario = ActivityScenario.launch<MainActivity>(open)
        shows("1 min read")
        compose.onNodeWithContentDescription("Text size").assertExists()
        compose.onNode(hasText("Back") or androidx.compose.ui.test.hasContentDescription("Back")).performClick()
        shows("Listening · Rail Talk")
        scenario.onActivity { it.onNewIntent(open) }
        shows("1 min read")
        compose.onAllNodes(hasText("Listening · Rail Talk")).fetchSemanticsNodes().let { assertEquals(0, it.size) }
    }

    /** Chosen while paused, the voice or the recording waits for Play: the choice doesn't start the sound. */
    @Test
    fun choosingTheVoiceForAnArticleWhilePausedStaysPaused() {
        launchWith(onboarded = true)
        val id = listenedEdition()
        app.container.listen.start(id)
        compose.idleUntil { app.container.listen.state.value.playing }
        app.container.listen.pause()
        compose.idleUntil { !app.container.listen.state.value.playing }
        val at = app.container.listen.state.value.at
        app.container.useVoiceInstead(true)
        compose.waitForIdle()
        assertEquals(false, app.container.listen.state.value.playing)
        assertEquals(at, app.container.listen.state.value.at)
        app.container.listen.play()
        compose.idleUntil { app.container.listen.state.value.playing }
        app.container.useVoiceInstead(false)
        compose.idleUntil { app.container.listen.state.value.playing }
    }

    /** Play pressed anywhere binds Listen's service, not only the bar's: it may have gone while paused. */
    @Test
    fun playingFromThePlayerItselfBindsTheService() {
        launchWith(onboarded = true)
        val id = listenedEdition()
        app.container.listen.start(id)
        compose.idleUntil { app.container.listen.state.value.pages.isNotEmpty() }
        app.container.listen.pause()
        // Paused for a while, as the service goes only some time after: the app has seen it.
        compose.idleUntil { app.container.listenNow.value?.playing == false }
        app.listenConnects = 0
        app.container.listen.play()
        compose.idleUntil { app.listenConnects > 0 }
    }

    /** An edition of one article, "The ferry planner" from Rail Talk, with its book; returns its id. */
    private fun listenedEdition(): Long = runBlocking {
        val dir = File(app.filesDir, "editions").apply { mkdirs() }
        val article = EditionArticle("The ferry planner", "Rail Talk", "https://example.com/f", "<p>One. Two. Three.</p>", 1.0)
        File(dir, "l.epub").outputStream().use {
            com.app.newspaperss.core.epub.EpubWriter.write(
                com.app.newspaperss.core.epub.EditionDoc("Edition", java.time.LocalDate.of(2026, 10, 1), "urn:uuid:5b1f3c8e-0000-4000-8000-000000000031", listOf(article)), it,
            )
        }
        app.container.db.editions().insert(EditionEntity(title = "Edition", status = EditionStatus.DELIVERED, fileName = "l.epub", articleCount = 1, minutes = 1.0)).also { id ->
            app.container.db.editions().insertArticles(listOf(EditionArticleEntity(editionId = id, articleId = null, position = 0, title = article.title, sourceTitle = article.sourceTitle, minutes = 1.0)))
        }
    }

    /**
     * The bar opens what Listen is on in the article view already showing, another edition's
     * article included. What's drawn then is mostly the player's, so this doesn't show whether the
     * view's own ViewModel is that edition's: the route keys it by edition for that.
     */
    @Test
    fun theBarOnAnotherEditionsArticleOpensTheOneBeingHeard() = barOntoAnotherEdition(page = 1, title = "The night train", minutes = "3 min read", text = "Sleeper cars roll north.")

    /** At the same place in its edition as the article that was open: the page's own text is the new edition's too. */
    @Test
    fun theBarOnAnotherEditionsArticleAtTheSamePositionShowsItsText() = barOntoAnotherEdition(page = 0, title = "Harbour notes", minutes = "1 min read", text = "Cranes. Gulls. Rope.")

    private fun barOntoAnotherEdition(page: Int, title: String, minutes: String, text: String) {
        launchWith(onboarded = true)
        val first = listenedEdition()
        app.container.listen.start(first)
        shows("Listening · Rail Talk")
        // From Settings, where the bar is the only thing with its title.
        compose.onAllNodes(hasText("Settings") and hasClickAction()).onFirst().performClick()
        shows("About 30 minutes")
        compose.onNodeWithText("The ferry planner").performClick()
        shows("1 min read")

        val second = runBlocking {
            val articles = listOf(
                EditionArticle("Harbour notes", "Dock Weekly", "https://example.com/h", "<p>Cranes. Gulls. Rope.</p>", 1.0),
                EditionArticle("The night train", "Dock Weekly", "https://example.com/n", "<p>Sleeper cars roll north. Tea is served. Dawn comes.</p>", 3.0),
            )
            File(File(app.filesDir, "editions"), "m.epub").outputStream().use {
                com.app.newspaperss.core.epub.EpubWriter.write(
                    com.app.newspaperss.core.epub.EditionDoc("Late edition", java.time.LocalDate.of(2026, 10, 2), "urn:uuid:5b1f3c8e-0000-4000-8000-000000000032", articles), it,
                )
            }
            app.container.db.editions().insert(EditionEntity(title = "Late edition", status = EditionStatus.DELIVERED, fileName = "m.epub", articleCount = 2, minutes = 4.0)).also { id ->
                app.container.db.editions().insertArticles(articles.mapIndexed { i, a -> EditionArticleEntity(editionId = id, articleId = null, position = i, title = a.title, sourceTitle = a.sourceTitle, minutes = a.minutes) })
            }
        }
        app.container.listen.start(second, com.app.newspaperss.listen.ListenPosition(page, 0))
        compose.idleUntil { app.container.listen.state.value.let { it.editionId == second && it.pages.isNotEmpty() } }
        // Over the first edition's article, which isn't the one being heard.
        shows("Listening · Dock Weekly")
        compose.onNodeWithText(title).performClick()
        shows(minutes)
        shows("DOCK WEEKLY")
        compose.onAllNodes(hasText("The ferry planner")).fetchSemanticsNodes().let { assertEquals("nothing of the first edition's article", 0, it.size) }
        app.container.listen.stop()
        shows(text)
        compose.onAllNodes(hasText("One. Two. Three.", substring = true)).fetchSemanticsNodes().let { assertEquals("nothing of the first edition's text", 0, it.size) }
    }

    /** While an edition is open in Listen, a bar along the bottom of every screen shows it, pauses it and opens the player. */
    @Test
    fun aBarAlongTheBottomShowsWhatListenIsReadingAndOpensThePlayer() {
        launchWith(onboarded = true)
        shows("Sources")
        // Not before Listen is used: showing it mustn't start the player either.
        compose.onAllNodes(hasText("Listening ·", substring = true)).fetchSemanticsNodes().let { assertEquals(0, it.size) }
        val id = listenedEdition()
        app.container.listen.start(id)
        shows("The ferry planner")
        shows("Listening · Rail Talk")

        compose.onNodeWithContentDescription("Pause").performClick()
        compose.idleUntil { !app.container.listen.state.value.playing }
        shows("Paused · Rail Talk")
        compose.onNodeWithContentDescription("Play").performClick()
        compose.idleUntil { app.container.listen.state.value.playing }

        // On every tab, and it opens the article the voice is on, the player under it, where the bar
        // isn't shown: the player is the same and more.
        compose.onAllNodes(hasText("Settings") and hasClickAction()).onFirst().performClick()
        shows("About 30 minutes")
        compose.onNodeWithText("The ferry planner").performClick()
        // The article's page, its byline at the top, with the preview's own Aa.
        shows("1 min read")
        compose.onNodeWithContentDescription("Text size").assertExists()
        compose.onNodeWithContentDescription("Next article").assertExists()
        compose.onAllNodes(hasText("Listening · Rail Talk")).fetchSemanticsNodes().let { assertEquals("not over the article being played", 0, it.size) }
        // Opened from Settings, it's on Settings' stack: that tab stays lit.
        compose.onAllNodes(hasText("Settings") and isSelected()).onFirst().assertExists()
        compose.onAllNodes(hasText("Today") and hasClickAction()).onFirst().performClick()
        shows("Listening · Rail Talk")

        // Stopped from the bar: it goes, and the place is kept.
        compose.onNodeWithContentDescription("Stop listening").performClick()
        compose.idleUntil { compose.onAllNodes(hasText("Listening · Rail Talk")).fetchSemanticsNodes().isEmpty() }
        assertNull(app.container.listen.state.value.editionId)
    }

    @Test
    fun aFirstRunStartsWithOnboarding() {
        launchWith(onboarded = false)
        shows("Get started")
    }

    /** A screen inside the tabs clears the status bar once, not again on top of the tabs' own padding. */
    @Test
    fun aScreensTopBarSitsJustBelowTheStatusBar() {
        runBlocking { app.container.settings.update { it.copy(onboarded = true) } }
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        shows("Sources")
        compose.onAllNodes(hasText("Settings") and hasClickAction()).onFirst().performClick()
        shows("About 30 minutes")
        val density = app.resources.displayMetrics.density
        val statusBar = (40 * density).toInt()
        scenario.onActivity { activity ->
            val insets = WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, statusBar, 0, 0))
                .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, 60))
                .build()
            ViewCompat.dispatchApplyWindowInsets(activity.window.decorView, insets)
        }
        compose.waitForIdle()

        val title = compose.onAllNodes(hasText("Settings")).fetchSemanticsNodes().minOf { it.boundsInRoot.top }
        // Counted twice, the title would sit a whole status bar lower.
        assertTrue("title at $title", title > statusBar && title < 2 * statusBar)
    }

    @Test
    fun aSettingsPageOpensFromTheSummaryAndTheTabGoesBackToIt() {
        launchWith(onboarded = true)
        shows("Sources")
        compose.onAllNodes(hasText("Settings") and hasClickAction()).onFirst().performClick()
        shows("Article text size")
        compose.onNodeWithText("Article text size").performScrollTo().performClick()
        shows("The quiet return of the night train")

        compose.onAllNodes(hasText("Settings") and hasClickAction()).onFirst().performClick()
        shows("About 30 minutes")
        compose.onNodeWithText("The quiet return of the night train").assertDoesNotExist()
    }

    /** Listening's own page, the natural voice's voices and audio, is still in the Settings tab. */
    @Test
    fun theNaturalVoicesPageIsInTheSettingsTabAndTheTabGoesBackToItsTop() = try {
        // Kokoro is offered only on a 64-bit phone.
        ReflectionHelpers.setStaticField(Build::class.java, "SUPPORTED_64_BIT_ABIS", arrayOf("x86_64"))
        app.kokoroFiles = listOf(KokoroFile("tokens.txt", 6, "ce013625030ba8dba906f756967f9e9ca394464a"))
        app.kokoroInstall.finishDownload()
        runBlocking { app.container.settings.update { it.copy(podcastPace = 1.2f, listenVoice = ListenVoice.PODCAST) } }
        launchWith(onboarded = true)
        shows("Sources")
        compose.onAllNodes(hasText("Settings") and hasClickAction()).onFirst().performClick()
        shows("Listening")
        compose.onNodeWithText("Listening").performScrollTo().performClick()
        shows("Voices and audio")
        compose.onNodeWithText("Voices and audio").performScrollTo().performClick()
        shows("Emma")
        compose.onAllNodes(hasText("Settings") and isSelected()).onFirst().assertExists()

        compose.onAllNodes(hasText("Settings") and hasClickAction()).onFirst().performClick()
        shows("About 30 minutes")
        compose.onNodeWithText("Emma").assertDoesNotExist()
    } finally {
        ReflectionHelpers.setStaticField(Build::class.java, "SUPPORTED_64_BIT_ABIS", arrayOf<String>())
    }

    @Test
    fun anUpgradedTtrssReaderWhosePasswordIsGoneIsAskedToSignInFromSources() = try {
        // tt-rss was added before there was a choice, and its login didn't survive (a restore, say).
        runBlocking {
            app.container.sources.addTtrss("https://rss.example.com/tt-rss/api/")
            app.container.settings.update { it.copy(feedsFrom = null) }
            assertEquals(FeedsFrom.SERVER, app.container.settleFeedsFrom())
        }
        launchWith(onboarded = true)
        shows("Sources")
        compose.onAllNodes(hasText("Sources") and hasClickAction()).onFirst().performClick()
        shows("Sign in to your tt-rss")
        compose.onNodeWithText("Sign in").performClick()
        shows("Where your feeds live")
        shows("Sign in again")
    } finally {
        runBlocking { app.container.settings.update { it.copy(feedsFrom = null) } }
    }

    @Test
    fun anEarlierEditionOpensFromTodayWithItsContents() {
        runBlocking {
            val db = app.container.db
            val source = db.sources().insert(SourceEntity(url = "https://example.com/feed", title = "Example News"))
            val article = db.articles().insertIgnoring(ArticleEntity(sourceId = source, guid = "a", url = "https://example.com/a", title = "The older story", state = ArticleState.DELIVERED))
            val older = db.editions().insert(EditionEntity(title = "Monday Morning Edition", createdAt = Instant.parse("2026-10-12T06:00:00Z"), status = EditionStatus.DELIVERED, articleCount = 1, minutes = 4.0))
            db.editions().insertArticles(listOf(EditionArticleEntity(editionId = older, articleId = article, position = 0, title = "The older story", sourceTitle = "Example News", minutes = 4.0)))
            db.editions().insert(EditionEntity(title = "Tuesday Morning Edition", createdAt = Instant.parse("2026-10-13T06:00:00Z"), status = EditionStatus.DELIVERED))
        }
        launchWith(onboarded = true)
        shows("Earlier editions")
        // Only the edition page lists an earlier edition's articles; Today shows its title and count.
        compose.onNodeWithText("The older story").assertDoesNotExist()
        // A lazy list: the row isn't composed until it's scrolled to.
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Monday Morning Edition"))
        compose.onNodeWithText("Monday Morning Edition").performClick()
        shows("The older story")
    }

    /**
     * Read to its end in the app (each "Next" followed, then the last article's own line), a
     * ready edition finishes by itself: back on Today it says "read" and no longer leads with
     * Send, it's still unsent with nothing in it marked sent, and its Ready notification, whose
     * Send would keep asking, has come down.
     */
    @Test
    // Tall enough that the edition's contents and each short article's last line are drawn without scrolling.
    @Config(qualifiers = "w411dp-h891dp")
    fun anEditionReadToItsEndInTheAppFinishesAndTodayMovesOn() {
        val db = app.container.db
        val dir = File(app.filesDir, "editions").apply { mkdirs() }
        val book = File(dir, "r.epub")
        book.writeEpub(listOf("One", "Two").map { EditionArticle(title = it, sourceTitle = "Example News", url = "https://example.com/$it", bodyHtml = "<p>x</p>", minutes = 4.0) })
        val (id, articles) = runBlocking {
            val source = db.sources().insert(SourceEntity(url = "https://example.com/feed", title = "Example News"))
            val ids = listOf("One", "Two").map { db.articles().insertIgnoring(ArticleEntity(sourceId = source, guid = it, url = "https://example.com/$it", title = it, state = ArticleState.IN_EDITION)) }
            val id = db.editions().insert(EditionEntity(title = "Tuesday Morning Edition", status = EditionStatus.READY, fileName = "r.epub", articleCount = 2, minutes = 8.0))
            db.editions().insertArticles(ids.mapIndexed { i, a -> EditionArticleEntity(editionId = id, articleId = a, position = i, title = listOf("One", "Two")[i], sourceTitle = "Example News", minutes = 4.0) })
            id to ids
        }
        org.robolectric.Shadows.shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        app.container.notifier.createChannels()
        app.container.notifier.editionReady(runBlocking { db.editions().byId(id)!! }, book)
        val notifications = org.robolectric.Shadows.shadowOf(app.getSystemService(android.app.NotificationManager::class.java))
        assertEquals(1, notifications.allNotifications.size)
        // What the app starts with; the test app leaves start-up work out.
        val watching = app.container.dismissFinished()
        try {
            launchWith(onboarded = true)
            shows("ready to send")
            compose.onNode(hasText("Send") and hasClickAction()).assertExists()
            assertEquals("still waiting to be sent", 1, notifications.allNotifications.size)

            compose.onNodeWithText("Tuesday Morning Edition").performClick()
            shows("Contents")
            compose.onNodeWithText("One").performClick()
            shows("Next:")
            compose.onNodeWithText("Next:", substring = true).performClick()
            compose.idleUntil { compose.onAllNodesWithText("Mark as read").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithContentDescription("Mark Two as read").performClick()
            compose.idleUntil { runBlocking { db.articles().byIds(articles) }.all { it.state == ArticleState.DELIVERED && it.ending == com.app.newspaperss.data.ArticleEnd.READ_HERE } }

            compose.idleUntil { notifications.allNotifications.isEmpty() }
            assertEquals("finished, not sent", EditionStatus.READY, runBlocking { db.editions().byId(id)!!.status })

            // Back to the edition's page, then Today.
            compose.onNodeWithContentDescription("Back").performClick()
            compose.idleUntil { compose.onAllNodes(androidx.compose.ui.test.hasTestTag(com.app.newspaperss.ui.edition.EDITION_STATUS) and hasText("Read")).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithContentDescription("Back").performClick()
            compose.idleUntil { compose.onAllNodesWithText("2 articles · about 8 min · read").fetchSemanticsNodes().isNotEmpty() }
            assertEquals(0, compose.onAllNodes(hasText("Send") and hasClickAction()).fetchSemanticsNodes().size)
            compose.onNodeWithText("Make another edition").assertExists()
        } finally {
            watching.cancel()
        }
    }

    /**
     * A long article left part way is found again: its row on the edition's page says how much is
     * left, and it opens at the paragraph it was left on, not its top. Listen starts from there
     * too, and where the voice is stopped is where reading picks up, unless the reader has since read further. Read to its end, it's done and
     * its place forgotten.
     */
    @Test
    @Config(qualifiers = "w411dp-h891dp")
    fun aLongArticleLeftPartWayOpensWhereItWasLeftAndItsRowSaysWhatsLeft() {
        val db = app.container.db
        val dir = File(app.filesDir, "editions").apply { mkdirs() }
        fun paragraph(n: Int) = "Paragraph $n of the long one. It goes on for a while, as long ones do, and then it stops."
        // Many paragraphs, since here each is drawn as one line however long: the article has to be longer than the screen.
        val long = (1..200).joinToString("") { "<p>${paragraph(it)}</p>" }
        File(dir, "l.epub").writeEpub(
            listOf(
                EditionArticle(title = "The long one", sourceTitle = "Example News", url = "https://example.com/long", bodyHtml = long, minutes = 24.0),
                EditionArticle(title = "Two", sourceTitle = "Example News", url = "https://example.com/two", bodyHtml = "<p>x</p>", minutes = 4.0),
            ),
        )
        val articles = runBlocking {
            val source = db.sources().insert(SourceEntity(url = "https://example.com/feed", title = "Example News"))
            val ids = listOf("The long one", "Two").map { db.articles().insertIgnoring(ArticleEntity(sourceId = source, guid = it, url = "https://example.com/$it", title = it, state = ArticleState.IN_EDITION)) }
            val id = db.editions().insert(EditionEntity(title = "Tuesday Morning Edition", status = EditionStatus.READY, fileName = "l.epub", articleCount = 2, minutes = 28.0))
            db.editions().insertArticles(ids.mapIndexed { i, a -> EditionArticleEntity(editionId = id, articleId = a, position = i, title = listOf("The long one", "Two")[i], sourceTitle = "Example News", minutes = listOf(24.0, 4.0)[i]) })
            ids
        }
        val places = app.container.readingPlaces.places
        fun onScreen(n: Int) = compose.onAllNodesWithText(paragraph(n)).fetchSemanticsNodes().isNotEmpty() && compose.onNodeWithText(paragraph(n)).isDisplayed()
        val page = androidx.compose.ui.test.hasScrollToIndexAction() and androidx.compose.ui.test.hasAnyDescendant(hasText("Paragraph", substring = true))

        launchWith(onboarded = true)
        shows("ready to send")
        compose.onNodeWithText("Tuesday Morning Edition").performClick()
        shows("Contents")
        shows("Example News · 24 min")
        compose.onNodeWithText("The long one").performClick()
        compose.idleUntil { onScreen(1) }
        assertEquals("nothing to come back to at its top", emptyMap<Long, Any>(), places.value)

        compose.onNode(page).performScrollToIndex(100)
        compose.idleUntil { places.value.isNotEmpty() }
        val leftOn = (1..200).first(::onScreen)
        assertTrue("well into it: paragraph $leftOn", leftOn > 50)

        compose.onNodeWithContentDescription("Back").performClick()
        shows("min left of 24 min")
        compose.onNodeWithText("Example News · 24 min").assertDoesNotExist()

        compose.onNodeWithText("The long one").performClick()
        compose.idleUntil { onScreen(leftOn) }
        assertFalse(onScreen(1))
        assertFalse("at the top of the screen, as it was left", onScreen(leftOn - 1))

        // Listen from here: the voice starts on that paragraph, not at the article's first line.
        compose.onNodeWithContentDescription("Listen from here").performClick()
        val listen = app.container.listen
        compose.idleUntil { listen.state.value.script != null && listen.state.value.playing }
        val script = listen.state.value.script!!
        // The paragraph at the top of the page: the first drawn, unless only its last sliver is, in the page's top margin.
        val startedOn = script.lines[listen.state.value.at.line].spoken
        assertTrue(startedOn, startedOn in listOf(leftOn, leftOn + 1).map { "Paragraph $it of the long one." })
        // And the page goes with it from there, as when Listen starts on any article.
        compose.onNodeWithText("Back to where it's reading").assertDoesNotExist()

        // The voice reads on with the article closed, and is stopped: reading picks up where it got to.
        compose.onNodeWithContentDescription("Back").performClick()
        shows("Contents")
        val heardTo = script.lines.indexOfFirst { it.spoken == "Paragraph ${leftOn + 40} of the long one." }
        listen.seek(com.app.newspaperss.listen.ListenPosition(0, heardTo))
        compose.idleUntil { places.value[articles[0]]?.line == heardTo }
        listen.pause()
        // Its row: the bar over the tabs names the article too, while Listen has it.
        val row = hasText("The long one") and hasText("left of", substring = true)
        compose.onNode(row).performClick()
        compose.idleUntil { onScreen(leftOn + 40) }
        assertFalse(onScreen(leftOn + 38))

        // Read on past the paused voice, left and opened again: at the reader's place, not back at the voice's.
        compose.onNode(page).performScrollToIndex(180)
        compose.idleUntil { (places.value[articles[0]]?.line ?: 0) > heardTo }
        val readTo = (1..200).first(::onScreen)
        compose.onNodeWithContentDescription("Back").performClick()
        shows("Contents")
        compose.onNode(row).performClick()
        compose.idleUntil { onScreen(readTo) }
        assertFalse(onScreen(leftOn + 40))
        // Played again, the voice carries on from its own line, behind the reader, whose place stays.
        val read = places.value.getValue(articles[0])
        listen.play()
        compose.idleUntil { listen.state.value.playing }
        listen.seek(com.app.newspaperss.listen.ListenPosition(0, heardTo + 2))
        compose.idleUntil { listen.state.value.at.line == heardTo + 2 }
        assertEquals(read, places.value[articles[0]])
        listen.stop()

        // Read on to its end and its "Next" followed: done, with nothing to come back to.
        compose.onNode(page).performScrollToIndex(203)
        shows("Next:")
        compose.onNodeWithText("Next:", substring = true).performClick()
        compose.idleUntil { runBlocking { db.articles().byIds(articles.take(1)) }.single().state == ArticleState.DELIVERED }
        compose.idleUntil { places.value.isEmpty() }
    }

    @Test
    fun onceOnboardedTheAppOpensOnToday() {
        launchWith(onboarded = true)
        shows("Make an edition now")
        shows("Sources")
    }

    /**
     * The way back from the paper: an article in an edition opens the page of the feed it came
     * from, which is where its cap, its article text, leaving it out and marking it unread are. A
     * tt-rss article goes to its feed's page within the account, not to the account.
     */
    @Test
    fun goToTheSourceOpensTheTtrssFeedsPageTheArticleCameFrom() {
        val story = "The quiet return of the night train"
        runBlocking {
            val db = app.container.db
            val account = db.sources().insert(SourceEntity(kind = SourceKind.TTRSS, url = "https://rss.example/api/", title = SourceRepository.TTRSS_TITLE))
            db.sources().savePublication(PublicationEntity(account, "7", title = "Quanta Magazine", feedUrl = "https://quanta.example/feed", category = "Science", listed = true))
            val article = db.articles().insertIgnoring(
                ArticleEntity(sourceId = account, guid = "ttrss:7", url = "https://quanta.example/night-train", title = story, state = ArticleState.DELIVERED, originId = "7", originTitle = "Quanta Magazine"),
            )
            val edition = db.editions().insert(
                EditionEntity(title = "Monday Morning Edition", createdAt = Instant.parse("2026-10-12T06:00:00Z"), status = EditionStatus.DELIVERED, fileName = "e.epub", articleCount = 1, minutes = 4.0),
            )
            db.editions().insertArticles(listOf(EditionArticleEntity(editionId = edition, articleId = article, position = 0, title = story, sourceTitle = "Quanta Magazine", minutes = 4.0)))
            File(app.filesDir, "editions").apply { mkdirs() }.resolve("e.epub")
                .writeEpub(listOf(EditionArticle(title = story, sourceTitle = "Quanta Magazine", url = "https://quanta.example/night-train", bodyHtml = "<p>Sleeper services are coming back.</p>", minutes = 4.0)))
        }
        launchWith(onboarded = true)
        shows("Monday Morning Edition")

        compose.onAllNodesWithText("Monday Morning Edition").onFirst().performClick()
        shows(story)
        compose.onAllNodesWithText(story).onFirst().performClick()
        compose.idleUntil { compose.onAllNodes(androidx.compose.ui.test.hasContentDescription("More")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("More").performClick()
        compose.onNodeWithText("Go to Quanta Magazine").performClick()

        // The feed's own page: its settings end with where it is in tt-rss.
        shows("quanta.example")
        compose.onNode(androidx.compose.ui.test.hasContentDescription("This site's settings:", substring = true)).performClick()
        shows("In your tt-rss \u00b7 category Science")
    }

    /**
     * A phone feed moved to tt-rss is kept, paused, while editions still take from it, and Sources
     * hides it: its settings are read from the tt-rss feed it became, and its page's Resume would
     * start it fetching beside that feed. So the paper doesn't offer it either.
     */
    @Test
    fun aFeedOnItsWayToTtrssIsNotOfferedAsAPageToGoTo() {
        val wired = EditionContent(
            entry = EditionArticleEntity(editionId = 1, articleId = 7, position = 0, title = "A story", sourceTitle = "Wired", minutes = 4.0),
            state = ArticleState.DELIVERED,
            sourceId = 5,
            sourceKind = SourceKind.FEED,
            sourceName = "Wired",
            sourcePaused = true,
        )
        val moving = FeedMoves.State(retiring = mapOf(5L to true))

        assertNull(goTo(listOf(wired), moving, 0))
        assertEquals("resumed from its page, it's a phone feed again", "Wired", goTo(listOf(wired.copy(sourcePaused = false)), moving, 0)?.title)
        assertEquals("paused by the reader, not moved: its page is where Resume lives", "Wired", goTo(listOf(wired), FeedMoves.State(), 0)?.title)
    }

    @Test
    fun goToTheSourceOnASavedLinkOpensTheReadingList() {
        val story = "On walking"
        runBlocking {
            val db = app.container.db
            val list = db.sources().insert(SourceEntity(kind = SourceKind.READING_LIST, url = "newspaperss://reading-list", title = "Your reading list"))
            val article = db.articles().insertIgnoring(
                ArticleEntity(sourceId = list, guid = "s", url = "https://example.org/essays/on-walking", title = story, state = ArticleState.DELIVERED),
            )
            val edition = db.editions().insert(
                EditionEntity(title = "Monday Morning Edition", createdAt = Instant.parse("2026-10-12T06:00:00Z"), status = EditionStatus.DELIVERED, fileName = "r.epub", articleCount = 1, minutes = 4.0),
            )
            db.editions().insertArticles(listOf(EditionArticleEntity(editionId = edition, articleId = article, position = 0, title = story, sourceTitle = "Your reading list", minutes = 4.0)))
            File(app.filesDir, "editions").apply { mkdirs() }.resolve("r.epub")
                .writeEpub(listOf(EditionArticle(title = story, sourceTitle = "Your reading list", url = "https://example.org/essays/on-walking", bodyHtml = "<p>x</p>", minutes = 4.0)))
        }
        launchWith(onboarded = true)
        shows("Monday Morning Edition")

        compose.onAllNodesWithText("Monday Morning Edition").onFirst().performClick()
        shows(story)
        compose.onAllNodesWithText(story).onFirst().performClick()
        compose.idleUntil { compose.onAllNodes(androidx.compose.ui.test.hasContentDescription("More")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("More").performClick()
        // The reading list has a screen of its own, not a source page.
        compose.onNodeWithText("Go to Your reading list").performClick()

        shows("Paste a link")
    }
}

package com.app.newspaperss.ui

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.app.newspaperss.data.EditionEntity
import com.app.newspaperss.data.EditionStatus
import com.app.newspaperss.settings.PodcastVoice
import com.app.newspaperss.testutil.TestApp
import com.app.newspaperss.testutil.ViewModels
import com.app.newspaperss.testutil.idleUntil
import com.app.newspaperss.ui.settings.SettingsPage
import com.app.newspaperss.ui.settings.SettingsPageScreen
import com.app.newspaperss.ui.settings.SettingsViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File
import java.time.Instant

/**
 * Settings › Your edition › Keep on this phone, through the app's own editions, files and audio:
 * choosing fewer says what goes and asks, then frees it at once; choosing more just holds.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = TestApp::class)
class KeptEditionsTest {
    @get:Rule(order = 0) val viewModels = ViewModels()
    @get:Rule(order = 1) val compose = createComposeRule()

    private val app = ApplicationProvider.getApplicationContext<TestApp>()
    private val container get() = app.container
    private val dir = File(app.filesDir, "editions").apply { mkdirs() }
    private val vm by lazy {
        viewModels.add(
            SettingsViewModel(container.settings, losingFiles = { container.editions.beyond(it).size }, clearOut = { container.clearOutEditions(it) }) {},
        )
    }

    /** One ready to send from day 0, older than all the sent ones, days 1 to [sent]; returns the sent ones' ids by day. */
    private fun editions(sent: Int): Map<Int, Long> = runBlocking {
        suspend fun edition(day: Int, status: EditionStatus): Long {
            File(dir, "e$day.epub").writeText("epub")
            return container.db.editions().insert(
                EditionEntity(title = "Day $day", createdAt = Instant.parse("2026-09-01T06:00:00Z").plusSeconds(86_400L * day), status = status, fileName = "e$day.epub"),
            )
        }
        edition(0, EditionStatus.READY)
        (1..sent).associateWith { edition(it, EditionStatus.DELIVERED) }
    }

    /** The days whose editions still have their book. */
    private fun books() = dir.list().orEmpty().map { it.removePrefix("e").removeSuffix(".epub").toInt() }.sorted()

    private fun kept() = runBlocking { container.settings.current().keepEditions }

    private fun waitFor(text: String) = compose.idleUntil { compose.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty() }

    private fun gone(text: String) = compose.idleUntil { compose.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isEmpty() }

    private fun show() {
        compose.setContent { SettingsPageScreen(vm, SettingsPage.EDITION, onBack = {}) }
        waitFor("Keep on this phone")
    }

    @Test
    fun choosingFewerSaysWhatGoesAndOnceConfirmedFreesItAtOnce() {
        val ids = editions(sent = 10)
        // The natural voice's audio, of one that will lose its book and one that won't.
        container.podcastStore.want(ids.getValue(1), PodcastVoice.HEART)
        container.podcastStore.want(ids.getValue(10), PodcastVoice.HEART)
        show()
        compose.onNode(hasText("Keep on this phone") and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)).assertExists()
        compose.onNodeWithText("The last 14 editions").performScrollTo().assertIsSelected().assertHeightIsAtLeast(48.dp)

        compose.onNodeWithText("The last 7 editions").performScrollTo().performClick()

        waitFor("3 editions' files will be removed from this phone. They stay in your list.")
        assertEquals("nothing goes until it's confirmed", (0..10).toList(), books())
        assertEquals(14, kept())
        compose.onNodeWithText("Remove").performClick()

        // The newest 7, and the one still ready to send, older than them all.
        compose.idleUntil { books() == listOf(0) + (4..10) }
        compose.idleUntil { kept() == 7 }
        compose.onNodeWithText("The last 7 editions").assertIsSelected()
        gone("files will be removed")
        compose.idleUntil { container.podcastStore.voice(ids.getValue(1)) == null }
        assertNotNull("a kept edition's audio stays", container.podcastStore.voice(ids.getValue(10)))
        val day1 = runBlocking { container.editions.byId(ids.getValue(1)) }!!
        assertEquals("it stays in the list", EditionStatus.DELIVERED, day1.status)
        assertNull(day1.fileName)
    }

    @Test
    fun leavingSettingsRightAfterConfirmingStillRemovesThem() {
        editions(sent = 10)

        vm.setKeepEditions(7)
        vm.viewModelScope.cancel()

        compose.idleUntil { kept() == 7 }
        compose.idleUntil { books() == listOf(0) + (4..10) }
    }

    @Test
    fun turningItDownChangesNothing() {
        editions(sent = 8)
        show()
        compose.onNodeWithText("The last 7 editions").performScrollTo().performClick()
        waitFor("1 edition's files will be removed from this phone. It stays in your list.")

        compose.onNodeWithText("Cancel").performClick()

        gone("files will be removed")
        compose.onNodeWithText("The last 14 editions").assertIsSelected()
        assertEquals(14, kept())
        assertEquals((0..8).toList(), books())
    }

    @Test
    fun choosingMoreOrFewerWithNothingToRemoveAsksNothing() {
        editions(sent = 10)
        show()

        compose.onNodeWithText("The last 30 editions").performScrollTo().performClick()
        compose.idleUntil { kept() == 30 }
        compose.onNodeWithText("The last 30 editions").assertIsSelected()

        // Fewer, but still more than there are.
        compose.onNodeWithText("The last 14 editions").performClick()
        compose.idleUntil { kept() == 14 }
        compose.onNodeWithText("The last 14 editions").assertIsSelected()
        compose.onNodeWithText("Remove").assertDoesNotExist()
        assertEquals((0..10).toList(), books())
    }

    @Test
    fun theQuestionSurvivesTheAppBeingRestoredAndRemovesNothingByItself() {
        editions(sent = 10)
        val restoration = StateRestorationTester(compose)
        restoration.setContent { SettingsPageScreen(vm, SettingsPage.EDITION, onBack = {}) }
        waitFor("Keep on this phone")
        compose.onNodeWithText("The last 7 editions").performScrollTo().performClick()
        waitFor("3 editions' files will be removed")

        restoration.emulateSavedInstanceStateRestore()

        waitFor("3 editions' files will be removed")
        assertEquals(14, kept())
        assertEquals((0..10).toList(), books())
        compose.onNodeWithText("Remove").performClick()
        compose.idleUntil { books() == listOf(0) + (4..10) }
        compose.idleUntil { kept() == 7 }
    }
}

package com.app.newspaperss.ui.settings

import com.app.newspaperss.core.edition.Ordering
import com.app.newspaperss.core.edition.Schedule
import com.app.newspaperss.edition.EditionSettings
import com.app.newspaperss.settings.DeliveryMethod
import com.app.newspaperss.settings.Device
import com.app.newspaperss.settings.ListenVoice
import com.app.newspaperss.settings.PodcastVoice
import com.app.newspaperss.settings.Settings
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.DayOfWeek.FRIDAY
import java.time.DayOfWeek.MONDAY
import java.time.DayOfWeek.SATURDAY
import java.time.DayOfWeek.SUNDAY
import java.time.DayOfWeek.THURSDAY
import java.time.DayOfWeek.TUESDAY
import java.time.DayOfWeek.WEDNESDAY
import java.time.LocalTime
import java.util.Locale

class SettingsSummaryTest {
    private fun scheduled(vararg days: java.time.DayOfWeek) =
        Settings(scheduleEnabled = true, schedule = Schedule(LocalTime.of(6, 30), days.toSet()))

    // Newer JDKs put a narrow no-break space before AM.
    private fun schedule(s: Settings, notificationsOn: Boolean = true) =
        SettingsSummary.schedule(s, notificationsOn, Locale.US).let { it.copy(text = it.text.replace('\u202F', ' ')) }

    @Test
    fun theEditionLineNamesSizeCapAndOrder() {
        val s = Settings(edition = EditionSettings(minutes = 45, maxPerSource = 3, ordering = Ordering.SHUFFLE))
        assertEquals(Summary("About 45 minutes · 3 per source · shuffled"), SettingsSummary.edition(s))
    }

    @Test
    fun withThePodcastTheScheduleSaysWhenThePaperStarts() {
        val podcast = Settings(scheduleEnabled = true, listenVoice = ListenVoice.PODCAST, podcastPace = 1.2f)
        assertEquals("Ready by 6:30 AM, every day · starts 4:50 AM for the audio", schedule(podcast).text.replace('\u202F', ' '))
        // Ready soon after midnight, it starts the evening before.
        val late = podcast.copy(schedule = Schedule(LocalTime.of(0, 30)))
        assertEquals("Ready by 12:30 AM, every day · starts 10:50 PM the day before for the audio", schedule(late).text.replace('\u202F', ' '))
    }

    @Test
    fun theScheduleNamesItsDaysTheShortestWay() {
        assertEquals("Off: make editions from Today", schedule(Settings(scheduleEnabled = false)).text)
        assertEquals("Ready by 6:30 AM, every day", schedule(Settings(scheduleEnabled = true)).text)
        assertEquals("Ready by 6:30 AM, weekdays", schedule(scheduled(MONDAY, TUESDAY, WEDNESDAY, THURSDAY, FRIDAY)).text)
        assertEquals("Ready by 6:30 AM, weekends", schedule(scheduled(SUNDAY, SATURDAY)).text)
        // In week order, whatever order they were picked in.
        assertEquals("Ready by 6:30 AM, Mon, Wed, Sun", schedule(scheduled(SUNDAY, WEDNESDAY, MONDAY)).text)
    }

    @Test
    fun aScheduleThatCantReachAnyoneSaysWhy() {
        assertEquals(Summary("Ready by 6:30 AM", "Pick at least one day."), schedule(scheduled()))
        assertEquals("Notifications are off.", schedule(Settings(scheduleEnabled = true), notificationsOn = false).problem)
        // Off, nothing is made, so there's nothing to hear about.
        assertEquals(null, schedule(Settings(scheduleEnabled = false), notificationsOn = false).problem)
    }

    @Test
    fun deliveryJoinsTheEReaderAndHowEditionsReachIt() {
        val kindle = Settings(device = Device.KINDLE, delivery = DeliveryMethod.KINDLE_EMAIL, kindleEmail = " name_abc123@kindle.com ")
        assertEquals(Summary("Kindle · emailed to name_abc123@kindle.com"), SettingsSummary.delivery(kindle, folderReachable = true))
        assertEquals(Summary("Kobo · you send it"), SettingsSummary.delivery(Settings(device = Device.KOBO), folderReachable = true))
        val folder = Settings(device = Device.KOREADER, delivery = DeliveryMethod.FOLDER, folderUri = "content://tree", folderName = "Books")
        assertEquals(Summary("KOReader · saved to Books"), SettingsSummary.delivery(folder, folderReachable = true))
        assertEquals(Summary("You send it"), SettingsSummary.delivery(Settings(device = null), folderReachable = true))
    }

    @Test
    fun deliveryThatWontArriveSaysWhatToFix() {
        // Send falls back to the share sheet without a working address.
        val noAddress = Settings(device = Device.KINDLE, delivery = DeliveryMethod.KINDLE_EMAIL, kindleEmail = "name_abc123@kindle")
        assertEquals("Add your Kindle's email address.", SettingsSummary.delivery(noAddress, folderReachable = true).problem)
        val folder = Settings(device = Device.KOREADER, delivery = DeliveryMethod.FOLDER, folderUri = "content://tree", folderName = "Books")
        assertEquals("Can't reach Books.", SettingsSummary.delivery(folder, folderReachable = false).problem)
    }

    @Test
    fun listeningNamesTheSpeedAndAPhoneWithoutAVoiceIsntAProblem() {
        assertEquals(Summary("Your phone's voice · 1.2×"), SettingsSummary.listening(Settings(listenSpeed = 1.2f), hasVoice = true))
        // An e-reader without one, whose reader may never listen.
        assertEquals(Summary("No voice on this phone"), SettingsSummary.listening(Settings(), hasVoice = false))
        val podcast = Settings(listenVoice = ListenVoice.PODCAST, podcastVoice = PodcastVoice.EMMA)
        assertEquals(Summary("A natural voice (Emma) · 1×"), SettingsSummary.listening(podcast, hasVoice = true))
    }

    @Test
    fun timesToMakeAPodcastAreRoundedAsAnEstimateShouldBe() {
        assertEquals("about 5 minutes", SettingsSummary.aboutTime(1.0))
        assertEquals("about 55 minutes", SettingsSummary.aboutTime(53.6))
        assertEquals("about 2 hours", SettingsSummary.aboutTime(112.0))
        assertEquals("about 2½ hours", SettingsSummary.aboutTime(148.0))
    }

    /** How long before its time a paper starts, said exactly: it sits beside the clock time it gives. */
    @Test
    fun aSpanOfTimeIsSaidExactly() {
        assertEquals("50 minutes", SettingsSummary.span(Duration.ofMinutes(50)))
        assertEquals("1 hour 40 minutes", SettingsSummary.span(Duration.ofMinutes(100)))
        assertEquals("3 hours 30 minutes", SettingsSummary.span(Duration.ofMinutes(210)))
        assertEquals("2 hours", SettingsSummary.span(Duration.ofHours(2)))
        assertEquals("1 hour 1 minute", SettingsSummary.span(Duration.ofMinutes(61)))
    }
}

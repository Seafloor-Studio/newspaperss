package com.app.newspaperss.edition

import org.json.JSONObject
import java.io.File
import java.net.URL
import java.time.LocalDate

/**
 * How often each site turned the app away from an article's page, and how often it let it through,
 * a day at a time: for **Send for a look…**, so an issue about a blocked article says whether its
 * site blocks this phone every time or now and then (see [BlockedAnswers]). Debug builds only, and
 * only the reported article's own site ever leaves the phone.
 */
class FetchTally(private val file: File, private val today: () -> LocalDate = LocalDate::now) {
    private val lock = Any()

    /** Counts one fetch of [url]'s page. Never throws: it's only for a report. */
    fun record(url: String, turnedAway: Boolean): Unit = synchronized(lock) {
        val site = siteOf(url) ?: return
        val now = today()
        val days = read()
        // Old days go as new ones are written, so the file stays a couple of weeks long.
        days.keys().asSequence().toList().filter { day -> runCatching { LocalDate.parse(day) }.getOrNull()?.let { it > now.minusDays(KEPT_DAYS) } != true }
            .forEach(days::remove)
        val day = days.optJSONObject(now.toString()) ?: JSONObject().also { days.put(now.toString(), it) }
        val counts = day.optJSONObject(site) ?: JSONObject().also { day.put(site, it) }
        val key = if (turnedAway) AWAY else THROUGH
        counts.put(key, counts.optInt(key) + 1)
        file.parentFile?.mkdirs()
        // Written whole and moved over the old one: a crash part way leaves the old counts, not half a file.
        val next = File(file.parentFile, file.name + ".new")
        runCatching {
            next.writeText(days.toString())
            next.renameTo(file)
        }
    }

    /** "example.com, last 7 days: turned away 3 of 12 times", or null if [url]'s site wasn't fetched in them. */
    fun line(url: String): String? = synchronized(lock) {
        val site = siteOf(url) ?: return null
        val now = today()
        val days = read()
        var away = 0
        var through = 0
        for (back in 0 until REPORT_DAYS) {
            val counts = days.optJSONObject(now.minusDays(back).toString())?.optJSONObject(site) ?: continue
            away += counts.optInt(AWAY)
            through += counts.optInt(THROUGH)
        }
        if (away + through == 0) null else "$site, last $REPORT_DAYS days: turned away $away of ${away + through} times"
    }

    private fun read(): JSONObject = try {
        JSONObject(file.readText())
    } catch (e: Exception) {
        // None yet, or a file that won't read: start again.
        JSONObject()
    }

    // URL, not URI: a name with an underscore is no host to URI, and such sites exist.
    private fun siteOf(url: String): String? =
        runCatching { URL(url).host }.getOrNull()?.lowercase()?.removeSuffix(".")?.removePrefix("www.")?.takeIf { it.isNotEmpty() }

    private companion object {
        const val AWAY = "away"
        const val THROUGH = "through"
        const val REPORT_DAYS = 7L
        const val KEPT_DAYS = 14L
    }
}

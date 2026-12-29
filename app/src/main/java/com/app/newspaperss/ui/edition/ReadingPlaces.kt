package com.app.newspaperss.ui.edition

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import com.app.newspaperss.core.listen.ListenScript
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.roundToLong

/**
 * Where the reader stopped in an article: the [block] at the top of the screen, and how much of
 * the article is before it ([read], 0 to 1). A block, not a scroll offset, so it's the same
 * paragraph at another text size or on a turned screen.
 */
data class ReadingPlace(val block: Int, val read: Float)

/**
 * Where each article being read was left, by the article's id: its place goes with it into a
 * later edition when the one it was read in is never sent.
 */
interface ReadingPlaces {
    val places: StateFlow<Map<Long, ReadingPlace>>

    /** Null forgets it: back at the top, or done. */
    fun set(articleId: Long, place: ReadingPlace?)
}

/** In SharedPreferences, for the articles most recently read in: older places are forgotten. */
class StoredReadingPlaces(context: Context, private val now: () -> Long = System::currentTimeMillis) : ReadingPlaces {
    private val prefs: SharedPreferences = context.getSharedPreferences("reading-places", Context.MODE_PRIVATE)
    private val stored = MutableStateFlow(read().mapValues { it.value.first })
    override val places: StateFlow<Map<Long, ReadingPlace>> = stored

    @Synchronized
    override fun set(articleId: Long, place: ReadingPlace?) {
        if (stored.value[articleId] == place) return
        prefs.edit {
            if (place == null) {
                remove(articleId.toString())
            } else {
                putString(articleId.toString(), "${place.block}:${place.read}:${now()}")
                read().entries.filter { it.key != articleId }.sortedByDescending { it.value.second }.drop(KEEP - 1).forEach { remove(it.key.toString()) }
            }
        }
        stored.value = read().mapValues { it.value.first }
    }

    private fun read(): Map<Long, Pair<ReadingPlace, Long>> = prefs.all.mapNotNull { (key, value) ->
        val parts = (value as? String)?.split(':') ?: return@mapNotNull null
        val place = ReadingPlace(parts.getOrNull(0)?.toIntOrNull() ?: return@mapNotNull null, parts.getOrNull(1)?.toFloatOrNull() ?: return@mapNotNull null)
        (key.toLongOrNull() ?: return@mapNotNull null) to (place to (parts.getOrNull(2)?.toLongOrNull() ?: 0))
    }.toMap()

    private companion object {
        const val KEEP = 200
    }
}

/**
 * The place for [block] at the top of the screen: how much of what [script] says is before it.
 * [atEnd] is the whole article, whatever block the last screenful starts on.
 */
internal fun placeAt(script: ListenScript, block: Int, atEnd: Boolean): ReadingPlace {
    val sizes = script.blocks.map { b -> b.said.sumOf { it.length } }
    val all = sizes.sum()
    val read = if (atEnd || all == 0) 1f else sizes.take(block).sum().toFloat() / all
    return ReadingPlace(block, read)
}

/**
 * "11 min left of 24 min" for an article of [minutes] left at [place]; null when that's no news:
 * nothing read yet to the minute.
 */
internal fun minutesLeft(minutes: Double, place: ReadingPlace?): String? {
    place ?: return null
    val whole = maxOf(1L, minutes.roundToLong())
    val left = maxOf(1L, (minutes * (1 - place.read.coerceIn(0f, 1f))).roundToLong())
    return if (left < whole) "${minutesLabel(left.toDouble())} left of ${minutesLabel(whole.toDouble())}" else null
}

package com.app.newspaperss.ui.edition

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import com.app.newspaperss.core.listen.ListenScript
import com.app.newspaperss.data.ArticleState
import com.app.newspaperss.data.EditionContent
import com.app.newspaperss.listen.ListenPosition
import com.app.newspaperss.listen.ListenState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.roundToLong

/**
 * Where the reader stopped in an article: the [block] at the top of the screen, and how much of
 * the article is before it ([read], 0 to 1). A block, not a scroll offset, so it's the same
 * paragraph at another text size or on a turned screen. [line] is the first sentence Listen
 * says from there on: the voice starts from the same place.
 */
data class ReadingPlace(val block: Int, val read: Float, val line: Int = 0)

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
                putString(articleId.toString(), "${place.block}:${place.read}:${place.line}:${now()}")
                read().entries.filter { it.key != articleId }.sortedByDescending { it.value.second }.drop(KEEP - 1).forEach { remove(it.key.toString()) }
            }
        }
        stored.value = read().mapValues { it.value.first }
    }

    private fun read(): Map<Long, Pair<ReadingPlace, Long>> = prefs.all.mapNotNull { (key, value) ->
        val parts = (value as? String)?.split(':') ?: return@mapNotNull null
        if (parts.size != 4) return@mapNotNull null
        val place = ReadingPlace(parts[0].toIntOrNull() ?: return@mapNotNull null, parts[1].toFloatOrNull() ?: return@mapNotNull null, parts[2].toIntOrNull() ?: return@mapNotNull null)
        (key.toLongOrNull() ?: return@mapNotNull null) to (place to (parts[3].toLongOrNull() ?: 0))
    }.toMap()

    private companion object {
        const val KEEP = 200
    }
}

/** The id an article's place is kept by while it's still to read; one that's done opens at its top. */
fun placeKey(content: EditionContent): Long? =
    content.entry.articleId?.takeIf { content.state == ArticleState.NEW || content.state == ArticleState.IN_EDITION }

/**
 * The place for [block] at the top of the screen: how much of what [script] says is before it.
 * [atEnd] is the whole article, whatever block the last screenful starts on.
 */
internal fun placeAt(script: ListenScript, block: Int, atEnd: Boolean): ReadingPlace {
    val sizes = script.blocks.map { b -> b.said.sumOf { it.length } }
    val all = sizes.sum()
    val read = if (atEnd || all == 0) 1f else sizes.take(block).sum().toFloat() / all
    // A picture or a rule says nothing: from the next block that does.
    return ReadingPlace(block, read, script.lines.indexOfFirst { it.block >= block }.coerceAtLeast(0))
}

/**
 * Keeps each article's place up with the voice while Listen plays it, the screen on or off, so
 * reading picks up where listening stopped. Only ever onward: the voice resumed from where it was
 * paused, or come round to an article from the one before, is behind a reader who has read further,
 * and their place stays. [toRead] is the article at a page of an edition while it's still to be
 * read: not the closing page, an episode after the edition, or one that's done. [guessed] says
 * the voice's line there is only a guess (a transcript with no timings), which is no place to keep.
 */
suspend fun followTheVoice(
    states: Flow<ListenState>,
    places: ReadingPlaces,
    guessed: (editionId: Long, at: ListenPosition) -> Boolean = { _, _ -> false },
    toRead: suspend (editionId: Long, page: Int) -> Long?,
) {
    states.filter { it.playing && !it.between }.map { Triple(it.editionId, it.at, it.script) }.distinctUntilChanged().collect { (edition, at, script) ->
        val block = script?.lines?.getOrNull(at.line)?.block ?: return@collect
        // Still on its heading: nothing to come back to yet, and a place further in stays.
        if (edition == null || block <= 0 || guessed(edition, at)) return@collect
        val article = toRead(edition, at.page) ?: return@collect
        if ((places.places.value[article]?.line ?: -1) < at.line) places.set(article, placeAt(script, block, atEnd = false).copy(line = at.line))
    }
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

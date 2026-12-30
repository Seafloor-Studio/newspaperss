package com.app.newspaperss.ui.components

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.app.newspaperss.core.episodes.EpisodeKind
import com.app.newspaperss.data.EpisodePair
import com.app.newspaperss.listen.Outcome
import kotlin.math.roundToInt

/**
 * A kind's words for a reader: [said] as a reader would say it, after "It's…" in a report of a
 * wrong label, and [label] as a list shows it before naming the post it pairs with.
 */
private class KindWords(val said: String, val label: String)

private fun wordsFor(kind: EpisodeKind) = when (kind) {
    EpisodeKind.ARTICLE -> KindWords("An article", "Article")
    EpisodeKind.NOTES -> KindWords("Episode notes", "Episode notes")
    EpisodeKind.TRANSCRIPT -> KindWords("A transcript", "Transcript")
    EpisodeKind.AUDIO_VERSION -> KindWords("An audio version of another post", "Audio version")
}

fun kindName(kind: EpisodeKind): String = wordsFor(kind).said

fun labelName(kind: EpisodeKind): String = wordsFor(kind).label

/**
 * What a post is beside podcast episodes, in a few words for a list; null for an ordinary article
 * or one never judged. An article says something only when it's paired, and only once the pair's
 * kind is known: paired with a transcript it isn't the same as paired with its reading.
 */
fun episodeLabel(kind: EpisodeKind?, pair: EpisodePair?): String? = when (kind) {
    EpisodeKind.NOTES -> labelName(EpisodeKind.NOTES)
    EpisodeKind.TRANSCRIPT -> pair?.let { "Transcript of “${it.title}”" } ?: "Transcript of an episode"
    EpisodeKind.AUDIO_VERSION -> pair?.let { "Audio version of “${it.title}”" } ?: "Audio version of another post"
    EpisodeKind.ARTICLE -> when (pair?.episodeKind) {
        EpisodeKind.AUDIO_VERSION -> "Has an audio version"
        EpisodeKind.TRANSCRIPT -> "Its transcript is a separate post"
        else -> null
    }
    null -> null
}

/** Where a banner's link goes. */
enum class BannerLink { LISTENING_SETTINGS, SOURCE }

/** A banner above an article, with [linked] (a part of [text]) going to [link]. */
data class Banner(val text: String, val link: BannerLink? = null, val linked: String? = null)

private const val SETTINGS = "Settings › Listening"
private const val THIS_SOURCE = "this source"

/**
 * What the post is and what Listen does with it, from what Listen decided as the edition opened
 * ([outcome]), so the banner can't promise a recording that won't play. Null for a post Listen
 * reads like any other.
 *
 * @param titleAt the title of the edition's page that plays its recording instead.
 */
fun listenBanner(kind: EpisodeKind?, pair: EpisodePair?, outcome: Outcome?, titleAt: (Int) -> String?): Banner? {
    val title = pair?.title?.let { "“${isolated(shortened(it))}”" }
    fun quoted(page: Int) = titleAt(page)?.let { "“${isolated(shortened(it))}”" } ?: "another post"
    fun settings(before: String, kindName: String) = Banner("$before turn on $kindName in $SETTINGS.", BannerLink.LISTENING_SETTINGS, SETTINGS)
    fun sourceOff(before: String, what: String) = Banner("$before You've turned off $what for $THIS_SOURCE.", BannerLink.SOURCE, THIS_SOURCE)
    val why = (outcome as? Outcome.Read)?.why
    return when (kind) {
        EpisodeKind.NOTES -> {
            val head = "Episode notes."
            when {
                outcome == Outcome.AfterTheEdition -> Banner("$head The episode itself plays after the edition.")
                outcome is Outcome.PlaysWith && !outcome.atTheEnd -> Banner("$head Its transcript, ${quoted(outcome.page)}, plays the episode in its place.")
                outcome is Outcome.PlaysWith -> Banner("$head Its episode already plays after the edition, with ${quoted(outcome.page)}.")
                why == Outcome.Why.KIND_OFF -> settings("$head To play the episode itself after the edition,", "Episode notes")
                why == Outcome.Why.SOURCE_OFF -> sourceOff(head, "episode audio")
                else -> Banner("$head No episode audio found.")
            }
        }
        EpisodeKind.TRANSCRIPT -> {
            val head = title?.let { "Transcript of $it." } ?: "Transcript of an episode."
            when {
                outcome is Outcome.Plays -> Banner("$head Listen plays the episode in its place.")
                outcome is Outcome.PlaysWith -> Banner("$head Its episode plays with ${quoted(outcome.page)}.")
                why == Outcome.Why.KIND_OFF -> settings("$head To play the episode itself in its place,", "Transcripts")
                why == Outcome.Why.SOURCE_OFF -> sourceOff(head, "episode audio")
                why == Outcome.Why.PREVIEW -> Banner("$head Its audio is a ${maxOf(1, (((outcome as Outcome.Read).seconds ?: 0) / 60.0).roundToInt())}-min preview, so Listen reads it.")
                why == Outcome.Why.LENGTH_UNKNOWN -> Banner("$head Its episode's length isn't known, so Listen reads it.")
                why == Outcome.Why.LENGTH_MISMATCH -> Banner("$head Its audio doesn't match its length, so Listen reads it.")
                why == Outcome.Why.NO_AUDIO -> Banner("$head No episode audio found, so Listen reads it.")
                else -> Banner("$head Listen reads it.")
            }
        }
        EpisodeKind.AUDIO_VERSION -> {
            val head = "Audio version of ${title ?: "another post"}"
            when {
                outcome is Outcome.Plays -> Banner("$head. Listen plays it here.")
                outcome is Outcome.PlaysWith -> Banner("$head. Listen plays it with ${quoted(outcome.page)}.")
                why == Outcome.Why.KIND_OFF -> settings("$head. To play it,", "Narrated articles")
                why == Outcome.Why.SOURCE_OFF -> sourceOff("$head.", "recordings")
                why == Outcome.Why.NO_AUDIO -> Banner("$head, but no audio file found.")
                else -> Banner("$head. Listen reads it.")
            }
        }
        EpisodeKind.ARTICLE -> when (pair?.episodeKind) {
            EpisodeKind.TRANSCRIPT -> Banner("Its transcript is a separate post, $title.")
            EpisodeKind.AUDIO_VERSION -> articleBanner("Has an audio version, $title.", "in this post's place", outcome, ::quoted, ::settings, ::sourceOff)
            // Its own audio, when that's a reading of it.
            else -> outcome?.let { articleBanner("Has a recorded reading.", "in its place", it, ::quoted, ::settings, ::sourceOff) }
        }
        null -> null
    }
}

private fun articleBanner(
    head: String,
    place: String,
    outcome: Outcome?,
    quoted: (Int) -> String,
    settings: (String, String) -> Banner,
    sourceOff: (String, String) -> Banner,
): Banner = when {
    outcome is Outcome.Plays -> Banner("$head Listen plays it $place.")
    outcome is Outcome.PlaysWith -> Banner("$head It plays with ${quoted(outcome.page)}.")
    (outcome as? Outcome.Read)?.why == Outcome.Why.KIND_OFF -> settings("$head To play it $place,", "Narrated articles")
    (outcome as? Outcome.Read)?.why == Outcome.Why.SOURCE_OFF -> sourceOff(head, "recordings")
    else -> Banner(head)
}

/** [text] kept to its own direction: a right-to-left title would otherwise pull the quote and full stop after it. */
private fun isolated(text: String) = "\u2068$text\u2069"

/** [title] cut to the last whole word within [NOTE_TITLE] characters, when it's longer. */
private fun shortened(title: String): String {
    if (title.length <= NOTE_TITLE) return title
    val cut = title.take(NOTE_TITLE).let { if (title[NOTE_TITLE] == ' ') it else it.substringBeforeLast(' ', it) }
    return cut.trimEnd(',', ':', ';', ' ') + "…"
}

private const val NOTE_TITLE = 45

/**
 * [episodeLabel] under an article's title. Outlined rather than filled, so it reads on e-ink,
 * where a tinted background can vanish.
 */
@Composable
fun EpisodeLabelTag(label: String, modifier: Modifier = Modifier) {
    Text(
        label,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        // A pair's title can be long; the label is a pointer, not the title.
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier
            .padding(top = 4.dp)
            .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(4.dp))
            .padding(horizontal = 6.dp, vertical = 1.dp),
    )
}

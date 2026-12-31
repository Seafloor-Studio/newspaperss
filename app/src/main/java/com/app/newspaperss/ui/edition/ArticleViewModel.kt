package com.app.newspaperss.ui.edition

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.app.newspaperss.data.EditionContent
import com.app.newspaperss.data.EditionEntity
import com.app.newspaperss.data.EditionRepository
import com.app.newspaperss.data.FeedMoves
import com.app.newspaperss.listen.Outcome
import com.app.newspaperss.settings.PreviewTextSize
import com.app.newspaperss.settings.Settings
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest

/**
 * What the article view reads about its edition, each thing once: the edition's contents, the
 * edition itself, and what Listen would do with each page.
 *
 * @param listenOutcomes what Listen would do with each page that has a recording, as it would open
 *   the edition now; null when its book won't open.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ArticleViewModel(
    private val editions: EditionRepository,
    val editionId: Long,
    settings: Flow<Settings>,
    moving: Flow<FeedMoves.State>,
    private val listenOutcomes: suspend (editionId: Long) -> Map<Int, Outcome>?,
) : ViewModel() {
    // Kept up to date for as long as the article is on the back stack, not only while it shows:
    // coming back from a source's page, the first thing drawn is how things are, not how they
    // were, and the banners aren't hidden on the way back from the background.
    private fun <T> Flow<T>.shared(initial: T): StateFlow<T> = stateIn(viewModelScope, SharingStarted.Lazily, initial)

    /**
     * The edition's articles in book order; null until they're read. The page waits for that: an
     * article opens where it was left, which they say, not at the top and then there. Empty once
     * the edition is deleted under an open article: the page stays.
     */
    val contents: StateFlow<List<EditionContent>?> = editions.observeContents(editionId).shared(null)

    val edition: StateFlow<EditionEntity?> = editions.observe(editionId).shared(null)

    /** The edition's title, kept once it's known: the page of a deleted edition still has its heading. */
    val editionTitle: StateFlow<String?> = edition.mapNotNull { it?.title }.shared(null)

    val building: StateFlow<Boolean> = editions.observeBuilding().shared(false)
    val textSize: StateFlow<PreviewTextSize?> = settings.map<Settings, PreviewTextSize?> { it.previewTextSize }.shared(null)

    /**
     * Feeds being moved to tt-rss. One that's moved is kept, paused, while editions still take
     * from it, but Sources hides it: its page would offer settings nothing reads any more, and a
     * Resume that starts it fetching beside the tt-rss feed it became.
     */
    val moving: StateFlow<FeedMoves.State> = moving.shared(FeedMoves.State())

    private val shownAgain = MutableStateFlow(0)
    private var shown = false

    /** The screen is showing: after the first time, a source's switch may have changed, so the banners are worked out again. */
    fun onShown() {
        if (shown) shownAgain.value++
        shown = true
    }

    /**
     * What Listen would do with each page, worked out as it would open the edition: the banners
     * say that, not a guess of their own. Again when the ticks change or the screen comes back.
     * Null while it's worked out, so no banner shows one thing then another; a failure leaves the
     * banners to what the detector alone says.
     */
    val outcomes: StateFlow<Result<Map<Int, Outcome>>?> = combine(
        settings.map { it.recordings }.distinctUntilChanged(),
        // What they're worked out from: a length measured or a label changed after delivery, not
        // an article read, starred or synced, which would hide the banner each page.
        contents.filterNotNull().map { all -> all.map { listOf(it.entry.articleId, it.episodeKind, it.pair, it.audioSeconds, it.pairAudioSeconds, it.hasAudio, it.pairHasAudio) } }.distinctUntilChanged(),
        shownAgain,
    ) { _, judged, _ -> judged.isNotEmpty() }.transformLatest { any ->
        emit(null)
        if (!any) return@transformLatest
        emit(
            try {
                listenOutcomes(editionId)?.let { Result.success(it) } ?: Result.failure(IllegalStateException("no book"))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            },
        )
    }.shared(null)

    /** The edition's book, or null if it or the edition is gone. */
    suspend fun file(): File? = editions.byId(editionId)?.let(editions::fileOf)
}

package com.app.newspaperss.ui.edition

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.app.newspaperss.data.ArticleEnd
import com.app.newspaperss.data.ArticleState
import com.app.newspaperss.data.EditionFinish
import com.app.newspaperss.data.EditionMark
import com.app.newspaperss.data.finishOf
import com.app.newspaperss.data.EditionContent
import com.app.newspaperss.data.EditionEntity
import com.app.newspaperss.data.EditionRepository
import com.app.newspaperss.data.EditionStatus
import com.app.newspaperss.data.SourceRepository
import com.app.newspaperss.ui.sources.HELD_NOTICE
import com.app.newspaperss.delivery.KindleSend
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import com.app.newspaperss.listen.EpisodeAfter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

data class EditionDetail(
    /** Null if the edition doesn't exist (any more). */
    val edition: EditionEntity?,
    val contents: List<EditionContent>,
    /** The EPUB, or null if it was never written or has been deleted. */
    val file: File?,
) {
    /**
     * A delivered edition's articles can be starred to bring them back. Not one already in an
     * unsent edition, which is going out anyway, nor one whose source was removed.
     */
    fun canStar(content: EditionContent): Boolean =
        edition?.status == EditionStatus.DELIVERED && content.entry.articleId != null &&
            content.state != null && content.state != ArticleState.IN_EDITION

    fun isStarred(content: EditionContent): Boolean = canStar(content) && content.starredAt != null

    /** How a ready edition finished by itself, from the contents on screen, or null while it's ready to send. */
    val finish: EditionFinish? =
        if (edition?.status == EditionStatus.READY) finishOf(contents.map { EditionMark(edition.id, it.state, it.ending) }) else null
}

/**
 * A tap in the contents left the edition with nothing to send: said once, with an Undo that puts
 * the article tapped back as it was ([ending] as [EditionRepository.undoMark] takes it). [seq]
 * makes each its own, even of the same article twice.
 */
data class FinishedNotice(val finish: EditionFinish, val articleId: Long, val ending: ArticleEnd?, val seq: Long) {
    val text: String get() = when (finish) {
        EditionFinish.READ -> "Edition read: nothing left to send"
        EditionFinish.SKIPPED -> "Edition skipped: nothing left to send"
    }
}

class EditionDetailViewModel(
    private val editions: EditionRepository,
    private val id: Long,
    sentToKindle: Flow<Map<Long, KindleSend>> = flowOf(emptyMap()),
    /** The episodes Listen plays after this edition, with how far each was heard as it changes. */
    episodesAfter: (editionId: Long) -> Flow<List<EpisodeAfter>> = { flowOf(emptyList()) },
    /** Takes down this edition's notification once it's deleted. */
    private val dismissNotification: (Long) -> Unit,
) : ViewModel() {
    val episodes: StateFlow<List<EpisodeAfter>> = episodesAfter(id).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** How it was just sent to a Kindle, if it was: Amazon can take a few minutes to deliver it. */
    val sentToKindle: StateFlow<KindleSend?> = sentToKindle.map { it[id] }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val detail: StateFlow<EditionDetail?> = combine(editions.observe(id), editions.observeContents(id)) { edition, contents ->
        EditionDetail(edition, contents, edition?.let(editions::fileOf))
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** An edition is being made: unstarring waits (see [com.app.newspaperss.data.BUILD_HOLD]). */
    val building: StateFlow<Boolean> = editions.observeBuilding().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    fun setStarred(articleId: Long, starred: Boolean) {
        viewModelScope.launch { editions.setStarred(articleId, starred) }
    }

    private val _notice = MutableStateFlow<String?>(null)
    /** Why a tap on a mark changed nothing, or null. The screen shows it once and calls [noticeShown]. */
    val notice: StateFlow<String?> = _notice.asStateFlow()

    fun noticeShown() {
        _notice.value = null
    }

    private var notices = 0L
    private val _finished = MutableStateFlow<FinishedNotice?>(null)
    /** The edition just finished by a tap here, to say with its Undo; the screen calls [finishedNoticeEnded]. */
    val finishedNotice: StateFlow<FinishedNotice?> = _finished.asStateFlow()

    fun finishedNoticeEnded(notice: FinishedNotice) {
        if (_finished.value == notice) _finished.value = null
    }

    /** An article's mark tapped: done on its own, or back for an edition (see [EditionRepository.toggleDone]). */
    fun toggleDone(articleId: Long) {
        // As the reader saw them when tapping: that's what Undo goes back to.
        val shown = detail.value
        val row = shown?.contents?.firstOrNull { it.entry.articleId == articleId }
        viewModelScope.launch {
            when (editions.toggleDone(id, articleId)) {
                SourceRepository.Toggled.HELD -> _notice.value = HELD_NOTICE
                SourceRepository.Toggled.CHANGED -> {
                    val finish = editions.finished(id)
                    val state = row?.state
                    // Only the tap that changed what the edition says; any other takes a waiting Undo down.
                    _finished.value = if (finish != null && finish != shown?.finish && state != null) {
                        val wasDone = state != ArticleState.NEW && state != ArticleState.IN_EDITION
                        FinishedNotice(finish, articleId, row.ending.takeIf { wasDone }, ++notices)
                    } else null
                }
                SourceRepository.Toggled.UNCHANGED -> {}
            }
        }
    }

    fun undoFinish(notice: FinishedNotice) {
        viewModelScope.launch {
            if (editions.undoMark(id, notice.articleId, notice.ending) == SourceRepository.Toggled.HELD) _notice.value = HELD_NOTICE
        }
    }

    private val _deleted = MutableStateFlow(false)
    /**
     * True once [delete] has deleted it, for the screen to leave. A state, not a callback: the
     * screen may have been recreated (a rotation) while it was deleting.
     */
    val deleted: StateFlow<Boolean> = _deleted.asStateFlow()

    fun delete() {
        viewModelScope.launch {
            if (editions.delete(id)) {
                dismissNotification(id)
                _deleted.value = true
            }
        }
    }

    fun markSent() {
        viewModelScope.launch { editions.markSentByHand(id) }
    }

    /** The mail app was opened to email this edition to the reader's Kindle, which counts as sent. */
    fun markEmailed() {
        viewModelScope.launch { editions.markEmailedToKindle(id) }
    }

    fun markNotSent() {
        viewModelScope.launch { editions.markNotSent(id) }
    }

    private val _copied = MutableStateFlow<String?>(null)
    /** What became of the last Save a copy, to say once; [copySaid] clears it. */
    val copied: StateFlow<String?> = _copied.asStateFlow()

    fun copySaid() {
        _copied.value = null
    }

    /**
     * Copies the edition's book to [uri], a file the reader made with the system's save dialog.
     * In the view model, so turning the phone mid-copy doesn't leave half a book.
     */
    fun saveCopy(resolver: ContentResolver, uri: Uri) {
        viewModelScope.launch {
            // Not [detail]: after Android ends the app while the save dialog is open, the answer
            // comes before the edition has loaded again.
            val file = editions.observe(id).first()?.let(editions::fileOf)
            _copied.value = try {
                withContext(Dispatchers.IO) {
                    if (file == null) throw IOException("the book is gone")
                    // "w", not "wt": the dialog's file is new and empty, and some cloud providers refuse "wt".
                    resolver.openOutputStream(uri, "w")?.use { out -> file.inputStream().use { it.copyTo(out) } } ?: throw IOException("no stream")
                }
                "Saved a copy."
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                // The save dialog has already made the file: an empty or half a book would fail to
                // open on whatever reads it next.
                withContext(Dispatchers.IO) { runCatching { DocumentsContract.deleteDocument(resolver, uri) } }
                "Couldn't save the copy."
            }
        }
    }
}

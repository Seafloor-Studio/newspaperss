package com.app.newspaperss.ui.edition

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.app.newspaperss.data.ArticleState
import com.app.newspaperss.data.EditionFinish
import com.app.newspaperss.data.EditionMark
import com.app.newspaperss.data.finishOf
import com.app.newspaperss.data.finishedSince
import com.app.newspaperss.data.EditionContent
import com.app.newspaperss.data.EditionEntity
import com.app.newspaperss.data.EditionRepository
import com.app.newspaperss.data.EditionStatus
import com.app.newspaperss.data.MarkTap
import com.app.newspaperss.data.SourceRepository
import com.app.newspaperss.data.steppedMark
import com.app.newspaperss.edition.EditionBuilder
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flatMapLatest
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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

    /**
     * How the edition finished by itself: a ready one from the contents on screen; one let go for
     * a newer edition since from its note, or, let go as not sent, from the contents once the
     * articles it gave back are all done. Null while it's ready to send, and for any other edition.
     */
    val finish: EditionFinish? = when (edition?.status) {
        EditionStatus.READY -> finishShown(edition, finishOf(marks()))
        EditionStatus.FAILED -> finishShown(edition, finishedSince(marks(), starred = contents.any { it.state != null && it.starredAt != null }))
        else -> null
    }

    /** How a ready edition would have finished once the mark of [articleId] is tapped, by the contents on screen. */
    fun finishAfterTap(articleId: Long): EditionFinish? =
        if (edition?.status == EditionStatus.READY) finishOf(marks(tapped = articleId)) else null

    private fun marks(tapped: Long? = null) = contents.map {
        val state = it.state
        val (stateNow, endingNow) = if (state != null && it.entry.articleId == tapped) steppedMark(state, it.ending) else state to it.ending
        EditionMark(it.entry.editionId, stateNow, endingNow)
    }
}

/**
 * A tap in the contents left the edition with nothing to send: said once, with an Undo that puts
 * the article tapped back as it was ([EditionRepository.undoMark]). [seq] makes each its own,
 * even of the same article twice.
 */
data class FinishedNotice(val finish: EditionFinish, val tap: MarkTap, val seq: Long) {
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
    /** Editions go to a folder by themselves: one whose copy failed offers to try again. */
    savesToFolder: Flow<Boolean> = flowOf(false),
    /** [com.app.newspaperss.edition.EditionRun.saveToFolder]. */
    private val saveToFolder: suspend (editionId: Long) -> String? = { null },
    /** Takes down this edition's notification once it's deleted. */
    private val dismissNotification: (Long) -> Unit,
) : ViewModel() {
    val savesToFolder: StateFlow<Boolean> = savesToFolder.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    private val _savingToFolder = MutableStateFlow(false)
    /** A copy to the folder asked for here is under way: its button waits. */
    val savingToFolder: StateFlow<Boolean> = _savingToFolder.asStateFlow()

    fun saveToFolderAgain() {
        if (!_savingToFolder.compareAndSet(expect = false, update = true)) return
        viewModelScope.launch {
            try {
                saveToFolder(id)
            } finally {
                _savingToFolder.value = false
            }
        }
    }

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

    /**
     * The edition just finished by a tap here, to say with its Undo; the screen calls
     * [finishedNoticeEnded]. Only while that tap can still be undone: once the edition is sent or
     * let go, or the article marked again from anywhere, it's gone for good. Watched whether or
     * not the screen is in front (a share sheet may be over it), so it's gone before the screen
     * is back, not a moment after.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val finishedNotice: StateFlow<FinishedNotice?> = _finished.flatMapLatest { notice ->
        if (notice == null) flowOf(null) else editions.observeUndoable(id, notice.tap).map { stands ->
            if (!stands) _finished.compareAndSet(notice, null)
            notice.takeIf { stands }
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    fun finishedNoticeEnded(notice: FinishedNotice) {
        _finished.compareAndSet(notice, null)
    }

    private val expected = MutableStateFlow<EditionFinish?>(null)

    /**
     * How the edition finished, where a snackbar says so or is about to ([finishedNotice]): the
     * screen's status line leaves those words to it, so TalkBack says them once. Set as the mark
     * is tapped, before the edition's words change.
     */
    val saidBySnackbar: StateFlow<EditionFinish?> = combine(expected, _finished) { expected, notice -> notice?.finish ?: expected }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /**
     * One tap's write, its finish check and its notice at a time. Two quick taps otherwise
     * overlap: the first one's check sees the second's write, and its notice, carrying its own
     * article, can land last, so Undo takes back the wrong tap.
     */
    private val taps = Mutex()
    private var tapsMade = 0L

    /** An article's mark tapped: done on its own, or back for an edition (see [EditionRepository.toggleDone]). */
    fun toggleDone(articleId: Long) {
        // As the reader saw it when tapping: a tap says something only if it changes that.
        val shown = detail.value
        expected.value = shown?.finishAfterTap(articleId)?.takeIf { it != shown.finish }
        val tapNo = ++tapsMade
        viewModelScope.launch { taps.withLock {
            val (toggled, tap) = editions.tapMark(id, articleId)
            when (toggled) {
                SourceRepository.Toggled.HELD -> _notice.value = HELD_NOTICE
                SourceRepository.Toggled.CHANGED -> {
                    val finish = editions.finished(id)
                    // Only the tap that changed what the edition says; any other takes a waiting Undo down.
                    _finished.value = if (finish != null && finish != shown?.finish && tap != null) FinishedNotice(finish, tap, ++notices) else null
                }
                SourceRepository.Toggled.UNCHANGED -> {}
            }
            // A later tap waiting for the lock has set its own.
            if (tapNo == tapsMade) expected.value = null
        } }
    }

    fun undoFinish(notice: FinishedNotice) {
        viewModelScope.launch {
            taps.withLock { if (editions.undoMark(id, notice.tap) == SourceRepository.Toggled.HELD) _notice.value = HELD_NOTICE }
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

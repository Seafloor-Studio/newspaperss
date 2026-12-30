package com.app.newspaperss.edition

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import com.app.newspaperss.data.EditionRepository
import com.app.newspaperss.data.EditionStatus
import com.app.newspaperss.data.FeedSync
import com.app.newspaperss.delivery.EditionIntents
import com.app.newspaperss.delivery.FolderDelivery
import com.app.newspaperss.delivery.FolderWriter
import com.app.newspaperss.notify.EditionNotifier
import com.app.newspaperss.settings.DeliveryMethod
import com.app.newspaperss.settings.Device
import com.app.newspaperss.settings.Settings
import com.app.newspaperss.settings.SettingsStore
import kotlinx.coroutines.flow.first
import java.time.Duration
import java.time.Instant
import java.time.ZoneId

/** One edition from start to finish: sync, build, deliver, tell the reader. */
class EditionRun(
    private val settings: SettingsStore,
    private val sync: FeedSync,
    private val builder: EditionBuilder,
    private val editions: EditionRepository,
    private val folder: FolderWriter,
    private val notifier: EditionNotifier,
    private val now: () -> Instant = Instant::now,
    /** An edition was built and delivered (or left to send): its podcast is asked for here. */
    private val onBuilt: suspend (editionId: Long, scheduled: Boolean) -> Unit = { _, _ -> },
) {
    /**
     * @param scheduled true for the timed run. Only then does a shared edition
     *   get a "ready" notification; someone who tapped "Make one now" is
     *   already looking at it.
     * @param dueAt when a timed edition is due, which is what it's titled and dated for.
     * @param deadline when to stop fetching articles and write the edition with what it has.
     * @param finalAttempt false when the worker will retry an [BuildResult.Unreachable] timed run,
     *   so the reader isn't told of a failure that a retry minutes later may undo.
     */
    suspend fun run(
        scheduled: Boolean, onProgress: (Int) -> Unit = {}, dueAt: Instant? = null, finalAttempt: Boolean = true, deadline: Instant? = null,
    ): BuildResult {
        val s = settings.current()
        val synced = sync.syncAll()
        // The edition after this one, which decides which articles have their last chance in this.
        val next = if (s.scheduleEnabled) s.schedule.nextAfter((dueAt ?: now()).plusSeconds(60).atZone(ZoneId.systemDefault()))?.toInstant() else null
        val built = builder.build(s.edition, dueAt, deadline, next, onProgress)
        // "Nothing new" when every source failed would hide the failure.
        val result = if (built == BuildResult.NothingNew && synced.sources > 0 && synced.failedSources == synced.sources) {
            BuildResult.Unreachable(synced.sources)
        } else built
        when (result) {
            is BuildResult.Built -> {
                deliver(result.editionId, s, scheduled)
                // The paper is made and delivered: nothing after it can fail the run.
                try {
                    onBuilt(result.editionId, scheduled)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("EditionRun", "After the build: ${e.javaClass.name}")
                }
            }
            is BuildResult.Failed -> if (scheduled) notifier.problem("Today's edition couldn't be made", result.reason)
            is BuildResult.Unreachable -> if (scheduled && finalAttempt) notifier.problem("No new edition", result.reason)
            // Quiet, but said: otherwise a timed paper that doesn't come looks like the app broke.
            // Not when one came recently (made by hand just before): that one is the news.
            BuildResult.NothingNew -> if (scheduled) {
                // One finished on the phone and let go since was made, and read, like one that was sent.
                val made = editions.observeAll().first().filter {
                    it.status == EditionStatus.READY || it.status == EditionStatus.DELIVERED || EditionBuilder.finishedWhenReleased(it) != null
                }
                val latest = made.firstOrNull()
                if (latest == null || latest.createdAt.isBefore(now().minus(RECENT))) notifier.nothingNew(firstEver = latest == null)
            }
        }
        // Read now, not from [s]: a build takes minutes, and the reader may have chosen meanwhile.
        editions.pruneFiles(settings.current().keepEditions)
        return result
    }

    private companion object {
        val RECENT: Duration = Duration.ofHours(12)
    }

    /** One copy at a time: a second tap, or the edition's page and Today both asking, would put two books in the folder. */
    private val folderLock = Mutex()

    /**
     * Copies a ready edition into the reader's folder and marks it delivered. A failure is kept
     * on the edition, so its card can say why and offer this again.
     *
     * @return why it failed, or null when it's saved or there was nothing to do: the edition
     *   isn't ready any more, its file is gone, or editions no longer go to a folder.
     */
    suspend fun saveToFolder(editionId: Long): String? = saveToFolder(editionId, settings.current())

    /** [s] is the build's own reading of the settings, so what it saves and what it then says agree. */
    private suspend fun saveToFolder(editionId: Long, s: Settings): String? = folderLock.withLock {
        val folderUri = s.folderUri?.takeIf { s.delivery == DeliveryMethod.FOLDER } ?: return null
        val edition = editions.byId(editionId)?.takeIf { it.status == EditionStatus.READY } ?: return null
        val file = editions.fileOf(edition) ?: return null
        // Copied and marked delivered together: cancelled between the two (WorkManager's time
        // limit, the network constraint lost, the reader leaving the screen), the book would be
        // in the folder while the edition stayed unsent, and the next build would put the same
        // articles in another.
        withContext(NonCancellable) {
            folder.deliver(file, folderUri, FolderDelivery.fileName(edition.title), EditionIntents.EPUB_MIME)
                // Only if it's still ready: tapped while an edition is being made, the copy can end
                // after that build let this one go and took its articles, which mustn't then be
                // marked as sent. A failure leaves it ready: it can still be sent by hand.
                .also { if (it == null) editions.markDelivered(editionId, onlyIfReady = true) else editions.folderSaveFailed(editionId, it) }
        }
    }

    private suspend fun deliver(editionId: Long, s: Settings, scheduled: Boolean) {
        val edition = editions.byId(editionId) ?: return
        val file = editions.fileOf(edition) ?: return
        if (s.delivery == DeliveryMethod.FOLDER && s.folderUri != null) {
            val error = saveToFolder(editionId, s)
            if (error == null) {
                // Deleted while its file was being copied: no news about an edition that's gone.
                if (editions.byId(editionId)?.status != EditionStatus.DELIVERED) return
                notifier.editionDelivered(edition, s.folderName ?: "your folder")
            } else {
                notifier.problem("${edition.title} wasn't sent", error)
            }
        } else if (scheduled && editions.byId(editionId)?.status == EditionStatus.READY) {
            notifier.editionReady(edition, file, openInstead = s.device == Device.BOOX, byEmail = s.kindleEmailTarget != null)
        }
    }
}

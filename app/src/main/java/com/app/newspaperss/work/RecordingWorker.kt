package com.app.newspaperss.work

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.app.newspaperss.container
import com.app.newspaperss.listen.RecordingDownloads
import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit

/**
 * Downloads the recordings Listen plays ([RecordingDownloads.run]). Stopped by Android's time
 * limit on work or a lost connection, it carries on from what had arrived when it runs again.
 */
class RecordingWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = try {
        if (applicationContext.container.recordingDownloads.run()) Result.retry() else Result.success()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // Not a failure: work appended behind this one would be cancelled with it.
        Log.w("RecordingWorker", "Downloading recordings: ${e.javaClass.name}")
        Result.success()
    }

    companion object {
        internal const val UNIQUE = "recordings"

        /**
         * Wi-Fi (any connection that isn't metered) only, unless [mobileData]. With [replace],
         * the reader changed how recordings are downloaded: this takes the place of a run waiting
         * for the wrong connection, or one under way, which carries on from what had arrived.
         * Otherwise a run that hasn't started is enough, since it looks for what's wanted when it
         * does, and one under way gets another behind it: it may be past the edition just made.
         */
        fun enqueue(context: Context, mobileData: Boolean, replace: Boolean) {
            val request = OneTimeWorkRequestBuilder<RecordingWorker>()
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(if (mobileData) NetworkType.CONNECTED else NetworkType.UNMETERED)
                        .build(),
                )
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 2, TimeUnit.MINUTES)
                .build()
            val work = WorkManager.getInstance(context)
            val policy = when {
                replace -> ExistingWorkPolicy.REPLACE
                work.getWorkInfosForUniqueWork(UNIQUE).get().any { it.state == WorkInfo.State.RUNNING } -> ExistingWorkPolicy.APPEND_OR_REPLACE
                else -> ExistingWorkPolicy.KEEP
            }
            work.enqueueUniqueWork(UNIQUE, policy, request)
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(UNIQUE)
        }
    }
}

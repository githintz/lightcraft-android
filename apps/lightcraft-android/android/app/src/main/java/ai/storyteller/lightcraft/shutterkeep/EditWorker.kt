package ai.storyteller.lightcraft.shutterkeep

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.githin.nikontransfer.cloud.CloudException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * Sends the edit records [EditSync] queued, once there is a network, also with LightCraft closed.
 * They stay queued while LightCraft is unlinked or the library needs a newer LightCraft.
 */
class EditWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val app = applicationContext
        if (!Shutterkeep.linked(app) || Shutterkeep.state(app).value.readOnly) return@withContext Result.success()
        if (EditSync.waiting(app) == 0 && CullSync.waiting(app) == 0) return@withContext Result.success()
        try {
            // the app's one open library: a second copy of a large library's index runs out of memory
            val sent = Awake.during(app, "edits") {
                CloudLibrary.withLibrary(app) { sync ->
                    if (!sync.writable) return@withLibrary 0
                    EditSync.send(app, sync).also { CloudLibrary.sendMarks(app, sync) }
                }
            }
            Log.i(TAG, "$sent edit(s) sent")
            Result.success()
        } catch (e: Shutterkeep.Unlinked) {
            Result.success()
        } catch (e: CloudException) {
            Log.w(TAG, "edits not sent", e)
            if (runAttemptCount < 10) Result.retry() else Result.failure()
        } catch (e: IllegalStateException) {
            Log.w(TAG, "edits not sent", e)
            Result.success()
        }
    }

    companion object {
        private const val TAG = "ShutterkeepEdits"
        private const val WORK = "shutterkeep-edits"

        fun schedule(context: Context) {
            val request = OneTimeWorkRequestBuilder<EditWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(WORK)
        }
    }
}

package ai.storyteller.lightcraft.shutterkeep

import ai.storyteller.lightcraft.LightcraftApplication
import android.content.Context
import android.content.pm.ServiceInfo
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf

/**
 * The open app's refresh of the Shutterkeep library ([CloudLibrary.refresh] with the engine:
 * adding new photos, getting their pictures, taking other devices' edits), run as foreground work
 * with its notification, so it goes on when the screen locks or LightCraft is in the background.
 */
class ImportWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun getForegroundInfo(): ForegroundInfo =
        ForegroundInfo(NOTIFICATION, CloudLibrary.notification(applicationContext, "Reading the Shutterkeep library", 0, 0), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

    override suspend fun doWork(): Result {
        val app = applicationContext
        if (!Shutterkeep.linked(app)) return Result.success()
        runCatching { setForeground(getForegroundInfo()) }.onFailure { Log.w(TAG, "no foreground: $it") }
        val engine = (app as LightcraftApplication).engine.await().getOrNull() ?: return Result.success()
        CloudLibrary.refresh(app, engine, force = inputData.getBoolean(FORCE, false), busy = CloudLibrary.busy) {
            CloudLibrary.changed()
        }
        // photos that came in are looked at for searching by words
        ai.storyteller.lightcraft.search.PhotoSearch.nudge(app)
        return Result.success()
    }

    companion object {
        private const val TAG = "ShutterkeepImport"
        private const val WORK = "shutterkeep-import"
        private const val FORCE = "force"

        /** The same as [CloudLibrary]'s refresh notification, so the two are one. */
        private const val NOTIFICATION = 5103

        /** Refresh in the background now ([force]: even when it was done a few minutes ago); one at a time. */
        fun start(context: Context, force: Boolean) {
            val request = OneTimeWorkRequestBuilder<ImportWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setInputData(workDataOf(FORCE to force))
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK, ExistingWorkPolicy.KEEP, request)
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(WORK)
        }
    }
}

package ai.storyteller.lightcraft.shutterkeep

import android.content.Context
import android.content.pm.ServiceInfo
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * Every few hours, on Wi-Fi, while LightCraft is linked: reads the Shutterkeep library and gets
 * the pictures of photos that have none yet (from Shutterkeep's thumbnail packs first), so they
 * show at once the next time LightCraft opens. It doesn't touch LightCraft's library itself (only
 * the open app does). Shows a notification while it works.
 */
class LibraryWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun getForegroundInfo(): ForegroundInfo =
        ForegroundInfo(NOTIFICATION, CloudLibrary.notification(applicationContext, "Reading the Shutterkeep library", 0, 0), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

    override suspend fun doWork(): Result {
        if (!Shutterkeep.linked(applicationContext)) return Result.success()
        runCatching { setForeground(getForegroundInfo()) }.onFailure { Log.w("ShutterkeepLibrary", "no foreground: $it") }
        CloudLibrary.refresh(applicationContext, engine = null, force = true)
        return Result.success()
    }

    companion object {
        private const val WORK = "shutterkeep-library"

        /** The same as [CloudLibrary]'s refresh notification, so one replaces the other. */
        private const val NOTIFICATION = 5103

        /** Every 6 hours, on Wi-Fi (any network with "Use mobile data" on); none with "Check in the background" off. */
        fun schedule(context: Context) {
            val settings = LibrarySettings.get(context)
            if (!settings.background) return cancel(context)
            val network = if (settings.mobileData) NetworkType.CONNECTED else NetworkType.UNMETERED
            val request = PeriodicWorkRequestBuilder<LibraryWorker>(6, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(network).build())
                .build()
            // UPDATE: a schedule made by an older version takes the new conditions
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.UPDATE, request)
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(WORK)
        }
    }
}

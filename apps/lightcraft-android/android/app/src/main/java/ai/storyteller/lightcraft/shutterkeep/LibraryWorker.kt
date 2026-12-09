package ai.storyteller.lightcraft.shutterkeep

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * Every few hours, with a network, while LightCraft is linked: reads the Shutterkeep library and
 * fetches the previews of photos new there, so they join LightCraft's library quickly the next time
 * it opens. It doesn't touch LightCraft's library itself (only the open app does).
 */
class LibraryWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        if (!Shutterkeep.linked(applicationContext)) return Result.success()
        CloudLibrary.refresh(applicationContext, engine = null, force = true)
        return Result.success()
    }

    companion object {
        private const val WORK = "shutterkeep-library"

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<LibraryWorker>(6, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.KEEP, request)
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(WORK)
        }
    }
}

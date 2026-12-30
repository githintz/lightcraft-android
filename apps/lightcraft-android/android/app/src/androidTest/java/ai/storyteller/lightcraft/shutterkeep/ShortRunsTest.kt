package ai.storyteller.lightcraft.shutterkeep

import android.content.Context
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

/**
 * Many short background runs with a notification, one beginning as the other ends. With WorkManager
 * 2.10.0 to 2.10.4 the end of one could stop the service the next had just asked for, and Android
 * then closed the app ("startForegroundService() did not then call startForeground()").
 */
@RunWith(AndroidJUnit4::class)
class ShortRunsTest {
    @Test
    fun runsThatFollowEachOtherDontCloseTheApp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        SaveWorker.createChannel(context)
        val works = WorkManager.getInstance(context)
        val chains = (0 until 3).map { List(25) { OneTimeWorkRequestBuilder<ShortRun>().build() } }
        chains.forEach { runs -> runs.drop(1).fold(works.beginWith(runs.first())) { chain, next -> chain.then(next) }.enqueue() }
        val all = chains.flatten().map { it.id }
        val until = System.currentTimeMillis() + 90_000
        fun states() = all.map { works.getWorkInfoById(it).get(10, TimeUnit.SECONDS)?.state }
        while (states().any { it != WorkInfo.State.SUCCEEDED } && System.currentTimeMillis() < until) Thread.sleep(300)
        assertEquals(List(all.size) { WorkInfo.State.SUCCEEDED }, states())
        // (Android tells the app only a moment later)
        Thread.sleep(1500)
    }
}

/** Shows a notification and is done at once. */
class ShortRun(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val n = NotificationCompat.Builder(applicationContext, SaveWorker.CHANNEL).setSmallIcon(android.R.drawable.stat_sys_upload).setContentTitle("Short run").build()
        setForeground(ForegroundInfo(5190, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC))
        return Result.success()
    }
}

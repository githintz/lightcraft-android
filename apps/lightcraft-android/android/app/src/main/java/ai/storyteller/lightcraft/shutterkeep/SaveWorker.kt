package ai.storyteller.lightcraft.shutterkeep

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.githin.nikontransfer.cloud.CloudException
import com.githin.nikontransfer.cloud.FileSource
import com.githin.nikontransfer.cloud.PhotoFile
import com.githin.nikontransfer.cloud.UploadResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Sends the saves waiting in the [Outbox] into the library Shutterkeep manages, encrypted, in
 * `LightCraft/<year>/<day>`, spread over its storage accounts as Shutterkeep's settings say. The
 * library's index is saved every few files and at the end; a save leaves the phone only once the
 * library holds it.
 *
 * Before sending, the link file is read again ([LinkedLibrary.refresh]): a library Shutterkeep
 * changed is followed, an unlinked LightCraft stops, and one a newer Shutterkeep changed keeps its
 * saves waiting until LightCraft is updated. Accounts this phone can't reach are left untouched.
 */
class SaveWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val app = context.applicationContext
    private var lastNotified = 0L

    override suspend fun getForegroundInfo(): ForegroundInfo = foreground(null, 0, 0)

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        if (!Shutterkeep.linked(app)) return@withContext Result.success()
        val outbox = Shutterkeep.outbox(app)
        if (outbox.count() == 0) return@withContext Result.success()
        // long uploads run as a foreground service; when Android won't allow one now, carry on anyway
        runCatching { setForeground(getForegroundInfo()) }.onFailure { Log.w(TAG, "no foreground: $it") }
        try {
            Awake.during(app, "saves") { CloudLibrary.sending(app) { sync -> run(sync, outbox) } }
            Result.success()
        } catch (e: CloudException.Transient) {
            Log.w(TAG, "will retry", e)
            Shutterkeep.report(app, "Waiting to try again: ${e.message}")
            if (runAttemptCount < 8) Result.retry() else Result.failure()
        } catch (e: Shutterkeep.Unlinked) {
            // (its own notification says so already: Shutterkeep.notifyUnlinked)
            Shutterkeep.report(app, "No longer linked to Shutterkeep, so saving there stopped. Waiting saves are kept until you link again or discard them.", problem = true)
            Result.failure()
        } catch (e: CloudException.NeedsUpdate) {
            Shutterkeep.update(app) { it.copy(readOnly = true) }
            stop("${e.message} The waiting saves are kept until then.")
        } catch (e: CloudException.QuotaExceeded) {
            stop("No room left in the cloud storage. Free some space, or add an account in Shutterkeep.")
        } catch (e: CloudException) {
            Log.w(TAG, "stopped", e)
            stop(e.message ?: e.javaClass.simpleName)
        } catch (e: IllegalStateException) {
            stop(e.message ?: "not linked")
        } finally {
            app.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION)
        }
    }

    private fun stop(message: String): Result {
        Shutterkeep.report(app, message, problem = true)
        notifyProblem(message)
        return Result.failure()
    }

    private suspend fun run(sync: com.githin.nikontransfer.cloud.DriveSync, outbox: Outbox) {
        if (!sync.writable) throw CloudException.NeedsUpdate("A newer Shutterkeep changed the library: update LightCraft to save to it.")
        val queue = outbox.pending()
        var saved = 0
        var already = 0
        var lastSave = System.currentTimeMillis()
        // sent, but the library holds them only once its index is saved: until then the phone's copies stay
        val sent = mutableListOf<Outbox.Item>()
        // their thumbnails (made from the phone's copy), packed for Shutterkeep and other devices
        val thumbs = ExportThumbs(sync)
        suspend fun checkpoint() {
            progress("Saving the library's index", 0, 0)
            CloudLibrary.withLibrary(app) { now ->
                // (linked to another library meanwhile: what was sent isn't in it)
                if (now !== sync) throw CloudException.Transient("the library changed while photos were being saved")
                thumbs.flush()
                sync.save()
            }
            sent.forEach(outbox::remove)
            sent.clear()
            lastSave = System.currentTimeMillis()
        }
        for ((index, item) in queue.withIndex()) {
            if (isStopped) break
            if (!item.file.isFile) continue
            val label = "${index + 1} of ${queue.size}: ${item.name}"
            val photo = PhotoFile(item.name, FileSource(item.file), item.day)
            val onProgress = { phase: String, done: Long, total: Long -> progress("$phase $label", done, total) }
            // an edited version of a library photo goes beside it, into its album's Edited folder;
            // when that photo has gone from the library, into LightCraft's own folders as before
            val result = item.forEntry?.let { entry ->
                try {
                    sync.uploadEdited(entry, photo, Shutterkeep.options, onProgress, replace = item.replace)
                } catch (e: CloudException.NotFound) {
                    null
                }
            } ?: sync.upload(photo, Shutterkeep.options, onProgress = onProgress)
            if (result is UploadResult.AlreadyThere) already++ else saved++
            if (result is UploadResult.Stored) thumbs.add(result.entryId, item.name, FileSource(item.file))
            sent += item
            if (sent.size >= SAVE_EVERY_FILES || System.currentTimeMillis() - lastSave > SAVE_EVERY_MS) checkpoint()
        }
        checkpoint()
        Shutterkeep.update(app) { it.copy(saved = it.saved + saved) }
        val left = outbox.count()
        Shutterkeep.report(
            app,
            buildString {
                append(if (saved == 1) "1 photo saved to Shutterkeep" else "$saved photos saved to Shutterkeep")
                if (already > 0) append(", $already already there")
                if (left > 0) append(", $left waiting")
                append('.')
            },
        )
        // anything saved while this run was going: another run picks it up
        if (left > 0 && !isStopped) Shutterkeep.schedule(app)
    }

    // called from the upload's progress callback, which isn't a coroutine
    private fun progress(text: String, done: Long, total: Long) {
        val now = System.currentTimeMillis()
        if (now - lastNotified < 500 && done != total) return
        lastNotified = now
        setProgressAsync(workDataOf("text" to text, "done" to done, "total" to total))
        runCatching { app.getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification(text, done, total)) }
    }

    private fun foreground(text: String?, done: Long, total: Long): ForegroundInfo =
        ForegroundInfo(NOTIFICATION, notification(text, done, total), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

    private fun notification(text: String?, done: Long, total: Long) = run {
        createChannel(app)
        NotificationCompat.Builder(app, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("Saving to Shutterkeep")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(openApp())
            .setProgress(if (total > 0) 1000 else 0, if (total > 0) (done * 1000 / total).toInt() else 0, total <= 0)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .build()
    }

    private fun notifyProblem(message: String) {
        createChannel(app)
        val n = NotificationCompat.Builder(app, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle("Saving to Shutterkeep stopped")
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setContentIntent(openApp())
            .setAutoCancel(true)
            .build()
        runCatching { app.getSystemService(NotificationManager::class.java).notify(NOTIFICATION_PROBLEM, n) }
    }

    private fun openApp(): PendingIntent? = app.packageManager.getLaunchIntentForPackage(app.packageName)?.let {
        PendingIntent.getActivity(app, 7, it.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    companion object {
        private const val TAG = "ShutterkeepSave"
        const val CHANNEL = "shutterkeep_save"
        private const val NOTIFICATION = 5101
        private const val NOTIFICATION_PROBLEM = 5102
        private const val SAVE_EVERY_FILES = 10
        private const val SAVE_EVERY_MS = 3 * 60_000L

        fun createChannel(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL, "Save to Shutterkeep", NotificationManager.IMPORTANCE_LOW).apply {
                        description = "Photos saved to your own cloud storage through Shutterkeep"
                    },
                )
            }
        }
    }
}

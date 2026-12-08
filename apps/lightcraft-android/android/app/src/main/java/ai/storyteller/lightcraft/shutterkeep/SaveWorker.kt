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
import com.githin.nikontransfer.cloud.Account
import com.githin.nikontransfer.cloud.CloudException
import com.githin.nikontransfer.cloud.DriveSync
import com.githin.nikontransfer.cloud.FileSource
import com.githin.nikontransfer.cloud.LinkedLibrary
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
            run(outbox)
            Result.success()
        } catch (e: CloudException.Transient) {
            Log.w(TAG, "will retry", e)
            Shutterkeep.report(app, "Waiting to try again: ${e.message}")
            if (runAttemptCount < 8) Result.retry() else Result.failure()
        } catch (e: Unlinked) {
            stop("Shutterkeep unlinked LightCraft from the library, so saving there stopped. The waiting saves are kept: link LightCraft again with a new code from Shutterkeep (Settings › Linked apps) to send them.")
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

    /** Shutterkeep removed LightCraft's link. */
    private class Unlinked : Exception()

    /** The library's drive, up to date with the link file as Shutterkeep last wrote it. */
    private fun openSync(): DriveSync {
        val (vault, code) = Shutterkeep.openVault(app)
        val device = Shutterkeep.device(app)
        var sync = DriveSync.open(vault, device, Shutterkeep.stateDir(app), Shutterkeep.providers)
        val mine = Shutterkeep.currentLink(app) ?: throw IllegalStateException("LightCraft isn't linked to Shutterkeep")
        // its own accounts, and the account the code names in case none of those can be reached
        val accounts = sync.fleet.accounts.toMutableList()
        if (accounts.none { it.id == code.account.id }) {
            runCatching { Shutterkeep.providers(code.account) }.getOrNull()?.let { accounts += Account(code.account.id, it) }
        }
        when (val r = LinkedLibrary.refresh(accounts, code.linkId, code.key, mine) { id, e -> Log.i(TAG, "link file on $id: $e") }) {
            is LinkedLibrary.Refresh.Same -> {}
            is LinkedLibrary.Refresh.Unlinked -> {
                Shutterkeep.forgetLink(app)
                throw Unlinked()
            }
            is LinkedLibrary.Refresh.Newer -> {
                Shutterkeep.replaceLink(app, r.bytes)
                sync = DriveSync.open(r.vault, device, Shutterkeep.stateDir(app), Shutterkeep.providers)
            }
        }
        Shutterkeep.update(app) { s ->
            s.copy(
                accounts = sync.fleet.accounts.map { it.provider.info.label },
                skipped = sync.skipped.map { (a, why) -> "${a.label}: $why" },
                readOnly = !sync.writable,
            )
        }
        sync.pull()
        return sync
    }

    private fun run(outbox: Outbox) {
        val sync = openSync()
        if (!sync.writable) throw CloudException.NeedsUpdate("A newer Shutterkeep changed the library: update LightCraft to save to it.")
        val queue = outbox.pending()
        var saved = 0
        var already = 0
        var lastSave = System.currentTimeMillis()
        // sent, but the library holds them only once its index is saved: until then the phone's copies stay
        val sent = mutableListOf<Outbox.Item>()
        val checkpoint = {
            progress("Saving the library's index", 0, 0)
            sync.save()
            sent.forEach(outbox::remove)
            sent.clear()
            lastSave = System.currentTimeMillis()
        }
        for ((index, item) in queue.withIndex()) {
            if (isStopped) break
            if (!item.file.isFile) continue
            val label = "${index + 1} of ${queue.size}: ${item.name}"
            val result = sync.upload(PhotoFile(item.name, FileSource(item.file), item.day), Shutterkeep.options) { phase, done, total ->
                progress("$phase $label", done, total)
            }
            if (result is UploadResult.AlreadyThere) already++ else saved++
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

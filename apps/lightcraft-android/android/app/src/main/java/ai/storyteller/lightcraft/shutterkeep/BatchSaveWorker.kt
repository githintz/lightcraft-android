package ai.storyteller.lightcraft.shutterkeep

import ai.storyteller.lightcraft.LightcraftApplication
import ai.storyteller.lightcraft.engine.PhotoFiles
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Saves several photos with their edits as files, one after another, also while LightCraft is in
 * the background: a library photo's original is fetched first, then its file goes into its album's
 * `Edited` folder in Shutterkeep ([Shutterkeep.save]); any other photo's goes into Pictures/LightCraft.
 * What is still to do is kept on the phone, so a run cut short goes on where it was. Photos that wait
 * for the charger have a list and a run of their own.
 */
class BatchSaveWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val app = context.applicationContext
    private val charger = params.inputData.getBoolean(CHARGER, false)

    override suspend fun getForegroundInfo(): ForegroundInfo =
        ForegroundInfo(NOTIFICATION, CloudLibrary.notification(app, TITLE, 0, 0), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

    // never beside a merge: each holds full-size photos in memory
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) { MergeWorker.runs.withLock { work() } }

    private suspend fun work(): Result {
        val engine = (app as LightcraftApplication).engine.await().getOrNull() ?: return Result.failure()
        val problems = ArrayList<String>()
        var done = 0
        try {
            while (!isStopped) {
                val list = read(app, charger)
                val job = list.firstOrNull() ?: break
                if (done == 0) runCatching { setForeground(getForegroundInfo()) }
                val of = done + list.size
                count(app)
                notify("$TITLE: ${done + 1} of $of", done, of)
                val id = job.photo
                val name = runCatching { engine.command { photo(id.toULong()) } }.getOrNull()?.fileName
                try {
                    if (name != null) {
                        if (CloudLibrary.cloudOnly(app, id)) CloudLibrary.download(app, engine, id)
                        val entry = CloudLibrary.records(app).forPhoto(id)?.entry
                        if (RawAgain.nameIn(job.options) != null) {
                            check(entry != null && Shutterkeep.linked(app)) { "it is no longer in the Shutterkeep library" }
                            val (file, bytes) = RawAgain.make(app, engine, id, job.options)
                            Shutterkeep.save(app, file, bytes, forEntry = entry, replace = true)
                            remove(app, charger, job)
                            done++
                            continue
                        }
                        val file = engine.session.export(id.toULong(), job.options)
                        if (entry != null && Shutterkeep.linked(app)) Shutterkeep.save(app, file.fileName, file.bytes, forEntry = entry) else PhotoFiles.saveToPictures(app, file)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "a photo wasn't saved", e)
                    problems += "${name ?: "A photo"}: ${e.message?.take(120) ?: e.javaClass.simpleName}"
                } catch (e: OutOfMemoryError) {
                    problems += "${name ?: "A photo"}: not enough memory"
                }
                remove(app, charger, job)
                done++
            }
            if (problems.isNotEmpty()) tell(problems)
            return Result.success()
        } finally {
            count(app)
            app.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION)
        }
    }

    private fun notify(text: String, n: Int, of: Int) {
        runCatching { app.getSystemService(NotificationManager::class.java).notify(NOTIFICATION, CloudLibrary.notification(app, text, n, of)) }
    }

    private fun tell(problems: List<String>) {
        val text = if (problems.size == 1) "Not saved. ${problems[0]}" else "${problems.size} photos weren't saved. ${problems[0]}"
        runCatching { app.getSystemService(NotificationManager::class.java).notify(PROBLEM, CloudLibrary.notification(app, text, 1, 1)) }
    }

    /** One photo to save, and how (the export sheet's choices, as the engine reads them). */
    data class Job(val photo: Long, val options: String)

    companion object {
        private const val TAG = "BatchSave"
        private const val WORK = "batch-save"
        private const val TITLE = "Saving photos as files"
        private const val NOTIFICATION = 5111
        private const val PROBLEM = 5112
        private val left = MutableStateFlow(0)

        /** How many are still to be saved. */
        fun left(): Flow<Int> = left.asStateFlow()

        private const val CHARGER = "charger"

        private fun file(context: Context, charger: Boolean) = File(context.filesDir, if (charger) "batch-save-charger.txt" else "batch-save.txt")

        private fun count(context: Context) {
            left.value = all(context).size
        }

        private fun all(context: Context): List<Job> = read(context, false) + read(context, true)

        /** Of [photos], how many still wait here. */
        fun waiting(context: Context, photos: List<Long>): Int = photos.toSet().let { of -> all(context).count { it.photo in of } }

        /** [photos] aren't saved after all (the one being made at this moment still is). */
        fun drop(context: Context, photos: List<Long>) {
            val gone = photos.toSet()
            for (c in listOf(false, true)) change(context, c) { l -> l.filterNot { it.photo in gone } }
            count(context)
        }

        /** A line each: the photo's id, then its options (one line of JSON). */
        internal fun parse(text: String): List<Job> = text.lineSequence().mapNotNull { l ->
            val id = l.substringBefore(' ').toLongOrNull() ?: return@mapNotNull null
            Job(id, l.substringAfter(' ', "{}"))
        }.toList()

        internal fun write(jobs: List<Job>): String = jobs.joinToString("\n") { "${it.photo} ${it.options.replace('\n', ' ')}" }

        private fun read(context: Context, charger: Boolean): List<Job> = synchronized(this) { file(context, charger).takeIf { it.isFile }?.let { parse(it.readText()) }.orEmpty() }

        private fun change(context: Context, charger: Boolean, change: (List<Job>) -> List<Job>) = synchronized(this) {
            val f = file(context, charger)
            val now = change(read(context, charger))
            if (now.isEmpty()) {
                f.delete()
            } else {
                val part = File(f.path + ".part")
                part.writeText(write(now))
                part.renameTo(f)
            }
            Unit
        }

        private fun remove(context: Context, charger: Boolean, job: Job) = change(context, charger) { it - job }

        /** The files to be made again ([RawAgain]) that wait here: whose, and their names. */
        internal fun again(context: Context): List<Pair<Long, String>> = all(context).mapNotNull { j -> RawAgain.nameIn(j.options)?.let { j.photo to it } }

        /** Save [photos] as [options] say, after those already waiting; with [charger] once the phone is charging. */
        fun start(context: Context, photos: List<Long>, options: String, charger: Boolean = false) = start(context, photos.map { Job(it, options) }, charger)

        /** Do [jobs] after those already waiting. */
        internal fun start(context: Context, jobs: List<Job>, charger: Boolean = false) {
            change(context, charger) { before -> (before + jobs).distinct() }
            count(context)
            val request = OneTimeWorkRequestBuilder<BatchSaveWorker>().setInputData(workDataOf(CHARGER to charger))
            if (charger) request.setConstraints(Constraints.Builder().setRequiresCharging(true).build())
            else request.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            WorkManager.getInstance(context).enqueueUniqueWork(if (charger) "$WORK-charger" else WORK, ExistingWorkPolicy.APPEND_OR_REPLACE, request.build())
        }
    }
}

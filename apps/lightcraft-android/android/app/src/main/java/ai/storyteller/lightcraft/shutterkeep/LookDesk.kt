package ai.storyteller.lightcraft.shutterkeep

import com.githin.nikontransfer.cloud.LookAnswer
import com.githin.nikontransfer.cloud.LookJob
import com.githin.nikontransfer.cloud.LookQuestion
import com.githin.nikontransfer.cloud.LookRecipe
import java.io.File
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

/**
 * The photos Shutterkeep asked to have developed with a preset, and what became of each, kept in
 * [dir]: the list as it was asked for last, and beside it a JPEG for each photo that is done, until
 * Shutterkeep asks for a list without it.
 */
class LookDesk(private val dir: File) {
    private val list = File(dir, "list.json")

    @Synchronized
    fun asked(): LookQuestion.Develop =
        runCatching { LookQuestion.from(Json.parseToJsonElement(list.readText()).jsonObject) as? LookQuestion.Develop }.getOrNull() ?: LookQuestion.Develop(emptyList(), emptyMap())

    /** Take on [q] in place of what was asked before: what isn't on it any more goes. */
    @Synchronized
    fun take(q: LookQuestion.Develop) {
        if (q.jobs.isEmpty()) {
            dir.deleteRecursively()
            return
        }
        dir.mkdirs()
        val part = File(dir, "list.part").apply { writeText(q.toJson().toString()) }
        check(part.renameTo(list)) { "the list can't be kept" }
        val names = q.jobs.mapTo(HashSet()) { name(it.photo, it.at, it.print) }
        dir.listFiles()?.forEach { if (it != list && it.name.substringBefore('.') !in names) it.delete() }
    }

    /** The first [count] photos that are still to be developed. */
    @Synchronized
    fun next(count: Int = 1): List<Pair<LookJob, LookRecipe>> {
        val q = asked()
        return q.jobs.asSequence().filter { !file(it, DONE).isFile && !file(it, ERROR).isFile }
            .mapNotNull { j -> q.recipes[j.print]?.let { j to it } }.take(count).toList()
    }

    @Synchronized
    fun done(job: LookJob, jpeg: ByteArray) {
        // (not asked for any more: Shutterkeep will never fetch it)
        if (asked().jobs.none { it.photo == job.photo && it.at == job.at && it.print == job.print }) return
        file(job, JPEG).writeBytes(jpeg)
        file(job, DONE).writeText(sha(jpeg))
    }

    /** [job] is begun: how often LightCraft was closed while it was developed (there may be no memory for it). */
    @Synchronized
    fun begin(job: LookJob): Int {
        val before = runCatching { file(job, TRIES).readText().trim().toInt() }.getOrDefault(0)
        if (dir.isDirectory) file(job, TRIES).writeText("${before + 1}")
        return before
    }

    /** LightCraft is still here after [begin], whatever came of the photo: that time doesn't count. */
    @Synchronized
    fun ended(job: LookJob, before: Int) {
        if (dir.isDirectory) file(job, TRIES).writeText("$before")
    }

    @Synchronized
    fun failed(job: LookJob, why: String) {
        if (dir.isDirectory) file(job, ERROR).writeText(why)
    }

    /** What became of a photo, and its JPEG when it is ready. */
    @Synchronized
    fun state(q: LookQuestion.Get): Pair<LookAnswer.Developed, File?> {
        val name = name(q.photo, q.at, q.print)
        val jpeg = File(dir, name + JPEG)
        val sha = File(dir, name + DONE).takeIf { it.isFile && jpeg.isFile }?.readText()
        if (sha != null) return LookAnswer.Developed(LookAnswer.Developed.READY, jpeg.length(), sha) to jpeg
        File(dir, name + ERROR).takeIf { it.isFile }?.let { return LookAnswer.Developed(LookAnswer.Developed.FAILED, error = it.readText()) to null }
        val known = asked().let { a -> a.jobs.any { it.photo == q.photo && it.at == q.at && it.print == q.print && it.print in a.recipes } }
        return LookAnswer.Developed(if (known) LookAnswer.Developed.WORKING else LookAnswer.Developed.UNKNOWN) to null
    }

    @Synchronized
    fun clear() {
        dir.deleteRecursively()
    }

    private fun file(j: LookJob, ext: String) = File(dir, name(j.photo, j.at, j.print) + ext)

    companion object {
        private const val JPEG = ".jpg"
        private const val DONE = ".sha"
        private const val ERROR = ".error"
        private const val TRIES = ".tries"

        private fun name(photo: String, at: Long, print: String) = sha("$photo\n$at\n$print".encodeToByteArray()).take(32)

        private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
    }
}

package ai.storyteller.lightcraft.ai

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

/** One model file: where it comes from, its exact size and SHA-256 (a file that differs is thrown away). */
data class AiModelFile(val name: String, val url: String, val bytes: Long, val sha256: String)

/**
 * The phone's AI selections and the small models each needs, downloaded the first time it is used
 * and kept on the phone (outside Android's backups). Licences: U²-Netp Apache-2.0 (rembg's export),
 * PP-MobileSeg Apache-2.0 (PaddleSeg, trained on ADE20K), MobileSAM Apache-2.0 (Acly's ONNX export).
 */
enum class AiFeature(val title: String, val kind: String, val files: List<AiModelFile>) {
    SUBJECT(
        "Select Subject",
        "subject",
        listOf(
            AiModelFile(
                "u2netp.onnx",
                "https://github.com/danielgatis/rembg/releases/download/v0.0.0/u2netp.onnx",
                4_574_861L,
                "309c8469258dda742793dce0ebea8e6dd393174f89934733ecc8b14c76f4ddd8",
            ),
        ),
    ),
    SKY(
        "Select Sky",
        "sky",
        listOf(
            AiModelFile(
                "pp-mobileseg-base.onnx",
                "https://huggingface.co/srom5/pp-mobileseg-base-ade20k-onnx/resolve/main/pp-mobileseg-base.onnx",
                24_139_151L,
                "7ce5e6dd5ca4496bab5b995dc14b6c5218d48f75c0abbb5c90093473614c033f",
            ),
        ),
    ),
    OBJECT(
        "Select Object",
        "object",
        listOf(
            AiModelFile(
                "mobile_sam_image_encoder.onnx",
                "https://huggingface.co/Acly/MobileSAM/resolve/main/mobile_sam_image_encoder.onnx",
                28_157_093L,
                "580f5fb648ea1062c0aabc26217aed56921985f03f0cbbd852bba81d760cc749",
            ),
            AiModelFile(
                "sam_mask_decoder_single.onnx",
                "https://huggingface.co/Acly/MobileSAM/resolve/main/sam_mask_decoder_single.onnx",
                16_501_323L,
                "93915fc7c993ab9d59ab8c9ccd3bce37f7509c81ab4150a74abd4d2abbd8570d",
            ),
        ),
    ),
    ;

    val bytes: Long get() = files.sumOf { it.bytes }

    companion object {
        /** What finds a preset's selection [kind] (`PresetInfo.selects`). */
        fun of(kind: String): AiFeature? = entries.firstOrNull { it.kind == kind && it != OBJECT }
    }
}

object AiModels {
    fun dir(context: Context): File = File(context.noBackupFilesDir, "ai-models")

    fun file(context: Context, f: AiModelFile): File = File(dir(context), f.name)

    /** Every file of [feature] is on the phone (checked when it was downloaded). */
    fun ready(context: Context, feature: AiFeature): Boolean = feature.files.all { file(context, it).length() == it.bytes }

    /** Downloads what [feature] still needs, telling [progress] bytes done of all; checks each file. */
    suspend fun download(context: Context, feature: AiFeature, progress: (Long, Long) -> Unit) = withContext(Dispatchers.IO) {
        val dir = dir(context).apply { mkdirs() }
        val total = feature.bytes
        var before = 0L
        for (f in feature.files) {
            val target = File(dir, f.name)
            if (target.length() == f.bytes) {
                before += f.bytes
                progress(before, total)
                continue
            }
            val part = File(dir, f.name + ".part")
            part.delete()
            val digest = MessageDigest.getInstance("SHA-256")
            var url = URL(f.url)
            var conn: HttpURLConnection
            var hops = 0
            // (GitHub and Hugging Face send the file from another host)
            while (true) {
                conn = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 20_000
                    readTimeout = 30_000
                    instanceFollowRedirects = false
                }
                val code = conn.responseCode
                if (code in 300..399 && hops < 6) {
                    val to = conn.getHeaderField("Location") ?: throw IOException("The download moved without saying where")
                    conn.disconnect()
                    url = URL(url, to)
                    hops++
                    continue
                }
                if (code != 200) throw IOException("The download answered $code")
                break
            }
            try {
                var done = 0L
                conn.inputStream.use { input ->
                    part.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            coroutineContext.ensureActive()
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            digest.update(buf, 0, n)
                            done += n
                            if (done > f.bytes) throw IOException("The download was bigger than it should be")
                            progress(before + done, total)
                        }
                    }
                }
                val hex = digest.digest().joinToString("") { "%02x".format(it) }
                if (done != f.bytes || hex != f.sha256) throw IOException("The download didn't check out; try again")
                if (!part.renameTo(target)) throw IOException("Couldn't keep the download")
                before += f.bytes
            } finally {
                conn.disconnect()
                part.delete()
            }
        }
    }
}

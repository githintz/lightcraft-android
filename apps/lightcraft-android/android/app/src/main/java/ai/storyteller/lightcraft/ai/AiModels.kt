package ai.storyteller.lightcraft.ai

import ai.storyteller.lightcraft.core.PartsModel
import ai.storyteller.lightcraft.core.partsHas
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.NoRouteToHostException
import java.net.URL
import java.net.UnknownHostException
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

/** One model file: where it comes from, its exact size and SHA-256 (a file that differs is thrown away). */
data class AiModelFile(val name: String, val url: String, val bytes: Long, val sha256: String)

/** What finds the thing that is tapped (MobileSAM), for Select Object and for Remove. */
private val objectFiles = listOf(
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
)

/**
 * What draws the place behind a removed object: LaMa (Apache-2.0; Carve's ONNX export of its authors' `big-lama`).
 */
private val removeFile = AiModelFile(
    "lama_fp32.onnx",
    "https://huggingface.co/Carve/LaMa-ONNX/resolve/main/lama_fp32.onnx",
    208_044_816L,
    "1faef5301d78db7dda502fe59966957ec4b79dd64e16f03ed96913c7a4eb68d6",
)

/** What finds everybody in a photo, with what they carry (RTMDet-Ins tiny, Apache-2.0, OpenMMLab, trained on COCO). */
private val peopleFile = AiModelFile(
    "rtmdet-ins-tiny.onnx",
    "https://huggingface.co/tori29umai/rtmdet-ins-onnx-person-masks/resolve/main/models/tiny/rtmdet-ins_tiny_640x640.onnx",
    24_032_356L,
    "99ee670820c4493aa13e20578b6a8e39781c319846dc41796a77765734beac5c",
)

/** What looks at a person ([PartsModel]). All Apache-2.0: RTMPose (OpenMMLab), the rest MediaPipe's (Google) as ONNX files. */
private val partsFiles = mapOf(
    PartsModel.POSE to AiModelFile(
        "rtmpose-s.onnx",
        "https://huggingface.co/bukuroo/RTMPose-ONNX/resolve/main/rtmpose-s.onnx",
        21_897_332L,
        "8069eb32a037dd57abc1cfc078521dde49797c955232d40dae54b677182c2f7f",
    ),
    PartsModel.FACE to AiModelFile(
        "face-find.onnx",
        "https://github.com/yakhyo/mediapipe-face-mesh-onnx/releases/download/weights/face_detection_short_range.onnx",
        470_549L,
        "2f2689b040becf555706d2cb978d2f0e3296ea82413734fba9a856c66c5f2b17",
    ),
    PartsModel.POINTS to AiModelFile(
        "face-points.onnx",
        "https://github.com/yakhyo/mediapipe-face-mesh-onnx/releases/download/weights/face_landmarker_Nx3x256x256.onnx",
        4_864_717L,
        "111795f8703cdeb6d0c68a9f3cc966a0f23f8786bb00f4577a11f461fc4276ac",
    ),
    PartsModel.REGIONS to AiModelFile(
        "selfie-multiclass.onnx",
        "https://huggingface.co/senty-au/selfie_multiclass_256x256-ONNX/resolve/main/onnx/model.onnx",
        16_454_560L,
        "35ec1ecd9ee7f85073c99c00020b7f6751b69506eeacf683bc8665f6117f85b0",
    ),
)

/** What takes the noise out of a RAW (LightCraft's own model, MIT or Apache-2.0; our copy of it). The engine looks for it at this place. */
private val noiseFile = AiModelFile(
    "noise/lightcraft-bayer/model.onnx",
    "https://github.com/githintz/lightcraft-android/releases/download/noise-model-1/lightcraft-bayer-0.1.0.onnx",
    31_091_398L,
    "abd3c4cdea163b27439cefae8972a21755510bce18ee036e991d20cf3247dea9",
)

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
        objectFiles,
    ),

    /** Remove › Objects: finding what is tapped, and drawing what was behind it. */
    REMOVE("Remove whole objects", "remove", objectFiles + removeFile),

    /**
     * Remove › People: finding everybody in a photo, with what they carry. [REMOVE] draws what was behind them.
     */
    PEOPLE("Find people", "people", listOf(peopleFile)),

    /** Masks for parts of a person: face skin, eyes, hair, clothes ([AiParts]). */
    PARTS("Find parts of a person", "parts", listOf(peopleFile) + partsFiles.values),

    /** Detail › Noise › Remove noise ([AiNoise]). */
    NOISE("Remove noise", "noise", listOf(noiseFile)),
    ;

    val bytes: Long get() = files.sumOf { it.bytes }

    companion object {
        /** What finds a preset's selection [kind] (`PresetInfo.selects`). */
        fun of(kind: String): AiFeature? = when {
            kind == SUBJECT.kind -> SUBJECT
            kind == SKY.kind -> SKY
            partsHas(kind) -> PARTS
            else -> null
        }
    }
}

/** The download's server answered [code] instead of sending the file. */
class DownloadRefused(val code: Int) : IOException("The download answered $code")

object AiModels {
    /** Why a download stopped, in words for the screen. */
    fun whyStopped(e: Throwable): String = when {
        e is DownloadRefused && e.code in listOf(401, 403, 404, 410) ->
            "The file isn't where this version of LightCraft looks for it. Trying again won't help; a newer version will."
        e is DownloadRefused -> "The download's server is busy. Try again in a few minutes."
        generateSequence(e) { it.cause }.take(8).any { "ENOSPC" in (it.message ?: "") } -> "There isn't enough room on this device."
        e is UnknownHostException || e is ConnectException || e is NoRouteToHostException -> "No connection. Check that LightCraft may use mobile data, then go on."
        else -> "The download stopped. What is here already is kept."
    }

    fun dir(context: Context): File = File(context.noBackupFilesDir, "ai-models")

    fun file(context: Context, f: AiModelFile): File = File(dir(context), f.name)

    /** Every file of [feature] is on the phone (checked when it was downloaded). */
    fun ready(context: Context, feature: AiFeature): Boolean = feature.files.all { file(context, it).length() == it.bytes }

    /** How much of [feature] still has to be downloaded. */
    fun missing(context: Context, feature: AiFeature): Long = feature.files.filter { file(context, it).length() != it.bytes }.sumOf { it.bytes }

    internal fun partsFile(model: PartsModel): AiModelFile = partsFiles.getValue(model)

    /** The file that draws what was behind a removed object. */
    internal val drawing: AiModelFile get() = removeFile

    /** Delete what [feature] downloaded. */
    fun delete(context: Context, feature: AiFeature) = feature.files.forEach { file(context, it).delete() }

    /** Throw away the begun downloads of [feature] (cancelled for good). */
    fun forgetBegun(context: Context, feature: AiFeature) = feature.files.forEach { part(context, it).delete() }

    private fun part(context: Context, f: AiModelFile) = File(dir(context), f.name + ".part")

    /** Downloads what [feature] still needs, telling [progress] bytes done of all; checks each file. */
    suspend fun download(context: Context, feature: AiFeature, progress: (Long, Long) -> Unit) = withContext(Dispatchers.IO) {
        val dir = dir(context).apply { mkdirs() }
        val total = feature.bytes
        var before = 0L
        for (f in feature.files) {
            val target = File(dir, f.name).apply { parentFile?.mkdirs() }
            if (target.length() == f.bytes) {
                before += f.bytes
                progress(before, total)
                continue
            }
            val part = part(context, f)
            val digest = MessageDigest.getInstance("SHA-256")
            // a download cut off is carried on: a large one would never get through a bad connection
            var done = part.length().takeIf { it in 1 until f.bytes } ?: 0L
            if (done == 0L) {
                part.delete()
            } else {
                part.inputStream().use { input ->
                    val buf = ByteArray(64 * 1024)
                    while (true) digest.update(buf, 0, input.read(buf).takeIf { it > 0 } ?: break)
                }
            }
            var url = URL(f.url)
            var conn: HttpURLConnection
            var hops = 0
            // (GitHub and Hugging Face send the file from another host)
            while (true) {
                conn = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 20_000
                    readTimeout = 30_000
                    instanceFollowRedirects = false
                    if (done > 0) setRequestProperty("Range", "bytes=$done-")
                }
                val code = conn.responseCode
                if (code in 300..399 && hops < 6) {
                    val to = conn.getHeaderField("Location") ?: throw IOException("The download moved without saying where")
                    conn.disconnect()
                    url = URL(url, to)
                    hops++
                    continue
                }
                if (code == 200 && done > 0) {
                    // the whole file again
                    done = 0
                    digest.reset()
                } else if (code != 200 && code != 206) {
                    if (code == 416) part.delete()
                    throw DownloadRefused(code)
                }
                break
            }
            try {
                conn.inputStream.use { input ->
                    FileOutputStream(part, done > 0).use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            coroutineContext.ensureActive()
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            digest.update(buf, 0, n)
                            done += n
                            if (done > f.bytes) part.delete()
                            if (done > f.bytes) throw IOException("The download was bigger than it should be")
                            progress(before + done, total)
                        }
                    }
                }
                val hex = digest.digest().joinToString("") { "%02x".format(it) }
                if (done < f.bytes) throw IOException("The download was cut off")
                if (hex != f.sha256) {
                    part.delete()
                    throw IOException("The download didn't check out; try again")
                }
                if (!part.renameTo(target)) throw IOException("Couldn't keep the download")
                before += f.bytes
            } finally {
                conn.disconnect()
            }
        }
    }
}

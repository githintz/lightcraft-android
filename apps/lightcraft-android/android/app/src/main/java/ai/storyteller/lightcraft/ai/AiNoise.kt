package ai.storyteller.lightcraft.ai

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.storyteller.lightcraft.core.NoiseAnswer
import ai.storyteller.lightcraft.core.NoiseRunner
import ai.storyteller.lightcraft.core.noiseSetup
import android.app.ActivityManager
import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min

/**
 * Runs the noise model for the engine, one tile of a RAW at a time (ONNX Runtime). The engine decides
 * what is cleaned and when, for the photo on the screen as for one saved in the background, in any
 * library it has open. The model (about 370 MB while it runs) stays open for [KEEP_MS] after a tile.
 */
class AiNoise private constructor(private val app: Context) : NoiseRunner {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var session: OrtSession? = null
    private var closing: Job? = null
    private var tiles = 0
    private var spent = 0L

    override fun run(input: ByteArray): NoiseAnswer = synchronized(this) {
        closing?.cancel()
        try {
            val began = System.nanoTime()
            val env = OrtEnvironment.getEnvironment()
            val s = session ?: open(env).also { session = it }
            val from = ByteBuffer.allocateDirect(input.size).order(ByteOrder.nativeOrder()).put(input)
            from.rewind()
            val out = OnnxTensor.createTensor(env, from.asFloatBuffer(), longArrayOf(1, 4, SIDE, SIDE)).use { t ->
                s.run(mapOf(s.inputNames.first() to t)).use { r ->
                    val drawn = (r.get(0) as OnnxTensor).floatBuffer
                    ByteBuffer.allocate(drawn.remaining() * 4).order(ByteOrder.LITTLE_ENDIAN).also { it.asFloatBuffer().put(drawn) }.array()
                }
            }
            tiles++
            spent += System.nanoTime() - began
            NoiseAnswer(out, null)
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "not enough memory", e)
            close()
            NoiseAnswer(ByteArray(0), "there isn't enough memory right now. Close other apps and try again.")
        } catch (e: Exception) {
            Log.w(TAG, "the model failed", e)
            close()
            NoiseAnswer(ByteArray(0), e.message ?: e.javaClass.simpleName)
        } finally {
            closing = scope.launch {
                delay(KEEP_MS)
                release()
            }
        }
    }

    private fun open(env: OrtEnvironment): OrtSession {
        // (the two together would be too much for many phones)
        AiRemove.release()
        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(min(4, Runtime.getRuntime().availableProcessors()).coerceAtLeast(1))
            setCPUArenaAllocator(false)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        }
        return env.createSession(AiModels.file(app, AiFeature.NOISE.files.single()).path, opts)
    }

    private fun release() = synchronized(this) { close() }

    private fun close() {
        if (tiles > 0) Log.i(TAG, "$tiles tiles, ${spent / 1_000_000 / tiles} ms each")
        tiles = 0
        spent = 0
        runCatching { session?.close() }
        session = null
    }

    companion object {
        private const val TAG = "AiNoise"
        private const val KEEP_MS = 20_000L
        private const val SIDE = 512L

        /** What is on the screen is shown clean before the rest is done from this much memory on. */
        private const val PARTS_FROM = 10L shl 30

        /** Whether the zoomed view shows its part before the whole photo is done. */
        var showsParts = false
            private set

        /** Before any library is opened: they all remove noise with this. */
        fun setUp(context: Context) {
            val ram = context.getSystemService(ActivityManager::class.java)?.let { ActivityManager.MemoryInfo().also(it::getMemoryInfo).totalMem } ?: 0L
            showsParts = ram >= PARTS_FROM
            noiseSetup(File(AiModels.dir(context), "noise").path, AiNoise(context.applicationContext), showsParts)
        }
    }
}

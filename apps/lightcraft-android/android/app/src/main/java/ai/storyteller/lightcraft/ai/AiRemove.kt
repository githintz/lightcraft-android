package ai.storyteller.lightcraft.ai

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.storyteller.lightcraft.core.RemovalJob
import ai.storyteller.lightcraft.core.RemovalStep
import ai.storyteller.lightcraft.engine.Engine
import android.content.Context
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Draws what was behind a removed object, on the phone (LaMa, ONNX Runtime). The engine hands out
 * the pictures and puts the answers together ([RemovalJob]). One removal at a time; the model
 * (about 800 MB while it runs) stays open for [KEEP_MS] after the last one, for another try.
 */
object AiRemove {
    private const val TAG = "AiRemove"
    private const val KEEP_MS = 30_000L
    private const val SIDE = 512L

    private val turn = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var session: OrtSession? = null
    private var closing: Job? = null

    /** Run the model over all of [job]'s pictures, telling [progress] (0–1). Cancelling stops it within a moment. */
    suspend fun run(context: Context, job: RemovalJob, progress: (Float) -> Unit = {}) = turn.withLock {
        closing?.cancel()
        try {
            withContext(Dispatchers.Default) {
                val env = OrtEnvironment.getEnvironment()
                while (true) {
                    ensureActive()
                    // (a line in the sky needs no model: it isn't opened for one)
                    val step = job.next() ?: break
                    val s = session ?: open(context, env).also { session = it }
                    job.answer(draw(env, s, step))
                    progress(job.progress().toFloat())
                }
            }
        } finally {
            closing = scope.launch {
                delay(KEEP_MS)
                release()
            }
        }
    }

    /** Let go of the model's memory, unless it is at work. */
    fun release() {
        if (!turn.tryLock()) return
        try {
            session?.close()
            session = null
        } finally {
            turn.unlock()
        }
    }

    private fun open(context: Context, env: OrtEnvironment): OrtSession {
        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(min(4, Runtime.getRuntime().availableProcessors()).coerceAtLeast(1))
            // (its own memory pool would keep 130 MB more)
            setCPUArenaAllocator(false)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        }
        return env.createSession(AiModels.file(context, AiModels.drawing).path, opts)
    }

    private suspend fun draw(env: OrtEnvironment, s: OrtSession, step: RemovalStep): ByteArray = coroutineScope {
        OrtSession.RunOptions().use { options ->
            val watch = launch {
                try {
                    awaitCancellation()
                } finally {
                    runCatching { options.setTerminate(true) }
                }
            }
            try {
                tensor(env, step.rgb, 3).use { image ->
                    tensor(env, step.hole, 1).use { hole ->
                        s.run(mapOf("image" to image, "mask" to hole), s.outputNames, options).use { r ->
                            val drawn = (r.get(0) as OnnxTensor).floatBuffer
                            val out = ByteBuffer.allocate(drawn.remaining() * 4).order(ByteOrder.LITTLE_ENDIAN)
                            val to = out.asFloatBuffer()
                            while (drawn.hasRemaining()) to.put(drawn.get() / 255f)
                            out.array()
                        }
                    }
                }
            } catch (e: ai.onnxruntime.OrtException) {
                // stopped on purpose: that, not the runtime's complaint about it
                ensureActive()
                throw e
            } finally {
                watch.cancel()
                watch.join()
            }
        }
    }

    private fun tensor(env: OrtEnvironment, floats: ByteArray, planes: Long): OnnxTensor {
        val b = ByteBuffer.allocateDirect(floats.size).order(ByteOrder.nativeOrder()).put(floats)
        b.rewind()
        return OnnxTensor.createTensor(env, b.asFloatBuffer(), longArrayOf(1, planes, SIDE, SIDE))
    }

    /**
     * What was removed from photo [photo] while only its preview was here, drawn again on its original:
     * the same way with the model where it is on the phone, else with the original's fine detail put
     * over it. Not a step of the user's. Whether anything changed; [replaced] is told a spot's old and
     * new pixels.
     */
    suspend fun sharpen(context: Context, engine: Engine, photo: ULong, replaced: (String, String) -> Unit = { _, _ -> }): Boolean {
        val spots = engine.command { removalCoarse(photo) }
        if (spots.isEmpty()) return false
        var changed = false
        val model = AiModels.ready(context, AiFeature.REMOVE)
        for (i in spots) {
            if (model || !engine.command { removalByModel(photo, i) }) {
                try {
                    val old = engine.command { spots(photo).getOrNull(i.toInt())?.patch } ?: continue
                    val job = withContext(Dispatchers.Default) { engine.session.removalAgain(photo, i) }
                    run(context, job)
                    if (engine.command { removalReplace(photo, old, job) }) {
                        engine.command { spots(photo).getOrNull(i.toInt())?.patch }?.let { replaced(old, it) }
                        changed = true
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    Log.w(TAG, "a removed object wasn't drawn again", e)
                }
            }
        }
        // what is left (no model here, or it failed)
        if (engine.command { removalCoarse(photo) }.isEmpty()) return changed
        val before = engine.command { spots(photo).map { it.patch } }
        val refined = withContext(Dispatchers.Default) { engine.session.removalRefine(photo) }
        if (refined) engine.command { spots(photo).map { it.patch } }.forEachIndexed { i, now ->
            val old = before.getOrNull(i)
            if (old != null && now != null && old != now) replaced(old, now)
        }
        return changed || refined
    }
}

package ai.storyteller.lightcraft.ai

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.storyteller.lightcraft.core.PartsFinder
import ai.storyteller.lightcraft.core.PartsModel
import ai.storyteller.lightcraft.core.partsBegin
import android.content.Context
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min

/**
 * The parts of everybody on a photo (face skin, eyes, hair, clothes…), found on the phone. The engine
 * decides at what each model looks and what its answers mean ([PartsFinder]); this only runs them
 * (ONNX Runtime): who is there (RTMDet-Ins), how they stand (RTMPose), their faces (BlazeFace, Face
 * Landmarker) and what is hair, skin and cloth (MediaPipe's selfie model).
 */
object AiParts {
    /** Looks at [img] ([ai.storyteller.lightcraft.core.partsEdge] on its long side); [on]: asked before each step, to stop. */
    fun find(context: Context, img: SegInput, on: () -> Unit): PartsFinder {
        val finder = partsBegin(img.rgba, img.width.toUInt(), img.height.toUInt(), AiPeople.whole(context, img, on))
        val env = OrtEnvironment.getEnvironment()
        val open = HashMap<PartsModel, OrtSession>()
        try {
            while (true) {
                on()
                val step = finder.next() ?: break
                val s = open.getOrPut(step.model) { env.createSession(AiModels.file(context, AiModels.partsFile(step.model)).path, options()) }
                finder.answer(run(env, s, step.shape.toLongArray(), step.input))
            }
            return finder
        } catch (t: Throwable) {
            finder.destroy()
            throw t
        } finally {
            open.values.forEach { it.close() }
        }
    }

    private fun options() = OrtSession.SessionOptions().apply {
        setIntraOpNumThreads(min(4, Runtime.getRuntime().availableProcessors()).coerceAtLeast(1))
        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
    }

    /** The model's answers in its own order, as little-endian 32-bit floats. */
    private fun run(env: OrtEnvironment, s: OrtSession, shape: LongArray, input: ByteArray): List<ByteArray> {
        val floats = ByteBuffer.allocateDirect(input.size).order(ByteOrder.LITTLE_ENDIAN).put(input).apply { flip() }.asFloatBuffer()
        OnnxTensor.createTensor(env, floats, shape).use { t ->
            s.run(mapOf(s.inputNames.first() to t)).use { r ->
                return s.outputNames.map { name ->
                    val out = (r.get(name).get() as OnnxTensor).floatBuffer
                    ByteBuffer.allocate(out.remaining() * 4).order(ByteOrder.LITTLE_ENDIAN).also { it.asFloatBuffer().put(out) }.array()
                }
            }
        }
    }
}

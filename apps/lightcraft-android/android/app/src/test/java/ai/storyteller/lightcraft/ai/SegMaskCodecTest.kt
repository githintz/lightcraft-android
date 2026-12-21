package ai.storyteller.lightcraft.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SegMaskCodecTest {
    @Test
    fun `a grid comes back as the engine reads it`() {
        val side = 32
        val logits = FloatArray(side * side) { i -> (i % side - 16) * 0.75f }
        val json = SegMaskCodec.encode(side, logits)
        assertTrue(json.startsWith("{\"side\":32,\"data\":\""))
        val data = json.substringAfter("\"data\":\"").substringBefore('"')
        val back = SegMaskCodec.decode(side, data)
        assertNotNull(back)
        back!!
        for (i in logits.indices) assertEquals(logits[i], back[i], 1f / 16f)
    }

    @Test
    fun `logits past the byte's range are clamped`() {
        val json = SegMaskCodec.encode(2, floatArrayOf(100f, -100f, 0f, 1f))
        val back = SegMaskCodec.decode(2, json.substringAfter("\"data\":\"").substringBefore('"'))!!
        assertEquals(127f / 8f, back[0], 1e-6f)
        assertEquals(-127f / 8f, back[1], 1e-6f)
        assertEquals(0f, back[2], 1e-6f)
        assertEquals(1f, back[3], 1e-6f)
    }

    @Test
    fun `a probability and its logit agree`() {
        for (p in listOf(0.1f, 0.5f, 0.9f)) assertEquals(p, SegMaskCodec.sigmoid(SegMaskCodec.logit(p)), 1e-5f)
    }

    @Test
    fun `stretching onto a square keeps an even field`() {
        val src = FloatArray(6 * 3) { 2.5f }
        val sq = SegMaskCodec.toSquare(src, 6, 3, 4)
        assertTrue(sq.all { it == 2.5f })
        // a left-to-right ramp stays a ramp
        val ramp = FloatArray(10 * 2) { (it % 10).toFloat() }
        val r = SegMaskCodec.toSquare(ramp, 10, 2, 5)
        assertTrue(r[0] < r[1] && r[1] < r[4])
    }
}

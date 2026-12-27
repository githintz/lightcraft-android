package ai.storyteller.lightcraft.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AiPeopleTest {
    @Test
    fun `the parts cover the photo and overlap`() {
        val p = AiPeople.parts(1000, 500)
        assertEquals(5, p.size)
        assertEquals(listOf(0, 0, 1000, 500), p[0].toList())
        assertEquals(listOf(listOf(0, 0, 600, 300), listOf(400, 0, 1000, 300), listOf(0, 200, 600, 500), listOf(400, 200, 1000, 500)), p.drop(1).map { it.toList() })
        assertTrue(AiPeople.parts(1, 1).all { it[2] > it[0] && it[3] > it[1] })
    }

    @Test
    fun `the photo is read blue first, with grey beside it`() {
        // left half red, right half blue
        val img = SegInput(8, 4, ByteArray(8 * 4 * 4) { i -> if (i % 4 == (if (i / 4 % 8 < 4) 0 else 2) || i % 4 == 3) -1 else 0 })
        val a = AiPeople.input(img, intArrayOf(0, 0, 8, 4), 640, 320)
        val n = 640 * 640
        fun at(c: Int, x: Int, y: Int) = a[c * n + y * 640 + x]
        assertEquals((0 - 103.53f) / 57.375f, at(0, 10, 10), 1e-3f)
        assertEquals((255 - 123.675f) / 58.395f, at(2, 10, 10), 1e-3f)
        assertEquals((255 - 103.53f) / 57.375f, at(0, 630, 10), 1e-3f)
        assertEquals((114 - 116.28f) / 57.12f, at(1, 320, 600), 1e-3f)
    }
}

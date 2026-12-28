package ai.storyteller.lightcraft.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class BatchEndTest {
    private val face = listOf("face skin")

    @Test
    fun `what came of many photos is said`() {
        val e = BatchEnd(changed = 21, without = 3, failed = 0, rest = 0, undo = null)
        assertEquals("21 photos changed", e.title())
        assertEquals("3 without a face were left as they were.", e.words(face))
        assertEquals("Nothing was changed", BatchEnd(0, 1, 0, 0, null).title())
        assertEquals("1 without a face was left as it was.", BatchEnd(0, 1, 0, 0, null).words(face))
        assertEquals("1 photo changed", BatchEnd(1, 0, 0, 0, null).title())
        assertEquals("2 couldn't be looked at. Stopped before the other 1,200.", BatchEnd(5, 0, 2, 1200, null).words(face))
        assertEquals("", BatchEnd(5, 0, 0, 0, null).words(face))
        // (a pasted edit: the rest of it is on them)
        assertEquals("2 without a face: that mask was left out. 1 couldn't be looked at: the mask was left out.", BatchEnd(6, 2, 1, 0, null, partly = true).words(face))
        assertEquals("1 without a face: that mask was left out.", BatchEnd(6, 1, 0, 0, null, partly = true).words(face + "subject"))
        assertEquals("1 without some of what the masks select: those masks were left out.", BatchEnd(6, 1, 0, 0, null, partly = true).words(face + "hair"))
    }
}

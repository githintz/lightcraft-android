package ai.storyteller.lightcraft.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PartWordsTest {
    private val all = PartWords.groups.flatMap { it.second }.toSet()

    @Test
    fun `a name for several parts is offered only where there are several of them`() {
        val portrait = setOf("face skin", "hair", "neck", "body skin", "top", "clothes", "whole person")
        assertEquals(listOf("face skin", "hair", "neck", "top", "whole person"), PartWords.offered(portrait).flatMap { it.second })
        assertTrue(PartWords.offered(portrait + "arms").flatMap { it.second }.contains("body skin"))
        assertEquals(all, PartWords.offered(all).flatMap { it.second }.toSet())
    }

    @Test
    fun `what isn't on the photo is said`() {
        assertEquals("", PartWords.leftOut(all, several = false))
        assertEquals("Not in this photo: arms, hands, legs, trousers, shoes.", PartWords.leftOut(all - setOf("arms", "hands", "legs", "trousers", "shoes", "body skin", "clothes"), several = false))
        val small = all - setOf("under the eyes", "eyebrows", "iris", "eye whites", "lips", "teeth", "beard")
        assertEquals("The face is small here, so eyes, lips and teeth are left out.", PartWords.leftOut(small, several = false))
        assertEquals("Their faces are too small here for eyes, lips and teeth.", PartWords.leftOut(small, several = true))
        assertTrue(PartWords.leftOut(small - "face skin", several = false).startsWith("The face is too small or turned away here."))
        assertEquals("Too small here for single parts.", PartWords.leftOut(setOf("whole person"), several = false))
    }

    @Test
    fun `a tap chooses and lets go, and the whole person stands alone`() {
        assertEquals(listOf("hair", "lips"), PartWords.tapped(listOf("hair"), "lips"))
        assertEquals(listOf("lips"), PartWords.tapped(listOf("hair", "lips"), "hair"))
        assertEquals(listOf("whole person"), PartWords.tapped(listOf("hair", "lips"), "whole person"))
        assertEquals(listOf("hair"), PartWords.tapped(listOf("whole person"), "hair"))
        // the clothes are the top too
        assertEquals(listOf("hair", "clothes"), PartWords.tapped(listOf("hair", "top"), "clothes"))
        assertEquals(listOf("top"), PartWords.tapped(listOf("clothes"), "top"))
    }

    @Test
    fun `masks are named after their parts and their edits`() {
        assertEquals("Face skin", PartWords.maskName(listOf("Face skin")))
        assertEquals("Face skin and Neck", PartWords.maskName(listOf("Face skin", "Neck")))
        assertEquals("Face skin and 2 more", PartWords.maskName(listOf("Face skin", "Neck", "Hair")))
        assertEquals("Brighten the face", PartWords.suggested(listOf("Face skin"), 0.4, "Face skin"))
        assertEquals("Darken the eyes", PartWords.suggested(listOf("Iris", "Eye whites"), -0.2, "x"))
        assertEquals("Whiter teeth", PartWords.suggested(listOf("Teeth"), 0.2, "Teeth"))
        assertEquals("My sky", PartWords.suggested(listOf("Sky"), 0.0, "My sky"))
        assertEquals("Mask 2", PartWords.suggested(listOf("Hair", "Lips"), 0.4, "Mask 2"))
        assertEquals("Mask 2", PartWords.suggested(listOf("Brush 1"), 0.4, "Mask 2"))
    }

    @Test
    fun `finding and not finding is said in plain words`() {
        assertEquals("Finding the face", PartWords.finding(listOf("face skin, main person")))
        assertEquals("Finding the eyes", PartWords.finding(listOf("iris", "eye whites")))
        assertEquals("Finding the subject", PartWords.finding(listOf("subject", "sky")))
        assertEquals("Finding the person", PartWords.finding(listOf("hair", "lips")))
        assertEquals("No teeth to see in this photo.", PartWords.none(listOf("teeth")))
        assertEquals("No face in this photo.", PartWords.none(listOf("face skin")))
        assertEquals("None of this is to be seen in this photo.", PartWords.none(listOf("face skin", "teeth")))
        assertEquals("Iris, eye whites", PartWords.finds(listOf("iris", "eye whites", "iris, main person")))
        assertEquals("a face", PartWords.without(listOf("face skin")))
    }
}

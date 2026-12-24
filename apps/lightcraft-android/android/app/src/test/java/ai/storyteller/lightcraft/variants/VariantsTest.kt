package ai.storyteller.lightcraft.variants

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A photo's edit variants as kept on the phone: names, the one edited, the main one. */
class VariantsTest {
    @Test
    fun variantsReadBackAsWritten() {
        val v = Variants(listOf("Edit", "Warm", "Black and white"), "Warm", "Black and white")
        assertEquals(v, Variants.decode(v.encode()))
        val noMain = Variants(listOf("Edit", "Warm"), "Edit")
        assertEquals(noMain, Variants.decode(noMain.encode()))
    }

    @Test
    fun theMainOneIsTheEditedOneUntilAnotherIsChosen() {
        assertEquals("Warm", Variants(listOf("Edit", "Warm"), "Warm").mainName)
        assertEquals("Edit", Variants(listOf("Edit", "Warm"), "Warm", "Edit").mainName)
        // a main one that has gone: the edited one
        assertEquals("Warm", Variants(listOf("Edit", "Warm"), "Warm", "Gone").mainName)
    }

    @Test
    fun variantsAreLetteredInOrderAndNewOnesGetAFreeName() {
        val v = Variants(listOf("Edit", "Warm"), "Edit")
        assertEquals("B · Warm", v.label("Warm"))
        assertEquals("Variant C", v.nextName())
        assertEquals("Variant D", Variants(listOf("Edit", "Warm", "Variant C"), "Edit").nextName())
        assertEquals("AA", Variants.letterOf(26))
    }

    @Test
    fun aMainEditChosenInShutterkeepIsTakenWhenItIsLater() {
        val v = Variants(listOf("Edit", "Warm"), "Edit", "Edit", mainAt = 50)
        assertEquals(v, Variants.decode(v.encode()))
        assertEquals(v.copy(main = "Warm", mainAt = 60), v.chosen("warm", 60))
        assertNull(v.chosen("Warm", 50))
        assertNull(v.chosen("Edit", 60))
        assertNull(v.chosen("Gone", 60))
    }

    @Test
    fun damagedOrEmptyTextIsNotRead() {
        assertNull(Variants.decode(null))
        assertNull(Variants.decode("not json"))
        assertNull(Variants.decode("""{"names":[],"current":"x"}"""))
        // a current one that isn't among the names: the first
        assertEquals("A1", Variants.decode("""{"names":["A1","B1"],"current":"Z"}""")?.current)
    }

    @Test
    fun onlyVariantVersionsAreTakenForVariants() {
        assertEquals("Warm", Variants.variantOf(Variants.versionName("Warm"), auto = false))
        assertNull(Variants.variantOf(Variants.versionName("Warm"), auto = true))
        assertNull(Variants.variantOf("Version 1", auto = false))
    }

    @Test
    fun typedNamesAreFitForFileNames() {
        assertEquals("Warm look", Variants.cleanName("  Warm (look)/ "))
        assertEquals(40, Variants.cleanName("x".repeat(80)).length)
    }
}

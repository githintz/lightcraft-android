package ai.storyteller.lightcraft.shutterkeep

import com.githin.nikontransfer.cloud.ByteArraySource
import com.githin.nikontransfer.cloud.MediaItem
import com.githin.nikontransfer.cloud.MediaKind
import com.githin.nikontransfer.cloud.MediaSource
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which saved files can be made again from the raw, and what a file says about how it was made. */
class RawAgainTest {
    private val day = "Photos/2026/2026-12-26"
    private fun item(path: String, added: Long = 0) = MediaItem(
        id = "drive.$path", name = path.substringAfterLast('/'), kind = if (path.endsWith(".NEF")) MediaKind.RAW else MediaKind.PHOTO, source = MediaSource.DRIVE,
        size = 1, content = path, album = path.substringBeforeLast('/'), path = path, added = added, starred = false, copies = 1,
    )
    private fun found(items: List<MediaItem>, variants: List<String> = emptyList()) = RawAgain.candidates(items) { variants }.map { it.first.name to it.second.name }

    @Test
    fun aSavedJpegOfANefIsFoundWithItsPhoto() {
        val nef = item("$day/DSC_1.NEF")
        assertEquals(listOf("DSC_1.jpg" to "DSC_1.NEF"), found(listOf(nef, item("$day/Edited/DSC_1.jpg"))))
        assertEquals("any letter case", listOf("dsc_1.JPG" to "DSC_1.NEF"), found(listOf(nef, item("$day/edited/dsc_1.JPG"))))
        assertEquals("the camera's own JPEG isn't one", emptyList<Any>(), found(listOf(nef, item("$day/DSC_1.JPG"))))
        assertEquals("another album's", emptyList<Any>(), found(listOf(nef, item("Photos/2026/2026-12-25/Edited/DSC_1.jpg"))))
        assertEquals("other files", emptyList<Any>(), found(listOf(nef, item("$day/Edited/DSC_1.tif"), item("$day/Edited/DSC_2.jpg"))))
        assertEquals("of another raw", emptyList<Any>(), found(listOf(item("$day/DSC_1.DNG"), item("$day/Edited/DSC_1.jpg"))))
    }

    @Test
    fun ofNumberedVersionsOnlyTheNewestIsLeftToReplace() {
        val nef = item("$day/DSC_1.NEF")
        val files = listOf(item("$day/Edited/DSC_1.jpg", 10), item("$day/Edited/DSC_1 (1).jpg", 30), item("$day/Edited/DSC_1 (2).jpg", 20))
        assertEquals(listOf("DSC_1 (1).jpg" to "DSC_1.NEF"), found(files + nef))
        // named after something this phone doesn't know: whose edit it is can't be told
        assertEquals(emptyList<Any>(), found(listOf(nef, item("$day/Edited/DSC_1 (Warm).jpg"), item("$day/Edited/DSC_1-HDR.jpg"))))
    }

    @Test
    fun withVariantsTheirOwnFilesAreFound() {
        val nef = item("$day/DSC_1.NEF")
        val files = listOf(item("$day/Edited/DSC_1.jpg", 10), item("$day/Edited/DSC_1 (Warm).jpg", 5), item("$day/Edited/DSC_1 (Variant B).jpg", 7))
        assertEquals(listOf("DSC_1 (Variant B).jpg" to "DSC_1.NEF", "DSC_1 (Warm).jpg" to "DSC_1.NEF"), found(files + nef, listOf("Edit", "Warm", "Variant B")))
        assertEquals("Warm", RawAgain.variantOf("DSC_1 (Warm).jpg", "DSC_1.NEF", listOf("Edit", "Warm")))
        assertNull(RawAgain.variantOf("DSC_1.jpg", "DSC_1.NEF", listOf("Edit", "Warm")))
    }

    /** A JPEG's headers: [software] in its EXIF block, then its size. */
    private fun jpeg(software: String?, width: Int, height: Int, little: Boolean = true): ByteArray {
        val out = ByteArrayOutputStream()
        fun n(v: Int, bytes: Int, small: Boolean = false) = (0 until bytes).map { (v shr (8 * if (small) it else bytes - 1 - it)).toByte() }.toByteArray()
        out.write(n(0xFFD8, 2))
        out.write(n(0xFFE0, 2) + n(4, 2) + byteArrayOf(1, 2))
        software?.let {
            val text = it.toByteArray() + 0
            val tiff = (if (little) "II" else "MM").toByteArray() + n(42, 2, little) + n(8, 4, little) + n(2, 2, little) +
                n(0x0112, 2, little) + n(3, 2, little) + n(1, 4, little) + n(1, 2, little) + ByteArray(2) +
                n(0x0131, 2, little) + n(2, 2, little) + n(text.size, 4, little) + n(38, 4, little) + ByteArray(4) + text
            val block = "Exif\u0000\u0000".toByteArray() + tiff
            out.write(n(0xFFE1, 2) + n(block.size + 2, 2) + block)
        }
        out.write(n(0xFFC0, 2) + n(17, 2) + byteArrayOf(8) + n(height, 2) + n(width, 2) + ByteArray(10))
        out.write(n(0xFFDA, 2) + ByteArray(40))
        return out.toByteArray()
    }

    private fun made(b: ByteArray) = RawAgain.made(ByteArraySource(b))

    @Test
    fun aFileSaysWhoMadeItAndFromWhat() {
        for (little in listOf(true, false)) {
            val m = made(jpeg("LightCraft", 8256, 5504, little))
            assertEquals(RawAgain.Made("LightCraft", 8256), m)
            assertTrue(m.fromPicture && !m.fromRaw)
        }
        assertEquals("upright", 4096, made(jpeg("LightCraft", 2731, 4096)).longEdge)
        val raw = made(jpeg("LightCraft+some-1", 8256, 5504))
        assertTrue(raw.fromRaw && !raw.fromPicture)
        // another program's, or nobody's: never replaced
        for (s in listOf("Adobe Photoshop Lightroom Classic 15.0", "NIKON Z 8 Ver.03.00", null)) assertFalse(made(jpeg(s, 8256, 5504)).let { it.fromPicture || it.fromRaw })
    }

    @Test
    fun aDamagedFileIsNobodys() {
        val whole = jpeg("LightCraft", 8256, 5504)
        for (n in whole.indices) made(whole.copyOf(n))
        assertNull(made(ByteArray(64)).by)
        assertNull(made(ByteArray(0)).by)
    }

    @Test
    fun aJobSaysWhatItMakesAgain() {
        // (org.json isn't there in these tests: what isn't one of its jobs is an ordinary save)
        assertNull(RawAgain.nameIn("""{"format":"jpeg"}"""))
        assertNull(RawAgain.nameIn("what is this"))
    }
}

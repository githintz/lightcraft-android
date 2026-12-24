package ai.storyteller.lightcraft.shutterkeep

import com.githin.nikontransfer.cloud.ByteArraySource
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Test

class NefFrontTest {
    private val jpegAt = 4096
    private val jpegLength = 600_000
    private val rawAt = 700_416

    /** A file laid out as a Z 8's: a thumbnail's directory, then sub-directories for the JPEG and the raw data. */
    private fun nef(rawStart: ByteArray, order: ByteOrder = ByteOrder.LITTLE_ENDIAN, jpeg: Int = jpegLength): ByteArray {
        val b = ByteBuffer.wrap(ByteArray(2_000_000)).order(order)
        b.put(if (order == ByteOrder.LITTLE_ENDIAN) "II".toByteArray() else "MM".toByteArray()).putShort(42).putInt(8)
        fun ifd(at: Int, vararg tags: Triple<Int, Int, Int>) {
            b.position(at)
            b.putShort(tags.size.toShort())
            for ((tag, n, v) in tags) b.putShort(tag.toShort()).putShort(4).putInt(n).putInt(v)
            b.putInt(0)
        }
        ifd(8, Triple(0x14A, 2, 200), Triple(0x201, 1, 1000), Triple(0x202, 1, 900))
        b.position(200); b.putInt(300).putInt(400)
        ifd(300, Triple(0x201, 1, jpegAt), Triple(0x202, 1, jpeg))
        ifd(400, Triple(0x100, 1, 8280), Triple(0x103, 1, 34713), Triple(0x111, 1, rawAt), Triple(0x117, 1, 1_200_000))
        b.position(rawAt); b.put(rawStart)
        return b.array()
    }

    private val highEfficiency = byteArrayOf(0xFF.toByte(), 0x10, 0xFF.toByte(), 0x50)

    @Test
    fun `of a High Efficiency file only its front is needed`() {
        for (o in listOf(ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN)) assertEquals(rawAt + 4096L, NefFront.of(ByteArraySource(nef(highEfficiency, o))))
    }

    @Test
    fun `all of any other file is`() {
        // lossless: its raw data is decoded
        assertEquals(null, NefFront.of(ByteArraySource(nef(byteArrayOf(1, 2, 3, 4)))))
        // no large JPEG inside, or one that isn't all before the raw data
        assertEquals(null, NefFront.of(ByteArraySource(nef(highEfficiency, jpeg = 100_000))))
        assertEquals(null, NefFront.of(ByteArraySource(nef(highEfficiency, jpeg = 699_000))))
        // cut short, or no NEF at all
        assertEquals(null, NefFront.of(ByteArraySource(nef(highEfficiency).copyOf(rawAt))))
        assertEquals(null, NefFront.of(ByteArraySource(ByteArray(3))))
        assertEquals(null, NefFront.of(ByteArraySource("JFIF".toByteArray())))
    }

    /** The start of a JPEG of [w] x [h]: a quantisation table, then its frame. */
    private fun jpeg(w: Int, h: Int) = byteArrayOf(-1, 0xD8.toByte(), -1, 0xDB.toByte(), 0, 4, 0, 0, -1, 0xC0.toByte(), 0, 17, 8, (h shr 8).toByte(), h.toByte(), (w shr 8).toByte(), w.toByte(), 3)

    /** A NEF with a thumbnail and two pictures beside its raw data, the second [small] px wide. */
    private fun pictures(small: Int): ByteArray {
        val b = ByteBuffer.wrap(nef(byteArrayOf(1, 2, 3, 4)))
        b.order(ByteOrder.LITTLE_ENDIAN)
        // a third sub-directory, for the small picture
        b.position(10 + 4); b.putInt(3)
        b.position(208); b.putInt(500)
        b.position(500); b.putShort(2)
        for ((tag, v) in listOf(0x201 to 610_000, 0x202 to 80_000)) b.putShort(tag.toShort()).putShort(4).putInt(1).putInt(v)
        b.position(jpegAt); b.put(jpeg(8256, 5504))
        b.position(610_000); b.put(jpeg(small, small * 2 / 3))
        return b.array()
    }

    @Test
    fun `a small preview needs the headers and the smallest picture that is large enough`() {
        val parts = NefFront.forPreview(ByteArraySource(pictures(1620)))!!
        assertEquals(listOf(320L * 1024, 610_000L, 80_000L), listOf(parts.head, parts.jpegAt, parts.jpegLength))
        // too small a picture: the large one
        assertEquals(jpegAt.toLong(), NefFront.forPreview(ByteArraySource(pictures(640)))!!.jpegAt)
    }

    @Test
    fun `a file without such a picture is needed whole`() {
        assertEquals(null, NefFront.forPreview(ByteArraySource(nef(highEfficiency))))
        assertEquals(null, NefFront.forPreview(ByteArraySource(pictures(1620).copyOf(1000))))
        assertEquals(null, NefFront.forPreview(ByteArraySource(ByteArray(3))))
    }
}

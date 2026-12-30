package com.githin.nikontransfer.cloud

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** How a photo was taken, from every kind of file it may be in. */
class ExifFactsTest {
    private class E(val tag: Int, val type: Int, val count: Int, val value: ByteArray)

    private fun text(tag: Int, s: String) = E(tag, 2, s.length + 1, s.toByteArray(Charsets.ISO_8859_1) + 0)
    private fun ratio(vararg v: Pair<Int, Int>) = ByteBuffer.allocate(8 * v.size).order(ByteOrder.BIG_ENDIAN).apply { v.forEach { putInt(it.first).putInt(it.second) } }.array()
    private fun short(tag: Int, v: Int) = E(tag, 3, 1, ByteBuffer.allocate(2).putShort(v.toShort()).array())
    private fun long(tag: Int, v: Int) = E(tag, 4, 1, ByteBuffer.allocate(4).putInt(v).array())

    /** An IFD (big-endian) that will stand at [at], its values behind it. */
    private fun ifd(at: Int, es: List<E>): ByteArray {
        val head = ByteBuffer.allocate(2 + 12 * es.size + 4)
        val data = ByteArrayOutputStream()
        head.putShort(es.size.toShort())
        for (e in es.sortedBy { it.tag }) {
            head.putShort(e.tag.toShort()).putShort(e.type.toShort()).putInt(e.count)
            if (e.value.size <= 4) head.put(e.value.copyOf(4)) else { head.putInt(at + head.capacity() + data.size()); data.write(e.value) }
        }
        return head.array() + data.toByteArray()
    }

    private val shot = listOf(
        E(0x829A, 5, 1, ratio(1 to 250)), E(0x829D, 5, 1, ratio(56 to 10)), short(0x8827, 400), text(0x9003, "2009:07:04 18:20:00"), E(0x920A, 5, 1, ratio(35 to 1)),
    )
    private val whole = ShotFacts("NIKON D90", null, 35.0, 5.6, 1.0 / 250, 400, ExifFacts.time("2009:07:04 18:20:00"))

    /** A TIFF with its first IFD [gap] bytes into the file, and its EXIF as far behind that. */
    private fun tiff(shot: List<E> = this.shot, gap: Int = 8, main: List<E> = listOf(text(0x010F, "NIKON CORPORATION"), text(0x0110, "NIKON D90"))): ByteArray {
        val size = ifd(gap, main + long(0x8769, 0)).size
        val exif = gap + size + (gap - 8)
        val out = ByteArray(exif) + ifd(exif, shot)
        ByteBuffer.wrap(out).put("MM".toByteArray()).putShort(42).putInt(gap)
        ifd(gap, main + long(0x8769, exif)).copyInto(out, gap)
        return out
    }

    private fun seg(m: Int, d: ByteArray) = byteArrayOf(-1, m.toByte(), ((d.size + 2) shr 8).toByte(), (d.size + 2).toByte()) + d
    private fun jpeg(vararg segments: ByteArray) = segments.fold(byteArrayOf(-1, 0xD8.toByte())) { a, b -> a + b } + seg(0xDA, ByteArray(6)) + ByteArray(3000)
    private fun exif(t: ByteArray) = seg(0xE1, "Exif\u0000\u0000".toByteArray() + t)
    private fun xmp(x: String) = seg(0xE1, "http://ns.adobe.com/xap/1.0/\u0000$x".toByteArray())
    private fun box(type: String, body: ByteArray) = ByteBuffer.allocate(8 + body.size).putInt(8 + body.size).put(type.toByteArray()).put(body).array()
    private fun read(b: ByteArray) = ExifFacts.read(ByteArraySource(b))

    /** Counts what is downloaded. */
    private class Counted(val b: ByteArray) : ByteSource {
        var bytes = 0
        override val size get() = b.size.toLong()
        override fun read(position: Long, dst: ByteArray, off: Int, len: Int) { bytes += len; ByteArraySource(b).read(position, dst, off, len) }
    }

    @Test
    fun `details are found wherever in the file an editor put them, with little downloaded`() {
        assertEquals(whole, read(tiff()))
        // a TIFF written by an editor has them behind its picture
        val far = Counted(tiff(gap = 3_000_000))
        assertEquals(whole, ExifFacts.read(far))
        assertTrue(far.bytes <= 4 * 64 * 1024, "${far.bytes}")
        // a JPEG with colour profiles and other blocks of up to 64 KB before its EXIF
        val blocks = Array(7) { seg(0xE2, ByteArray(60_000)) }
        assertEquals(whole, read(jpeg(*blocks, exif(tiff()))))
        // bytes that fill up before a marker
        assertEquals(whole, read(byteArrayOf(-1, 0xD8.toByte(), -1, -1, -1) + exif(tiff()) + seg(0xDA, ByteArray(6))))
    }

    @Test
    fun `an older camera's lens is given by its range`() {
        val range = ratio(180 to 10, 1050 to 10, 35 to 10, 56 to 10)
        val dir = ifd(8, listOf(E(0x0084, 5, 4, range), short(0x0089, 0x10)))
        val note = "Nikon\u0000".toByteArray() + byteArrayOf(2, 0x10, 0, 0) + "MM".toByteArray() + byteArrayOf(0, 42, 0, 0, 0, 8) + dir
        val f = read(jpeg(exif(tiff(shot + E(0x927C, 7, note.size, note)))))
        assertEquals("18-105 mm f/3.5-5.6", f.lens)
        assertEquals(true, f.bracketed)
        assertEquals("50 mm f/1.8", read(tiff(shot + E(0xA432, 5, 4, ratio(50 to 1, 50 to 1, 18 to 10, 18 to 10)))).lens)
        // its name, where there is one
        assertEquals("AF-S 50mm", read(tiff(shot + E(0xA432, 5, 4, ratio(50 to 1, 50 to 1, 18 to 10, 18 to 10)) + text(0xA434, "AF-S 50mm"))).lens)
        assertEquals(null, read(tiff(shot + text(0xA434, "----"))).lens)
    }

    @Test
    fun `values some cameras write another way count too`() {
        val f = read(tiff(listOf(E(0x9201, 10, 1, ratio(6 to 1)), E(0x9202, 5, 1, ratio(4 to 1)), short(0x8827, 65535), long(0x8832, 102400))))
        assertEquals(1.0 / 64, f.exposure!!, 1e-9)
        assertEquals(4.0, f.fNumber!!, 1e-9)
        assertEquals(102400, f.iso)
    }

    @Test
    fun `what an export left out of the EXIF is taken from its XMP`() {
        val x = """<rdf:Description tiff:Make="NIKON CORPORATION" tiff:Model="NIKON D90" aux:Lens="18.0-105.0 mm f/3.5-5.6" exif:FNumber="8/1" exif:FocalLength="350/10">
            <exif:ExposureTime>1/60</exif:ExposureTime><exif:ISOSpeedRatings><rdf:Seq><rdf:li>800</rdf:li></rdf:Seq></exif:ISOSpeedRatings></rdf:Description>"""
        val f = read(jpeg(xmp(x)))
        assertEquals(ShotFacts("NIKON D90", "18.0-105.0 mm f/3.5-5.6", 35.0, 8.0, 1.0 / 60, 800), f)
        // the EXIF goes first
        assertEquals(5.6 to 400, read(jpeg(xmp(x), exif(tiff()))).let { it.fNumber to it.iso })
        assertEquals(ShotFacts(), read(jpeg(xmp("""<x tiff:Orientation="1" exif:FNumber="0/0"/>"""))))
    }

    @Test
    fun `HEIC, CR3, RAF, PNG and WebP`() {
        val t = tiff()
        // HEIC: an item named Exif, whose place another box gives
        fun heic(at: Int): ByteArray {
            val info = box("infe", byteArrayOf(2, 0, 0, 0, 0, 7, 0, 0) + "Exif".toByteArray() + 0)
            val place = ByteBuffer.allocate(6 + 2 + 2 + 2 + 2 + 8).putInt(0).putShort(0x4400).putShort(1).putShort(7).putShort(0).putShort(1).putInt(at).putInt(t.size + 4).array()
            return box("ftyp", "heic0000".toByteArray()) + box("meta", ByteArray(4) + box("iinf", byteArrayOf(0, 0, 0, 0, 0, 1) + info) + box("iloc", place))
        }
        val h = heic(0).size
        assertEquals(whole, read(heic(h) + ByteArray(4) + t))
        val canon = box("ftyp", "crx 0000".toByteArray()) + box("moov", box("uuid", ByteArray(16) { 9 } + box("CMT1", t)))
        assertEquals(whole, read(canon))
        val j = jpeg(exif(t))
        val raf = ByteBuffer.allocate(120 + j.size).put("FUJIFILMCCD-RAW 0201".toByteArray()).apply { position(84); putInt(120).putInt(j.size); position(120); put(j) }.array()
        assertEquals(whole, read(raf))
        fun chunk(n: String, d: ByteArray) = ByteBuffer.allocate(12 + d.size).putInt(d.size).put(n.toByteArray()).put(d).array()
        assertEquals(whole, read(byteArrayOf(0x89.toByte()) + "PNG\r\n\u001a\n".toByteArray() + chunk("IHDR", ByteArray(13)) + chunk("eXIf", t) + chunk("IEND", ByteArray(0))))
        fun riff(n: String, d: ByteArray) = n.toByteArray() + ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(d.size).array() + d + ByteArray(d.size % 2)
        assertEquals(whole, read("RIFF0000WEBP".toByteArray() + riff("VP8 ", ByteArray(33)) + riff("EXIF", t)))
    }

    @Test
    fun `broken files are no harm, and one that can't be reached isn't taken for empty`() {
        val r = Random(5)
        for (good in listOf(tiff(), jpeg(exif(tiff())), jpeg(xmp("<x tiff:Model='A'/>")))) {
            for (n in 0 until good.size step 7) read(good.copyOf(n))
            repeat(400) { read(good.copyOf().also { b -> repeat(4) { b[r.nextInt(minOf(400, b.size))] = r.nextInt().toByte() } }) }
        }
        val away = object : ByteSource {
            override val size = 100_000L
            override fun read(position: Long, dst: ByteArray, off: Int, len: Int): Unit = throw CloudException.Transient("not now")
        }
        assertFailsWith<CloudException.Transient> { ExifFacts.read(away) }
    }
}

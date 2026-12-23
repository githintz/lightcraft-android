package com.githin.nikontransfer.cloud

import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.time.Instant
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Synthetic files laid out like the real ones (TIFF IFDs, EXIF, Nikon maker notes, QuickTime atoms). */
class MediaInspectorTest {
    /** A JPEG-looking blob: SOI, a SOF of [sof], filler marked with [fill], EOI. */
    private fun jpeg(len: Int, fill: Int = 1, sof: Int = 0xC0) = ByteArray(len) { fill.toByte() }.also {
        it[0] = 0xFF.toByte(); it[1] = 0xD8.toByte(); it[2] = 0xFF.toByte(); it[3] = sof.toByte(); it[4] = 0; it[5] = 8
        it[len - 2] = 0xFF.toByte(); it[len - 1] = 0xD9.toByte()
    }

    private class Writer(size: Int, val little: Boolean) {
        val b = ByteArray(size)
        fun u16(at: Int, v: Int) {
            if (little) { b[at] = v.toByte(); b[at + 1] = (v shr 8).toByte() } else { b[at] = (v shr 8).toByte(); b[at + 1] = v.toByte() }
        }
        fun u32(at: Int, v: Int) {
            if (little) for (i in 0..3) b[at + i] = (v shr (8 * i)).toByte() else for (i in 0..3) b[at + i] = (v shr (24 - 8 * i)).toByte()
        }
        fun bytes(at: Int, data: ByteArray) = System.arraycopy(data, 0, b, at, data.size)
        fun header(at: Int, ifd: Int) {
            b[at] = if (little) 'I'.code.toByte() else 'M'.code.toByte(); b[at + 1] = b[at]
            u16(at + 2, 42); u32(at + 4, ifd)
        }
        /** An IFD at [at] (offsets in [entries] relative to the TIFF base); entries are (tag, type, count, value). */
        fun ifd(at: Int, entries: List<IntArray>, next: Int = 0) {
            u16(at, entries.size)
            for ((i, e) in entries.withIndex()) {
                val p = at + 2 + 12 * i
                u16(p, e[0]); u16(p + 2, e[1]); u32(p + 4, e[2])
                if (e[1] == 3 && e[2] == 1) u16(p + 8, e[3]) else u32(p + 8, e[3])
            }
            u32(at + 2 + 12 * entries.size, next)
        }
    }

    private fun e(tag: Int, type: Int, count: Int, value: Int) = intArrayOf(tag, type, count, value)

    /** A NEF: orientation, a full-size JPEG in a sub-IFD, an EXIF date, a Nikon maker note with a small preview. */
    private fun nef(little: Boolean): Triple<ByteArray, ByteArray, ByteArray> {
        val small = jpeg(30_000, 2)
        val big = jpeg(100_000, 3)
        val w = Writer(150_000, little)
        w.header(0, 8)
        w.ifd(8, listOf(e(0x0112, 3, 1, 6), e(0x014A, 4, 1, 100), e(0x8769, 4, 1, 200)))
        w.ifd(100, listOf(e(0x00FE, 4, 1, 0), e(0x0201, 4, 1, 45_000), e(0x0202, 4, 1, big.size)))
        w.ifd(200, listOf(e(0x9003, 2, 20, 300), e(0x927C, 7, 10 + 200 + small.size, 400)))
        w.bytes(300, "2026:12:07 10:20:30\u0000".toByteArray())
        // maker note: "Nikon\0", version, its own TIFF whose IFD's tag 0x0011 points at the preview IFD
        w.bytes(400, "Nikon\u0000\u0002\u0010\u0000\u0000".toByteArray(Charsets.ISO_8859_1))
        w.header(410, 8)
        w.ifd(418, listOf(e(0x0011, 13, 1, 100)))
        w.ifd(510, listOf(e(0x0201, 4, 1, 200), e(0x0202, 4, 1, small.size)))
        w.bytes(610, small)
        w.bytes(45_000, big)
        return Triple(w.b, small, big)
    }

    @Test
    fun `NEF previews, date and orientation, in either byte order`() {
        for (little in listOf(true, false)) {
            val (file, small, big) = nef(little)
            val src = ByteArraySource(file)
            val info = MediaInspector.inspect(src, "DSC_0001.NEF")
            assertEquals(listOf(EmbeddedJpeg(610, small.size.toInt()), EmbeddedJpeg(45_000, big.size)), info.previews, "little=$little")
            assertEquals(6, info.orientation)
            assertEquals(Instant.parse("2026-12-07T10:20:30Z").toEpochMilli(), info.taken)
            assertContentEquals(small, MediaInspector.readJpeg(src, info.thumbnail()!!))
            assertContentEquals(big, MediaInspector.readJpeg(src, info.largest()!!))
        }
    }

    /** A 50 MB NEF, its previews spread out as a camera does: a small one early, bigger ones megabytes in. */
    private fun bigNef(): Pair<ByteArray, ByteArray> {
        val small = jpeg(90_000, 2)
        val w = Writer(50 shl 20, true)
        w.header(0, 8)
        w.ifd(8, listOf(e(0x0112, 3, 1, 1), e(0x014A, 4, 2, 90), e(0x8769, 4, 1, 400)))
        w.u32(90, 100); w.u32(94, 200)
        w.ifd(100, listOf(e(0x0201, 4, 1, 5 shl 20), e(0x0202, 4, 1, 6_000_000)))
        w.ifd(200, listOf(e(0x0201, 4, 1, 2 shl 20), e(0x0202, 4, 1, 700_000)))
        w.ifd(400, listOf(e(0x9003, 2, 20, 500), e(0x927C, 7, 300_000, 600)))
        w.bytes(500, "2026:12:06 10:20:30\u0000".toByteArray())
        w.bytes(600, "Nikon\u0000\u0002\u0010\u0000\u0000".toByteArray(Charsets.ISO_8859_1))
        w.header(610, 8)
        w.ifd(618, listOf(e(0x0011, 13, 1, 100)))
        w.ifd(710, listOf(e(0x0201, 4, 1, 100_000), e(0x0202, 4, 1, small.size)))
        w.bytes(100_610, small)
        w.bytes(2 shl 20, jpeg(700_000, 3))
        w.bytes(5 shl 20, jpeg(6_000_000, 4))
        return w.b to small
    }

    private class Counting(private val file: ByteArray) : Provider {
        override val info get() = ProviderInfo("test", "test", null)
        override fun quota() = Quota(null, 0)
        override fun put(name: ObjectName, data: ByteSource, onProgress: (Long) -> Unit): RemoteRef = error("only read")
        override fun get(remote: RemoteRef, maxLen: Long): ByteArray = error("never the whole file")
        override fun delete(remote: RemoteRef) = error("only read")
        override fun list(prefix: String): List<Listed> = emptyList()
        var requests = 0
        var bytes = 0L
        override fun getRange(remote: RemoteRef, offset: Long, length: Int, maxLen: Long): ByteArray {
            requests++
            bytes += length
            return file.copyOfRange(offset.toInt(), offset.toInt() + length)
        }
    }

    @Test
    fun `a RAW file's grid picture takes a small part of the megabytes a full look does`() {
        val (file, small) = bigNef()
        val full = Counting(file)
        val whole = PlainReader(full, RemoteRef("/x"), file.size.toLong())
        assertContentEquals(small, MediaInspector.readJpeg(whole, MediaInspector.inspect(whole, "x.NEF").thumbnail()!!))
        val lean = Counting(file)
        val g = MediaInspector.gridPicture(PieceReader(lean, RemoteRef("/x"), file.size.toLong()), "x.NEF")
        println("grid picture: ${full.requests} requests, ${full.bytes} bytes before; ${lean.requests} requests, ${lean.bytes} bytes now")
        assertContentEquals(small, g.jpeg)
        assertEquals(Instant.parse("2026-12-06T10:20:30Z").toEpochMilli(), g.info.taken)
        assertEquals(listOf(90_000, 700_000, 6_000_000), g.info.previews.map { it.length })
        assertEquals(1, lean.requests)
        assertEquals(PieceReader.HEAD.toLong(), lean.bytes)
        assertTrue(full.bytes >= 3 shl 20)
    }

    @Test
    fun `a grid picture that isn't a picture after all gives way to the next one`() {
        val (file, _) = bigNef()
        file[100_610] = 0 // the small one damaged
        val g = MediaInspector.gridPicture(ByteArraySource(file), "x.NEF")
        assertEquals(700_000, g.jpeg?.size)
        assertEquals(listOf(700_000, 6_000_000), g.info.previews.map { it.length })
        assertEquals(null, MediaInspector.gridPicture(ByteArraySource(ByteArray(5000)), "x.NEF").jpeg)
    }

    @Test
    fun `a file read in pieces is the file, wherever and however much is read`() {
        val file = ByteArray(9_000_001) { (it * 31 + it / 7).toByte() }
        val r = PieceReader(Counting(file), RemoteRef("/x"), file.size.toLong())
        val rnd = java.util.Random(5)
        repeat(300) {
            val len = if (it % 50 == 0) 3_000_000 + rnd.nextInt(100) else rnd.nextInt(300_000)
            val at = rnd.nextInt(file.size - len + 1)
            val got = ByteArray(len + 2)
            r.read(at.toLong(), got, 1, len)
            assertContentEquals(file.copyOfRange(at, at + len), got.copyOfRange(1, len + 1))
        }
        val end = ByteArray(1)
        r.read(file.size - 1L, end, 0, 1)
        assertEquals(file.last(), end[0])
    }

    @Test
    fun `a DNG's lossless raw data is not taken for a preview`() {
        val raw = jpeg(5_000, 4, sof = 0xC3)
        val preview = jpeg(8_000, 5)
        val w = Writer(20_000, true)
        w.header(0, 8)
        // IFD0: a preview strip (new subfile type 1, compression 7); its sub-IFD: the raw image (type 0, lossless JPEG)
        w.ifd(8, listOf(e(0x00FE, 4, 1, 1), e(0x0103, 3, 1, 7), e(0x0111, 4, 1, 1_000), e(0x0117, 4, 1, preview.size), e(0x014A, 4, 1, 200)))
        w.ifd(200, listOf(e(0x00FE, 4, 1, 1), e(0x0103, 3, 1, 7), e(0x0111, 4, 1, 10_000), e(0x0117, 4, 1, raw.size)))
        w.bytes(1_000, preview)
        w.bytes(10_000, raw)
        val info = MediaInspector.inspect(ByteArraySource(w.b), "x.dng")
        assertEquals(listOf(EmbeddedJpeg(1_000, preview.size)), info.previews)
    }

    @Test
    fun `a JPEG's EXIF thumbnail and date`() {
        val thumb = jpeg(6_000, 7)
        val out = ByteArrayOutputStream()
        val tiff = Writer(200 + thumb.size, true)
        tiff.header(0, 8)
        tiff.ifd(8, listOf(e(0x0112, 3, 1, 8), e(0x8769, 4, 1, 60)), next = 120)
        tiff.ifd(60, listOf(e(0x9003, 2, 20, 90)))
        tiff.bytes(90, "2025:01:02 03:04:05\u0000".toByteArray())
        tiff.ifd(120, listOf(e(0x0201, 4, 1, 200), e(0x0202, 4, 1, thumb.size)))
        tiff.bytes(200, thumb)
        val app1 = "Exif\u0000\u0000".toByteArray(Charsets.ISO_8859_1) + tiff.b
        out.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE1.toByte(), ((app1.size + 2) shr 8).toByte(), (app1.size + 2).toByte()))
        out.write(app1)
        out.write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0, 2))
        out.write(ByteArray(1000))
        val file = out.toByteArray()
        val info = MediaInspector.inspect(ByteArraySource(file), "IMG.JPG")
        assertEquals(listOf(EmbeddedJpeg(12L + 200, thumb.size)), info.previews)
        assertEquals(8, info.orientation)
        assertEquals(Instant.parse("2025-01-02T03:04:05Z").toEpochMilli(), info.taken)
    }

    /** A camera's JPEG: EXIF with a small thumbnail, an MPF block, the photo, then the larger previews after it. */
    private fun cameraJpeg(thumb: ByteArray, photo: Int, after: List<Pair<Int, ByteArray>>, little: Boolean): ByteArray {
        val tiff = Writer(200 + thumb.size, true)
        tiff.header(0, 8)
        tiff.ifd(8, listOf(e(0x0112, 3, 1, 6)), next = 120)
        tiff.ifd(120, listOf(e(0x0201, 4, 1, 200), e(0x0202, 4, 1, thumb.size)))
        tiff.bytes(200, thumb)
        fun segment(marker: Int, body: ByteArray) =
            byteArrayOf(0xFF.toByte(), marker.toByte(), ((body.size + 2) shr 8).toByte(), (body.size + 2).toByte()) + body
        val start = byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + segment(0xE1, "Exif\u0000\u0000".toByteArray(Charsets.ISO_8859_1) + tiff.b)
        val base = start.size + 8 // the MPF header: after the marker, its length and "MPF\0"
        val mpf = Writer(60 + 16 * (after.size + 1), little)
        val end = base + mpf.b.size + photo
        mpf.header(0, 8)
        mpf.ifd(8, listOf(e(0xB001, 4, 1, after.size + 1), e(0xB002, 7, 16 * (after.size + 1), 50)))
        fun u32(at: Int, v: Int) = mpf.bytes(at, ByteArray(4) { i -> (v ushr (8 * if (little) i else 3 - i)).toByte() })
        u32(50, 0x030000); u32(54, end)
        var at = end
        after.forEachIndexed { i, (type, data) ->
            u32(66 + 16 * i, type); u32(70 + 16 * i, data.size); u32(74 + 16 * i, at - base)
            at += data.size
        }
        return start + segment(0xE2, "MPF\u0000".toByteArray(Charsets.ISO_8859_1) + mpf.b) + segment(0xDB, ByteArray(photo - 4) { 3 }.take(60).toByteArray()) +
            ByteArray(photo - 64) { 5 } + after.fold(ByteArray(0)) { a, b -> a + b.second }
    }

    @Test
    fun `a camera JPEG's larger previews are found, and its grid picture takes little of the file`() {
        for (little in listOf(true, false)) {
            val thumb = jpeg(6_000, 1)
            val vga = jpeg(60_000, 2)
            val hd = jpeg(400_000, 3)
            val gain = jpeg(30_000, 4)
            val file = cameraJpeg(thumb, 5_000_000, listOf(0 to gain, 0x010002 to hd, 0x010001 to vga), little)
            val info = MediaInspector.inspect(ByteArraySource(file), "DSC_8370.JPG")
            assertEquals(listOf(thumb.size, vga.size, hd.size), info.previews.map { it.length })
            assertEquals(6, info.orientation)
            assertTrue(info.multi)
            var read = 0L
            var requests = 0
            val counted = object : Provider by FolderProvider(java.nio.file.Files.createTempDirectory("mpf").toFile(), "x") {
                override fun getRange(remote: RemoteRef, offset: Long, length: Int, maxLen: Long): ByteArray {
                    read += length; requests++
                    return file.copyOfRange(offset.toInt(), offset.toInt() + length)
                }
            }
            val g = MediaInspector.gridPicture(PieceReader(counted, RemoteRef("/x"), file.size.toLong(), head = PieceReader.headOf("DSC_8370.JPG")), "DSC_8370.JPG")
            assertContentEquals(vga, g.jpeg)
            // the start of the file, then the picture and nothing more
            assertEquals(2 to PieceReader.JPEG_HEAD.toLong() + vga.size, requests to read)
            assertTrue(info.hasThumbnail())
        }
    }

    @Test
    fun `an MPF block that points outside the file or lists nothing gives only the EXIF thumbnail`() {
        val thumb = jpeg(6_000, 1)
        val whole = cameraJpeg(thumb, 100_000, listOf(0x010001 to jpeg(60_000, 2)), true)
        val cut = whole.copyOf(whole.size - 30_000)
        assertEquals(listOf(thumb.size), MediaInspector.inspect(ByteArraySource(cut), "x.JPG").previews.map { it.length })
        val rnd = java.util.Random(7)
        repeat(3_000) {
            val bad = whole.copyOf()
            repeat(6) { bad[rnd.nextInt(6_500)] = rnd.nextInt().toByte() }
            MediaInspector.gridPicture(ByteArraySource(bad), "x.JPG")
        }
    }

    private fun box(type: String, vararg parts: ByteArray): ByteArray {
        val body = parts.fold(ByteArray(0)) { a, b -> a + b }
        val size = body.size + 8
        return byteArrayOf((size shr 24).toByte(), (size shr 16).toByte(), (size shr 8).toByte(), size.toByte()) + type.toByteArray(Charsets.ISO_8859_1) + body
    }

    @Test
    fun `Nikon MOV and NEV atoms, and the movie's date`() {
        val thumb = jpeg(4_000, 8)
        val view = jpeg(40_000, 9)
        val secs = Instant.parse("2026-12-07T08:00:00Z").epochSecond + 2_082_844_800L
        val mvhd = box("mvhd", byteArrayOf(0, 0, 0, 0), byteArrayOf((secs shr 24).toByte(), (secs shr 16).toByte(), (secs shr 8).toByte(), secs.toByte()), ByteArray(92))
        val file = box("ftyp", "qt  ".toByteArray(), ByteArray(4)) + box("mdat", ByteArray(50_000)) +
            box("moov", mvhd, box("udta", box("NCDT", box("NCTG", ByteArray(20)), box("NCTH", thumb), box("NCVW", view))))
        val info = MediaInspector.inspect(ByteArraySource(file), "DSC_0002.NEV")
        assertEquals(2, info.previews.size)
        assertContentEquals(thumb, MediaInspector.readJpeg(ByteArraySource(file), info.previews[0]))
        assertContentEquals(view, MediaInspector.readJpeg(ByteArraySource(file), info.thumbnail()!!))
        assertEquals(Instant.parse("2026-12-07T08:00:00Z").toEpochMilli(), info.taken)
    }

    @Test
    fun `Canon CR3 thumbnail and preview in uuid boxes, date from CMT2`() {
        val thmb = jpeg(9_000, 10)
        val prvw = jpeg(60_000, 11)
        val exif = Writer(100, true).apply {
            header(0, 8)
            ifd(8, listOf(e(0x9003, 2, 20, 40)))
            bytes(40, "2024:06:01 12:00:00\u0000".toByteArray())
        }.b
        val uuid1 = box("uuid", ByteArray(16) { 1 }, box("CMT2", exif), box("THMB", ByteArray(16), thmb))
        val uuid2 = box("uuid", ByteArray(16) { 2 }, ByteArray(8), box("PRVW", ByteArray(16), prvw))
        val file = box("ftyp", "crx ".toByteArray(), ByteArray(4)) + box("moov", uuid1) + uuid2 + box("mdat", ByteArray(1000))
        val info = MediaInspector.inspect(ByteArraySource(file), "IMG_1.CR3")
        assertEquals(listOf(thmb.size, prvw.size), info.previews.map { it.length })
        assertEquals(Instant.parse("2024-06-01T12:00:00Z").toEpochMilli(), info.taken)
    }

    @Test
    fun `hostile and damaged files give no preview, never a crash or a hang`() {
        val rnd = java.util.Random(42)
        repeat(300) { i ->
            val data = ByteArray(2_000 + rnd.nextInt(3_000)).also(rnd::nextBytes)
            when (i % 4) {
                0 -> { data[0] = 'I'.code.toByte(); data[1] = 'I'.code.toByte() }
                1 -> { data[0] = 'M'.code.toByte(); data[1] = 'M'.code.toByte() }
                2 -> "ftyp".toByteArray().copyInto(data, 4)
                3 -> { data[0] = 0xFF.toByte(); data[1] = 0xD8.toByte() }
            }
            val info = MediaInspector.inspect(ByteArraySource(data), "x")
            for (p in info.previews) assertTrue(p.offset + p.length <= data.size)
        }
        // an IFD that points at itself
        val loop = Writer(200, true).apply { header(0, 8); ifd(8, listOf(e(0x014A, 4, 1, 8), e(0x8769, 4, 1, 8)), next = 8) }.b
        assertEquals(MediaInfo(), MediaInspector.inspect(ByteArraySource(loop), "loop.nef"))
        // a preview pointing past the end, and one claiming 4 GB
        val past = Writer(200, true).apply { header(0, 8); ifd(8, listOf(e(0x0201, 4, 1, 150), e(0x0202, 4, 1, 1000))) }.b
        assertEquals(emptyList(), MediaInspector.inspect(ByteArraySource(past), "p.nef").previews)
        assertNull(MediaInspector.readJpeg(ByteArraySource(past), EmbeddedJpeg(150, 1000)))
        assertEquals(MediaInfo(), MediaInspector.inspect(ByteArraySource(ByteArray(0)), "empty.jpg"))
        assertNotNull(MediaInspector.inspect(ByteArraySource(nef(true).first.copyOf(500)), "cut.nef"))
    }
}

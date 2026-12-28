package com.githin.nikontransfer.cloud

import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Best parts of videos in the library (`docs/STORAGE.md` › Best parts of videos). */
@OptIn(StorageManagerApi::class)
class ClipMarksTest {
    @TempDir
    lateinit var temp: File

    private val dir by lazy { File(temp, "library").also { File(javaClass.getResource("/lightcraft-library")!!.toURI()).copyRecursively(it) } }

    private fun open(device: String): DriveSync = DriveSync.open(
        Vault.open(File(dir, "acct-a/vault.enc").readBytes(), "correct horse battery"), device, File(temp, device),
        { s -> if (s.provider == "folder") FolderProvider(File(dir, s.id), s.label, File(dir, "plain-${s.id}")) else null },
    ).also { it.pull() }

    private val a = ClipMarks.key("DSC_1.MOV", 77)
    private val b = ClipMarks.key("DSC_2.NEV", 1L shl 40)
    private val phone = "dev-phone000000001"
    private val tablet = "dev-tablet00000001"
    private fun DriveSync.marks(who: String) = ClipMarks.read(this, File(temp, "marks-$who"))

    @Test
    fun `the last word counts on every device`() {
        val p = open(phone)
        assertEquals(emptyMap(), p.marks("p"))
        p.writeClipMarks(mapOf(a to ClipMark(1000, 4000, at = 10), b to ClipMark(at = 0, used = true)))
        p.save()

        val t = open(tablet)
        assertEquals(mapOf(a to ClipMark(1000, 4000, 10), b to ClipMark(used = true)), t.marks("t"))
        // another part, said later on the tablet; the phone's record stays as it is
        t.writeClipMarks(mapOf(a to ClipMark(2000, 6000, at = 20)))
        t.save()
        p.pull()
        assertEquals(ClipMark(2000, 6000, 20), p.marks("p").getValue(a))
        assertEquals(2, p.clipRecords().size)

        // taken away on the phone
        p.writeClipMarks(mapOf(a to ClipMark(at = 30), b to ClipMark(used = true)))
        p.save()
        t.pull()
        assertEquals(mapOf(a to ClipMark(at = 30), b to ClipMark(used = true)), t.marks("t"))
        assertEquals(2, File(temp, "marks-t").list()!!.size, "records that were replaced don't pile up")

        // the same said again sends nothing
        val before = p.manifest.get(DriveSync.clipRecordId(phone))
        p.writeClipMarks(mapOf(b to ClipMark(used = true), a to ClipMark(at = 30)))
        assertEquals(before, p.manifest.get(DriveSync.clipRecordId(phone)))
    }

    @Test
    fun `two devices agree whichever is read first`() {
        val x = mapOf(a to ClipMark(1, 900, 5, used = true))
        val y = mapOf(a to ClipMark(2, 800, 5))
        assertEquals(ClipMarks.merge(listOf(x, y)), ClipMarks.merge(listOf(y, x)))
        assertEquals(ClipMark(2, 800, 5, used = true), ClipMarks.merge(listOf(x, y)).getValue(a))
    }

    @Test
    fun `odd records are left alone`() {
        assertNull(ClipMarks.decode("{}".toByteArray()))
        assertNull(ClipMarks.decode("""{"format":"filmcraft-clips","version":2,"clips":{}}""".toByteArray()))
        assertNull(ClipMarks.decode(byteArrayOf(1, 2, 3)))
        val odd = """{"format":"filmcraft-clips","version":1,"clips":{"a|1":{"from":5,"to":5,"at":3},"b|1":7,"c|1":{"from":-1,"to":5},"d|1":{"used":"x"}}}"""
        assertEquals(mapOf("a|1" to ClipMark(at = 3), "c|1" to ClipMark(), "d|1" to ClipMark()), ClipMarks.decode(odd.toByteArray()))

        val many = (0 until ClipMarks.MOST + 5).associate { ClipMarks.key("DSC_$it.MOV", 1) to ClipMark(0, 1000, at = it.toLong()) }
        val kept = ClipMarks.decode(ClipMarks.encode(many))!!
        assertEquals(ClipMarks.MOST, kept.size)
        assertEquals(null, kept[ClipMarks.key("DSC_4.MOV", 1)])
        assertContentEquals(ClipMarks.encode(kept), ClipMarks.encode(kept.entries.reversed().associate { it.key to it.value }))
    }
}

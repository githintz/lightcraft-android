package com.githin.nikontransfer.cloud

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Culling marks (Pick, Reject, rating, keep) kept with the album folders. */
class CullMarksTest {
    private fun copyOf(f: AlbumFolders) = AlbumFolders.fromJson(f.toJson())

    @Test
    fun `marks survive a round trip`() {
        val f = AlbumFolders()
        f.setFlag(listOf("a", "b"), CullFlag.PICK, 10)
        f.setFlag(listOf("c"), CullFlag.REJECT, 10)
        f.setRating("a", 4, 11)
        f.setKeep(listOf("d"), true, 12)
        val back = copyOf(f)
        assertEquals(CullFlag.PICK, back.cullMark("a")?.flag)
        assertEquals(4, back.cullMark("a")?.rating)
        assertEquals(CullFlag.REJECT, back.cullMark("c")?.flag)
        assertEquals(true, back.cullMark("d")?.keep)
        assertNull(back.cullMark("e"))
    }

    @Test
    fun `the later change to a photo wins and different photos both keep theirs`() {
        val phone = AlbumFolders()
        phone.setFlag(listOf("a"), CullFlag.PICK, 100)
        val tablet = copyOf(phone)
        phone.setFlag(listOf("a"), CullFlag.REJECT, 200)
        tablet.setFlag(listOf("b"), CullFlag.PICK, 150)
        tablet.setFlag(listOf("a"), CullFlag.PICK, 120) // no change: stays as it was
        assertTrue(phone.merge(copyOf(tablet)))
        tablet.merge(copyOf(phone))
        for (f in listOf(phone, tablet)) {
            assertEquals(CullFlag.REJECT, f.cullMark("a")?.flag)
            assertEquals(CullFlag.PICK, f.cullMark("b")?.flag)
        }
    }

    @Test
    fun `a cleared mark stays cleared on the other device`() {
        val phone = AlbumFolders()
        phone.setFlag(listOf("a"), CullFlag.REJECT, 100)
        val tablet = copyOf(phone)
        phone.setFlag(listOf("a"), CullFlag.NONE, 200)
        tablet.merge(copyOf(phone))
        assertNull(tablet.cullMark("a"))
        // the tombstone is kept, so the old copy doesn't bring the Reject back
        phone.merge(AlbumFolders().also { it.setFlag(listOf("a"), CullFlag.REJECT, 150) })
        assertNull(phone.cullMark("a"))
    }

    @Test
    fun `the main edit of a photo is kept beside the marks, and the later choice wins`() {
        val phone = AlbumFolders()
        phone.setMainEdit("a", "file1", "Warm", 100)
        phone.setMainEdit("b", null, null, 100)
        val tablet = copyOf(phone)
        assertEquals(MainEdit("a", "file1", "Warm", 100), tablet.mainEdits()["a"])
        assertEquals(MainEdit("b", null, null, 100), tablet.mainEdits()["b"])
        tablet.setMainEdit("a", "file2", null, 90) // its clock is behind: still later
        assertTrue(phone.merge(copyOf(tablet)))
        assertEquals("file2", phone.mainEdits()["a"]?.file)
        assertEquals(false, phone.merge(copyOf(tablet)))
    }

    @Test
    fun `a change made with a clock behind still counts as later`() {
        val f = AlbumFolders()
        f.setFlag(listOf("a"), CullFlag.PICK, 500)
        f.setFlag(listOf("a"), CullFlag.REJECT, 10)
        assertEquals(CullFlag.REJECT, f.cullMark("a")?.flag)
        assertTrue(f.cullMarks().getValue("a").modified > 500)
    }

    @Test
    fun `keys a newer version wrote are kept when written again`() {
        val f = AlbumFolders()
        f.create("Venice 2025", listOf("alb"), 1)
        val json = Json.parseToJsonElement(f.toJson().toString(Charsets.UTF_8)).jsonObject
        val newer = kotlinx.serialization.json.JsonObject(json + ("faces" to Json.parseToJsonElement("""{"x":1}""")))
        val read = AlbumFolders.fromJson(newer.toString().toByteArray())
        read.setFlag(listOf("p"), CullFlag.PICK, 5)
        val again = Json.parseToJsonElement(read.toJson().toString(Charsets.UTF_8)).jsonObject
        assertEquals("""{"x":1}""", again["faces"].toString())
        // and a copy without them picks them up by merging
        val mine = AlbumFolders()
        mine.merge(read)
        assertEquals("""{"x":1}""", Json.parseToJsonElement(mine.toJson().toString(Charsets.UTF_8)).jsonObject["faces"].toString())
    }

    @Test
    fun `a rating outside 0 to 5 is refused`() {
        val f = AlbumFolders()
        kotlin.test.assertFailsWith<IllegalArgumentException> { f.setRating("a", 6, 1) }
    }
}

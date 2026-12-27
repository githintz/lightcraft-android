package com.githin.nikontransfer.cloud

import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** FilmCraft's projects in the library (`docs/STORAGE.md` › Film projects). */
@OptIn(StorageManagerApi::class)
class FilmProjectsTest {
    @TempDir
    lateinit var temp: File

    private val dir by lazy { File(temp, "library").also { File(javaClass.getResource("/lightcraft-library")!!.toURI()).copyRecursively(it) } }

    private fun open(device: String): DriveSync = DriveSync.open(
        Vault.open(File(dir, "acct-a/vault.enc").readBytes(), "correct horse battery"), device, File(temp, device),
        { s -> if (s.provider == "folder") FolderProvider(File(dir, s.id), s.label, File(dir, "plain-${s.id}")) else null },
    ).also { it.pull() }

    private fun bytes(n: Int, seed: Int) = ByteArray(n) { (it * 31 + seed).toByte() }
    private fun blobs() = dir.walkTopDown().filter { it.isFile && "/blobs/" in it.path }.map { it.name }.toSet()
    private val key = "0123456789abcdef".repeat(2)
    private val phone = "dev-phone000000001"
    private val tablet = "dev-tablet00000001"

    private fun DriveSync.keep(key: String, name: String, data: ByteArray): FilmFile {
        val c = ContentId.of(data)
        storeFilmFile(key, ByteArraySource(data), c)
        return FilmFile(name, data.size.toLong(), c.hex)
    }

    private fun version(state: Int, before: List<Int> = emptyList(), edited: Long = state.toLong(), deleted: Boolean = false, key: String = this.key, doc: FilmFile? = FilmFile("project", 1, "ab".repeat(32)), files: List<FilmFile> = emptyList()) =
        FilmProject(key, id(state), before.map(::id), "New York", 1, edited, 5, 1920, 1080, by = "Phone", doc = doc.takeIf { !deleted }, files = files, deleted = deleted)

    private fun id(n: Int) = "%016x".format(n)

    @Test
    fun `a project made on one device opens on the other, and its old files go`() {
        val p = open(phone)
        val before = blobs()
        val song = p.keep(key, "song.mp3", bytes(9000, 1))
        val doc = p.keep(key, "project", bytes(3000, 2))
        val files = listOf(song, FilmFile("DSC_1.NEV", 77, "cd".repeat(32), "drive.1", "DSC_1.NEV"), FilmFile("me.mp4", 99, on = "0a0b0c0d", onName = "Phone", where = "content://x/1"))
        val first = version(1, doc = doc, files = files).copy(exported = 7, exportedAs = "4K", poster = bytes(400, 5))
        p.writeFilmRecord(first)
        p.save()

        val t = open(tablet)
        val book = FilmBook(File(temp, "book-t")).also { it.read(t) }
        val got = book.current().getValue(key)
        assertEquals(first, got)
        assertEquals(files, got.files)
        assertContentEquals(bytes(400, 5), got.poster)
        val out = File(temp, "song")
        t.download(t.filmFiles(key).getValue(song.content!!).id, out)
        assertContentEquals(bytes(9000, 1), out.readBytes())

        // changed there: a new project file, the song stays
        val doc2 = t.keep(key, "project", bytes(3100, 3))
        val second = version(2, listOf(1), doc = doc2, files = listOf(song))
        t.writeFilmRecord(second)
        val needed = book.needed(second, DriveSync.filmRecordId(key, tablet))
        assertEquals(second.keeps, needed, "the phone's version was the one before it")
        assertEquals(1, t.dropFilmFiles(key, needed))
        t.save()
        p.pull()
        val mine = FilmBook(File(temp, "book-p")).also { it.read(p) }
        assertEquals(id(2), mine.current().getValue(key).state)
        assertEquals(second.keeps, p.filmFiles(key).keys)

        // deleted: nothing of it is left but the note that it is gone
        p.writeFilmRecord(version(3, listOf(2, 1), deleted = true))
        p.dropFilmFiles(key, emptySet())
        p.save()
        t.pull()
        book.read(t)
        assertTrue(book.current().getValue(key).deleted)
        assertTrue(t.dropFilmRecord(key))
        t.save()
        assertEquals(1, (blobs() - before).size, "the deleted one's record")
    }

    @Test
    fun `which version counts, and what a device does`() {
        val a = version(1)
        val phoneB = version(2, listOf(1), edited = 20)
        val tabletC = version(3, listOf(1), edited = 30)
        assertEquals(phoneB, FilmBook.current(listOf(a, phoneB)))
        assertEquals(tabletC, FilmBook.current(listOf(phoneB, a, tabletC)), "made at the same time: the later one")
        assertEquals(phoneB, FilmBook.current(listOf(phoneB, version(4, listOf(1), edited = 40, deleted = true))), "a change counts before a deletion")
        // the newer one counts though its device's clock is slow
        assertEquals(id(5), FilmBook.current(listOf(tabletC, version(5, listOf(3, 1), edited = 2)))!!.state)

        fun step(base: Int?, before: List<Int> = emptyList(), changed: Boolean, current: FilmProject?) = FilmBook.step(base?.let(::id), before.map(::id), changed, current)
        assertEquals(FilmStep.SEND, step(null, changed = true, current = null))
        assertEquals(FilmStep.NOTHING, step(1, changed = false, current = a))
        assertEquals(FilmStep.SEND, step(1, changed = true, current = a))
        assertEquals(FilmStep.TAKE, step(1, changed = false, current = phoneB))
        assertEquals(FilmStep.TAKE_AND_KEEP_MINE, step(1, changed = true, current = phoneB))
        assertEquals(FilmStep.TAKE_AND_KEEP_MINE, step(2, listOf(1), changed = false, current = tabletC), "the other one won")
        assertEquals(FilmStep.SEND, step(2, listOf(1), changed = false, current = a), "it got lost on the way")
        val gone = version(6, listOf(1), deleted = true)
        assertEquals(FilmStep.REMOVE, step(1, changed = false, current = gone))
        assertEquals(FilmStep.SEND, step(1, changed = true, current = gone))
    }

    @Test
    fun `records show nowhere, damaged ones decide nothing, and a file has to be there first`() {
        val p = open(phone)
        assertFailsWith<IllegalArgumentException> { p.writeFilmRecord(version(1)) }
        assertFailsWith<IllegalArgumentException> { p.storeFilmFile("../x", ByteArraySource(bytes(1, 1)), ContentId.of(bytes(1, 1))) }
        val doc = p.keep(key, "project", bytes(500, 1))
        p.writeFilmRecord(version(1, doc = doc))
        p.save()
        val record = DriveSync.filmRecordId(key, phone)
        assertEquals(key, DriveSync.filmKeyOf(record))
        assertNull(DriveSync.filmKeyOf(p.filmFiles(key).values.single().id))
        assertEquals(listOf(record), p.filmRecords().map { it.id }, "the files aren't records")
        val ids = p.filmFiles(key).values.map { it.id } + record
        assertTrue(MediaLibrary.build(p.manifest, DriveMeta()).items.none { it.id in ids })
        assertTrue(ids.none { DriveSync.isPassing(it) || it in p.trashed() })

        val good = version(1, doc = doc).encode().decodeToString()
        assertNull(FilmProject.decode("hello".encodeToByteArray()))
        assertNull(FilmProject.decode(good.replace("\"version\":1", "\"version\":2").encodeToByteArray()))
        val bad = version(1, files = listOf(FilmFile("ok.mp4", 1, "ab".repeat(32)), FilmFile("../../x", 1, "ab".repeat(32)), FilmFile("a/b", 1), FilmFile("..", 1)))
        assertEquals(listOf("ok.mp4"), FilmProject.decode(bad.encode())!!.files.map { it.name }, "only names inside the project's folder")

        // a record that can't be read: its project is left alone
        val e = p.manifest.get(record)!!
        for ((account, _) in e.replicas) File(dir, "$account/blobs").walkTopDown().filter { it.isFile && it.name.startsWith(e.content!!.hex.take(8)) }.forEach { it.writeBytes(bytes(40, 1)) }
        val book = FilmBook(File(temp, "book")).also { it.read(p) }
        assertTrue(key in book.unread || book.current()[key]?.state == id(1))
    }

    @Test
    fun `a film made of a clip in an Edited folder stays in that folder`() {
        val p = open(phone)
        val clip = p.upload(PhotoFile("a.mp4", ByteArraySource(bytes(900, 1)), java.time.LocalDate.of(2026, 12, 24)), UploadOptions(folder = "Photos"))
        val first = assertIs<UploadResult.Stored>(p.uploadEdited(clip.entryId, PhotoFile("New York.mp4", ByteArraySource(bytes(800, 2)), null), UploadOptions()))
        val second = assertIs<UploadResult.Stored>(p.uploadEdited(first.entryId, PhotoFile("Shorter.mp4", ByteArraySource(bytes(700, 3)), null), UploadOptions()))
        assertEquals(first.path.dropLast(1), second.path.dropLast(1))
    }
}

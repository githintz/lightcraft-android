package com.githin.nikontransfer.cloud

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** New folder, rename, move, star, trash, restore and delete forever, as LightCraft's drive commands (crates/engine/src/cmd/drive.rs). */
class DriveOrganiseTest {
    @TempDir
    lateinit var temp: File

    private val trips = "drive.00000000000000aa" // LightCraft's "Trips" folder
    private val notes = "drive.00000000000000ab" // Trips/notes.txt ("hello")
    private var clock = 1_000L

    private fun library(): File = File(temp, "library").also { dest ->
        File(javaClass.getResource("/lightcraft-library")!!.toURI()).copyRecursively(dest)
    }

    private fun open(dir: File, device: String, local: Boolean = true): DriveSync {
        val vault = Vault.open(File(dir, "acct-a/vault.enc").readBytes(), "correct horse battery")
        return DriveSync.open(
            vault, device, if (local) File(temp, "phone-$device") else null,
            { s -> if (s.provider == "folder") FolderProvider(File(dir, s.id), s.label) else null },
            now = { clock },
        ).also { it.pull() }
    }

    private fun upload(sync: DriveSync, name: String, text: String, parent: String?) =
        sync.uploadTo(PhotoFile(name, ByteArraySource(text.toByteArray()), null), parent, Availability.STANDARD, 1).entryId

    @Test
    fun `new folders, renames and moves follow the drive's rules`() {
        val dir = library()
        val sync = open(dir, "dev-shutterkeeporg001")
        val top = sync.mkdir(null, "Trips")
        assertEquals(listOf("Trips (1)"), sync.manifest.path(top), "the top already has a Trips")
        assertTrue(top.matches(Regex("drive\\.[0-9a-f]{16}")))
        assertEquals(1_000L, sync.meta.items.getValue(top).added)
        val atTop = sync.mkdir("root", " Phone / stuff ")
        assertEquals(listOf("Phone - stuff"), sync.manifest.path(atTop))
        assertThrows<CloudException.InvalidName> { sync.mkdir(null, "  ") }
        assertThrows<CloudException.Denied> { sync.mkdir("lib.originals", "x") }
        assertThrows<CloudException.NotFound> { sync.mkdir("drive.ffffffffffffffff", "x") }

        clock = 2_000
        assertEquals("Notes.txt", sync.rename(notes, "Notes.txt"), "a change of case is its own name")
        val a = upload(sync, "a.txt", "a", trips)
        assertEquals("NOTES (1).TXT", sync.rename(a, "NOTES.TXT"), "taken, ignoring case")
        assertEquals("Notes.txt", sync.manifest.get(notes)!!.name)
        assertEquals(2_000L, sync.meta.items.getValue(notes).modified)
        assertThrows<CloudException.Denied> { sync.rename("original.1", "x.NEF") }

        // moved into a folder that has the name: renamed there
        val other = upload(sync, "Notes.txt", "another", null)
        assertEquals(1, sync.move(listOf(other), trips))
        assertEquals(listOf("Trips", "Notes (2).txt"), sync.manifest.path(other), "Notes.txt and NOTES (1).TXT are there")
        assertEquals(0, sync.move(listOf(other), trips), "already there")
        // a folder can't go into itself, or into one inside it
        val sub = sync.mkdir(trips, "Inside")
        assertThrows<CloudException.Denied> { sync.move(listOf(trips), sub) }
        assertThrows<CloudException.Denied> { sync.move(listOf(trips), trips) }
        assertEquals(1, sync.move(listOf(sub), null))
        assertNull(sync.manifest.effectiveParent(sub))
        assertTrue(sync.unsaved)

        // saved: another device sees it all
        sync.save()
        assertFalse(sync.unsaved)
        val fresh = open(dir, "dev-shutterkeeporg002", local = false)
        assertEquals(listOf("Trips", "Notes.txt"), fresh.manifest.path(notes))
        assertEquals(listOf("Inside"), fresh.manifest.path(sub))
        assertEquals(listOf("Trips (1)"), fresh.manifest.path(top))
        assertEquals(2_000L, fresh.meta.items.getValue(notes).modified)
    }

    @Test
    fun `photos go to the day folder found by its date, a labelled one too`() {
        val dir = library()
        val sync = open(dir, "dev-shutterkeeporg003")
        val o = UploadOptions(folder = "Photos")
        fun send(name: String, day: LocalDate) = sync.upload(PhotoFile(name, ByteArraySource(name.toByteArray()), day), o).path.dropLast(1).joinToString("/")

        // the first photo of a day makes its folder
        assertEquals("Photos/2025/2025-06-12", send("a.jpg", LocalDate.of(2025, 6, 12)))
        val year = sync.manifest.effectiveParent(sync.folderFor(o, LocalDate.of(2025, 6, 12)))!!
        // a day the archive labelled: its only labelled folder takes it
        sync.mkdir(year, "2025-06-13 Venice")
        assertEquals("Photos/2025/2025-06-13 Venice", send("b.jpg", LocalDate.of(2025, 6, 13)))
        // a day split into two events: a plain folder, not a guess
        sync.mkdir(year, "2025-06-14 Morning")
        sync.mkdir(year, "2025-06-14 Evening walk")
        assertEquals("Photos/2025/2025-06-14", send("c.jpg", LocalDate.of(2025, 6, 14)))
        // the plain folder, once there, wins over a label
        sync.mkdir(year, "2025-06-12 Arrival")
        assertEquals("Photos/2025/2025-06-12", send("d.jpg", LocalDate.of(2025, 6, 12)))
        // a day folder this made and the user labelled later keeps getting that day
        val made = sync.folderFor(o, LocalDate.of(2025, 6, 15))
        sync.rename(made, "2025-06-15 Lido")
        assertEquals("Photos/2025/2025-06-15 Lido", send("e.jpg", LocalDate.of(2025, 6, 15)))
        // a name that only starts like the date isn't that day's
        sync.mkdir(year, "2025-06-160")
        assertEquals("Photos/2025/2025-06-16", send("f.jpg", LocalDate.of(2025, 6, 16)))
    }

    @Test
    fun `which day folder takes a day's photos`() {
        val d = LocalDate.of(2025, 6, 13)
        assertEquals("2025-06-13", DriveSync.dayFolderName(d, emptyList()))
        assertEquals("2025-06-13 Venice", DriveSync.dayFolderName(d, listOf("2025-06-12", "2025-06-13 Venice")))
        assertEquals("2025-06-13", DriveSync.dayFolderName(d, listOf("2025-06-13", "2025-06-13 Venice")))
        assertEquals("2025-06-13", DriveSync.dayFolderName(d, listOf("2025-06-13 A", "2025-06-13 B")))
        assertEquals("2025-06-13", DriveSync.dayFolderName(d, listOf("2025-06-13 ", "2025-06-130")))
    }

    @Test
    fun `stars, trash and restore`() {
        val dir = library()
        val sync = open(dir, "dev-shutterkeeporg003")
        val before = sync.meta.items[notes]
        sync.star(listOf(notes), true)
        assertTrue(sync.meta.items.getValue(notes).starred)
        assertEquals(maxOf(before?.modified ?: 0, 1), sync.meta.items.getValue(notes).modified, "starring doesn't change the modified time (as LightCraft)")

        clock = 5_000
        assertEquals(1, sync.trash(listOf(notes)))
        assertTrue(sync.manifest.get(notes)!!.trashed)
        assertEquals(5_000L, sync.meta.items.getValue(notes).trashedAt)
        // a new notes.txt takes the name meanwhile
        val newer = upload(sync, "notes.txt", "newer", trips)
        assertEquals("notes.txt", sync.manifest.get(newer)!!.name)
        assertEquals(1, sync.restore(listOf(notes)))
        assertEquals(listOf("Trips", "notes (1).txt"), sync.manifest.path(notes))
        assertNull(sync.meta.items.getValue(notes).trashedAt)
        assertEquals(0, sync.restore(listOf(notes)), "not in the trash")

        // its folder in the trash: restored to the top
        sync.trash(listOf(notes))
        sync.trash(listOf(trips))
        assertThrows<CloudException.Denied> { sync.mkdir(trips, "x") }
        sync.restore(listOf(notes))
        assertNull(sync.manifest.effectiveParent(notes))
        assertFalse(sync.manifest.get(notes)!!.trashed)
        assertThrows<CloudException.Denied> { sync.trash(listOf("catalog.db")) }
    }

    @Test
    fun `deleted forever with everything inside, stored copies gone after the save`() {
        val dir = library()
        val sync = open(dir, "dev-shutterkeeporg004")
        val folder = sync.mkdir(null, "Old")
        val inner = sync.mkdir(folder, "Older")
        val a = upload(sync, "a.txt", "only here", inner)
        val shared = upload(sync, "b.txt", "hello", folder) // the same bytes as Trips/notes.txt
        sync.save()
        val blobA = sync.manifest.get(a)!!.replicas.values.single()
        assertTrue(File(dir, "acct-a/$blobA").isFile)

        sync.trash(listOf(folder))
        assertEquals(4, sync.emptyTrash(), "the folder, the one inside, and both files")
        listOf(folder, inner, a, shared).forEach { assertNull(sync.manifest.get(it)) }
        assertNull(sync.meta.items[a])
        assertTrue(File(dir, "acct-a/$blobA").isFile, "kept until a manifest without it is saved")
        assertTrue(sync.unsaved)

        // the phone closed before saving: the deletion is still pending afterwards
        val again = open(dir, "dev-shutterkeeporg004")
        assertTrue(again.unsaved)
        again.save()
        assertFalse(again.unsaved)
        assertFalse(File(dir, "acct-a/$blobA").exists(), "its stored copy is deleted")
        val notesBlob = again.manifest.get(notes)!!.replicas.values.single()
        assertTrue(File(dir, "acct-a/$notesBlob").isFile, "the same content is still used by notes.txt")
        val fresh = open(dir, "dev-shutterkeeporg005", local = false)
        assertNull(fresh.manifest.get(a))
        assertEquals("hello", String(fresh.fleet.restore(fresh.manifest.get(notes)!!)))
        assertThrows<CloudException.Denied> { sync.deleteForever(listOf("library.info")) }
    }

    @Test
    fun `organising goes on while a file is being uploaded`() {
        val dir = library()
        val sync = open(dir, "dev-shutterkeeporg006")
        val bytes = ByteArray(6_000_000) { (it % 13).toByte() }
        var renamedDuring: String? = null
        var reads = 0L
        val source = object : ByteSource {
            override val size = bytes.size.toLong()
            override fun read(position: Long, dst: ByteArray, off: Int, len: Int) {
                System.arraycopy(bytes, position.toInt(), dst, off, len)
                reads += len
                if (reads > size && renamedDuring == null) {
                    // being sent now: another thread renames, makes a folder and stars
                    val t = Thread {
                        renamedDuring = sync.rename(trips, "Holidays")
                        sync.mkdir(trips, "From the phone")
                        sync.star(listOf(notes), true)
                    }
                    t.start()
                    t.join(10_000)
                    assertFalse(t.isAlive, "organising waited for the upload")
                }
            }
        }
        val r = sync.uploadTo(PhotoFile("film.mov", source, null), trips, Availability.STANDARD, 1)
        assertEquals("Holidays", renamedDuring)
        assertEquals(listOf("Holidays", "film.mov"), sync.manifest.path(r.entryId))
        assertNotNull(sync.manifest.children(trips).firstOrNull { it.name == "From the phone" })
        sync.save()
        val fresh = open(dir, "dev-shutterkeeporg007", local = false)
        assertEquals(listOf("Holidays", "film.mov"), fresh.manifest.path(r.entryId))
        assertTrue(fresh.meta.items.getValue(notes).starred)
    }

    @Test
    fun `a folder deleted for good while a file is sent into it takes the file's stored copy too`() {
        val dir = library()
        val sync = open(dir, "dev-shutterkeeporg008")
        val folder = sync.mkdir(null, "Going")
        val bytes = ByteArray(5_000_000) { (it % 7).toByte() }
        var reads = 0L
        var deleted = 0
        val source = object : ByteSource {
            override val size = bytes.size.toLong()
            override fun read(position: Long, dst: ByteArray, off: Int, len: Int) {
                System.arraycopy(bytes, position.toInt(), dst, off, len)
                reads += len
                if (reads > size && deleted == 0) {
                    val t = Thread { deleted = sync.deleteForever(listOf(folder)) }
                    t.start()
                    t.join(10_000)
                }
            }
        }
        assertThrows<CloudException.NotFound> { sync.uploadTo(PhotoFile("big.bin", source, null), folder, Availability.STANDARD, 1) }
        assertEquals(2, deleted, "the folder and the file being sent")
        sync.save()
        val blob = File(dir, "acct-a/" + ObjectName.blob(ContentId.of(ByteArraySource(bytes))).value)
        assertFalse(blob.exists(), "no stored copy left behind")
        assertNull(sync.manifest.entries().firstOrNull { it.name == "big.bin" })
    }
}

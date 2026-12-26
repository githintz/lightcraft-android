package com.githin.nikontransfer.cloud

import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The pixels of objects removed from photos, kept beside the edit records (`docs/STORAGE.md` › Removed objects). */
@OptIn(StorageManagerApi::class)
class KeptPixelsTest {
    @TempDir
    lateinit var temp: File

    private val dir by lazy { File(temp, "library").also { File(javaClass.getResource("/lightcraft-library")!!.toURI()).copyRecursively(it) } }

    private fun open(device: String): DriveSync = DriveSync.open(
        Vault.open(File(dir, "acct-a/vault.enc").readBytes(), "correct horse battery"), device, File(temp, device),
        { s -> if (s.provider == "folder") FolderProvider(File(dir, s.id), s.label, File(dir, "plain-${s.id}")) else null },
    ).also { it.pull() }

    private fun pixels(seed: Int) = ByteArray(20_000) { (it * 31 + seed).toByte() }
    private fun blobs() = dir.walkTopDown().filter { it.isFile && "/blobs/" in it.path }.map { it.name }.toSet()
    private val a = "0123456789abcdef0123456789abcdef"
    private val b = "f".repeat(32)

    @Test
    fun `pixels kept on one device reach the other, and go when they are dropped`() {
        val phone = open("dev-phone000000001")
        val before = blobs()
        phone.storeKeptPixels("drive.1", a, pixels(1))
        phone.storeKeptPixels("drive.1", b, pixels(2))
        phone.storeKeptPixels("drive.2", a, pixels(1))
        phone.save()

        val tablet = open("dev-tablet00000001")
        assertEquals(setOf(a, b), tablet.keptPixels("drive.1").keys)
        assertContentEquals(pixels(1), tablet.readKeptPixels("drive.1", a))
        assertContentEquals(pixels(2), tablet.readKeptPixels("drive.1", b))
        assertNull(tablet.readKeptPixels("drive.3", a))
        // there already: nothing is stored or saved again
        val stored = blobs()
        tablet.storeKeptPixels("drive.1", a, pixels(1))
        assertEquals(stored, blobs())

        assertEquals(1, tablet.dropKeptPixels("drive.1", setOf(b)))
        tablet.save()
        phone.pull()
        assertEquals(setOf(a), phone.keptPixels("drive.1").keys)
        assertEquals(setOf(a), phone.keptPixels("drive.2").keys, "another photo's stay")
        phone.dropKeptPixels("drive.1", setOf(a))
        phone.dropKeptPixels("drive.2", setOf(a))
        phone.save()
        assertEquals(before, blobs(), "nothing is left on the accounts")
        // undone and done again: they can come back
        phone.storeKeptPixels("drive.1", a, pixels(1))
        phone.save()
        assertContentEquals(pixels(1), open("dev-tablet00000002").readKeptPixels("drive.1", a))
    }

    @Test
    fun `they show nowhere, are kept as safely as the edit, and only real names are taken`() {
        val s = open("dev-phone000000002")
        s.storeKeptPixels("drive.1", a, pixels(3))
        val id = DriveSync.keptPixelsPrefix("drive.1") + a
        val record = DriveSync.editRecordId("drive.1", "dev-phone000000002").also { s.writeEditRecord(it, pixels(4)) }
        assertEquals(s.manifest.get(record)!!.replicas.keys, s.manifest.get(id)!!.replicas.keys, "as many copies as the edit has")
        assertTrue(MediaLibrary.build(s.manifest, DriveMeta()).items.none { it.id == id })
        assertTrue(id !in s.trashed())
        assertTrue(id !in s.editRecords().map { it.id } && !DriveSync.isPassing(id))
        assertFailsWith<IllegalArgumentException> { s.storeKeptPixels("drive.1", "../x", pixels(1)) }
    }
}

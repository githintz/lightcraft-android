package com.githin.nikontransfer.cloud

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Photos the owner's server developed for a client album, on their way to the phone (`docs/STORAGE.md` › Client albums). */
@OptIn(StorageManagerApi::class)
class DevelopedTest {
    @TempDir
    lateinit var temp: File

    private val dir by lazy { File(temp, "library").also { File(javaClass.getResource("/lightcraft-library")!!.toURI()).copyRecursively(it) } }

    private fun open(device: String): DriveSync = DriveSync.open(
        Vault.open(File(dir, "acct-a/vault.enc").readBytes(), "correct horse battery"), device, File(temp, device),
        { s -> if (s.provider == "folder") FolderProvider(File(dir, s.id), s.label, File(dir, "plain-${s.id}")) else null },
    ).also { it.pull() }

    private fun jpeg(seed: Int) = ByteArray(9000) { (it * 31 + seed).toByte() }
    private fun blobs() = dir.walkTopDown().filter { it.isFile && "/blobs/" in it.path }.map { it.name }.toSet()
    private val photo = ClientPhoto("drive.1", 100, "drive.1", preset = "look")

    @Test
    fun `a developed photo reaches the phone, and its file is gone once it was fetched`() {
        val server = open("dev-server00000001")
        val before = blobs()
        server.storeDeveloped("album", photo, ByteArraySource(jpeg(1)))
        server.storeNotDeveloped("album", photo.copy(id = "drive.2"), "It can't be read")
        server.save()

        val phone = open("dev-phone000000001")
        val e = assertNotNull(phone.developed("album", photo))
        assertNull(phone.developedError(e))
        val to = File(temp, "got.jpg").also { phone.download(e.id, it) }
        assertContentEquals(jpeg(1), to.readBytes())
        assertEquals("It can't be read", phone.developedError(phone.developed("album", photo.copy(id = "drive.2"))!!))
        // asked for again, with another look, or for another client: not this one
        assertNull(phone.developed("album", photo.copy(at = 101)))
        assertNull(phone.developed("album", photo.copy(preset = "other")))
        assertNull(phone.developed("album2", photo))

        assertEquals(1, phone.dropDeveloped(phone.allDeveloped() - DriveSync.developedId("album", photo)))
        phone.save()
        assertNotNull(phone.developed("album", photo), "still waited for")
        assertEquals(1, phone.dropDeveloped(phone.allDeveloped()))
        assertEquals(emptySet(), phone.allDeveloped())
        phone.save()
        assertEquals(before, blobs(), "nothing is left on the accounts")
        server.pull()
        assertNull(server.developed("album", photo))
        // and it can be made once more
        server.storeDeveloped("album", photo, ByteArraySource(jpeg(1)))
        server.save()
        phone.pull()
        val again = File(temp, "again.jpg").also { phone.download(phone.developed("album", photo)!!.id, it) }
        assertContentEquals(jpeg(1), again.readBytes())
    }

    @Test
    fun `it has one copy, which is never backed up or moved, and shows nowhere`() {
        val s = open("dev-server00000002")
        val (b, a) = s.fleet.accounts.map { it.id }.let { it[0] to it[1] }
        s.storeDeveloped("album", photo, ByteArraySource(jpeg(2)))
        val id = DriveSync.developedId("album", photo)
        val on = s.manifest.get(id)!!.replicas.keys
        assertEquals(1, on.size)
        s.setAccountSettings(a, s.accountSettings().getValue(a).copy(acceptsUploads = true))
        val other = (setOf(a, b) - on).single()
        s.setPlacementRules(s.placementRules().withRule(other, AccountRule(role = AccountRole.BACKUP)))
        s.backUp(Long.MAX_VALUE)
        assertEquals(on, s.manifest.get(id)!!.replicas.keys)
        assertTrue(s.fleet.planMoves(Long.MAX_VALUE).none { it.id == id })
        assertTrue(MediaLibrary.build(s.manifest, DriveMeta()).items.none { it.id == id })
        assertTrue(id !in s.trashed())
    }

    @Test
    fun `the client album records are read once, until one changes`() {
        val phone = open("dev-phone000000002")
        val a = ClientAlbum("k", 1, ClientSettings("Shoot"), photos = mapOf(photo.id to photo))
        phone.writeClientRecord(a)
        phone.save()
        val server = open("dev-server00000003")
        val records = ClientRecords(server)
        assertEquals(a, records.albums().getValue("k"))
        // (its files gone: what was read is kept)
        val id = DriveSync.clientRecordId("k", "dev-phone000000002")
        for ((account, key) in server.manifest.get(id)!!.replicas) server.fleet.account(account)!!.provider.delete(RemoteRef(key))
        assertEquals(a, records.albums().getValue("k"))
        phone.writeClientRecord(a.copy(photos = emptyMap()))
        phone.save()
        server.pull()
        assertTrue(records.albums().getValue("k").photos.isEmpty())
    }
}

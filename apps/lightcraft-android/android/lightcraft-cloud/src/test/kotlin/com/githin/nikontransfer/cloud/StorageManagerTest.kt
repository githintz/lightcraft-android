package com.githin.nikontransfer.cloud

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The manager's side of the library (Shutterkeep): the vault's accounts kept against other apps'
 * older copies, each account's settings saved for every device, and an account emptied (its
 * copies moved to the others) and then the library deleted from it.
 */
class StorageManagerTest {
    @TempDir
    lateinit var temp: File

    private val pass = "correct horse battery"
    private val mb = 1L shl 20

    private fun library(): File = File(temp, "library").also { dest ->
        File(javaClass.getResource("/lightcraft-library")!!.toURI()).copyRecursively(dest)
    }

    private fun vault(dir: File) = Vault.open(File(dir, "acct-a/vault.enc").readBytes(), pass)

    private fun open(dir: File, device: String, local: File? = null): DriveSync = DriveSync.open(
        vault(dir), device, local, { s -> if (s.provider == "folder") FolderProvider(File(dir, s.id), s.label) else null },
    ).also { it.pull() }

    private fun secret(id: String, label: String = id, token: String = "t") =
        AccountSecret(id, "folder", label, JsonObject(mapOf("token" to JsonPrimitive(token))))

    @Test
    fun `the removed accounts are sealed with the vault, and LightCraft's own vault still opens without them`() {
        val v = Vault(Key(ByteArray(32) { 7 }), listOf(secret("a")), removed = listOf("b", "c"))
        val back = Vault.open(v.seal(pass, VaultParams.TEST), pass)
        assertEquals(listOf("b", "c"), back.removed)
        assertTrue(back.sameAs(v))
        assertEquals(emptyList(), Vault.open(Vault(v.dataKey, v.accounts).seal(pass, VaultParams.TEST), pass).removed)
    }

    @Test
    fun `an older copy of the vault doesn't bring back a removed account nor drop a new one`() {
        val key = Key(ByteArray(32) { 3 })
        // the phone added "phone" and removed "old"; LightCraft's copy still has "old", renewed "a"'s sign-in and added "desk"
        val mine = Vault(key, listOf(secret("a", "Main"), secret("phone")), removed = listOf("old"))
        val theirs = Vault(key, listOf(secret("a", "a", token = "renewed"), secret("old"), secret("desk")))
        val merged = mine.mergedWith(theirs)
        assertEquals(listOf("a", "phone", "desk"), merged.accounts.map { it.id })
        assertEquals("Main", merged.accounts[0].label, "the manager's label")
        assertEquals("renewed", merged.accounts[0].config["token"]!!.jsonPrimitive.content, "the other's credentials")
        assertEquals(listOf("old"), merged.removed)
        assertFalse(merged.sameAs(theirs))
        assertTrue(merged.sameAs(merged.mergedWith(theirs)), "merging again changes nothing")
        // a vault that removed one the phone still has
        assertEquals(listOf("a", "desk"), merged.mergedWith(Vault(key, listOf(secret("a")), removed = listOf("phone"))).accounts.map { it.id })
        assertThrows<CloudException.Denied> { mine.mergedWith(Vault(Key(ByteArray(32) { 4 }), emptyList())) }

        val added = mine.withAccount(secret("old"))
        assertEquals(emptyList(), added.removed, "added back on purpose")
        assertEquals(listOf("phone"), mine.withoutAccount("a").accounts.map { it.id })
        assertEquals(listOf("old", "a"), mine.withoutAccount("a").removed)
    }

    @Test
    fun `account settings change only the accounts, keeping LightCraft's other settings`() {
        val lc = """{"device":"dev-desk","accounts":{"a":{"cap":null,"speed":"standard","priority":0.5,"acceptsUploads":true}},"originalCopies":2,"smartPreviews":false,"clientIds":{"gdrive":"x.apps.googleusercontent.com"}}"""
        val out = CloudSettingsEntry.withAccounts(lc.toByteArray(), mapOf("b" to AccountSettings(cap = 5 * mb, speed = SpeedClass.SLOW, priority = 0.9, acceptsUploads = false), "a" to null))
        val o = Json.parseToJsonElement(out.decodeToString()).jsonObject
        assertEquals("dev-desk", o["device"]!!.jsonPrimitive.content)
        assertEquals("2", o["originalCopies"]!!.jsonPrimitive.content)
        assertEquals("x.apps.googleusercontent.com", o["clientIds"]!!.jsonObject["gdrive"]!!.jsonPrimitive.content)
        assertEquals(mapOf("b" to AccountSettings(5 * mb, SpeedClass.SLOW, 0.9, false)), CloudSettingsEntry.accounts(out))
        assertEquals(mapOf("a" to AccountSettings()), CloudSettingsEntry.accounts(CloudSettingsEntry.withAccounts(null, mapOf("a" to AccountSettings()))))
        assertThrows<CloudException.Corrupt> { CloudSettingsEntry.withAccounts("nope".toByteArray(), emptyMap()) }
    }

    @Test
    fun `settings set on the phone are used at once, kept over a restart, and saved for every device`() {
        val dir = library()
        val local = File(temp, "phone")
        val phone = open(dir, "dev-shutterkeepmgr01", local)
        phone.setAccountSettings("acct-b", AccountSettings(cap = 50 * mb, priority = 0.8))
        phone.setAccountSettings("acct-a", AccountSettings(cap = 50 * mb, acceptsUploads = false))
        assertEquals(50 * mb, phone.accountSettings()["acct-b"]!!.cap)
        assertThrows<CloudException.NotFound> { phone.setAccountSettings("acct-x", AccountSettings()) }
        assertThrows<CloudException.InvalidName> { phone.setAccountSettings("acct-a", AccountSettings(priority = 2.0)) }
        // a new file goes where it may: not to the paused account
        val id = phone.uploadTo(PhotoFile("a.txt", ByteArraySource("abc".toByteArray()), null), null, Availability.STANDARD, 1).entryId
        assertEquals(setOf("acct-b"), phone.manifest.get(id)!!.replicas.keys)

        // the app was closed before saving: the changes are still there
        val again = open(dir, "dev-shutterkeepmgr01", local)
        assertFalse(again.accountSettings()["acct-a"]!!.acceptsUploads)
        assertTrue(again.unsaved)
        again.save()

        val other = open(dir, "dev-otherdevice0001")
        assertEquals(AccountSettings(cap = 50 * mb, priority = 0.8), other.accountSettings()["acct-b"])
        assertFalse(other.accountSettings()["acct-a"]!!.acceptsUploads)
        // a later change on the other device is read back here
        other.setAccountSettings("acct-a", AccountSettings(cap = 50 * mb))
        other.save()
        again.pull()
        assertTrue(again.accountSettings()["acct-a"]!!.acceptsUploads)
    }

    @Test
    fun `an emptied account's files are on the others, read back the same, and the library is then deleted from it`() {
        val dir = library()
        val phone = open(dir, "dev-shutterkeepmgr02", File(temp, "phone"))
        phone.setAccountSettings("acct-a", AccountSettings(cap = 50 * mb))
        phone.setAccountSettings("acct-b", AccountSettings(cap = 50 * mb, acceptsUploads = false))
        val big = ByteArray(5 * mb.toInt() + 123) { (it * 7).toByte() }
        val bigId = phone.uploadTo(PhotoFile("big.bin", ByteArraySource(big), null), null, Availability.STANDARD, 1).entryId
        phone.setAccountSettings("acct-b", AccountSettings(cap = 50 * mb))
        phone.save()
        val before = phone.copiesOn("acct-a").associate { it.id to it.content }
        assertTrue(before.size > 3 && bigId in before, "$before")
        val readBefore = before.keys.associateWith { phone.fleet.restore(phone.manifest.get(it)!!).toList() }

        val seen = ArrayList<String>()
        var saves = 0
        val r = phone.drain("acct-a", onProgress = { _, _, name, _, _ -> if (seen.lastOrNull() != name) seen += name }, afterEach = { saves++ })
        assertEquals(0, r.left, "$r")
        assertEquals(emptyList(), r.failed)
        assertEquals(before.size, r.moved + r.dropped)
        assertEquals(before.size, saves)
        assertFalse(phone.accountSettings()["acct-a"]!!.acceptsUploads, "it takes no new files")
        assertTrue(File(dir, "acct-a/blobs").walk().any { it.isFile }, "deleted only after the save")
        phone.save()
        assertFalse(File(dir, "acct-a/blobs").walk().any { it.isFile }, "its copies are deleted once saved")

        // another device finds everything on acct-b, unchanged
        val other = open(dir, "dev-otherdevice0002")
        for ((id, content) in before) {
            val e = other.manifest.get(id)!!
            assertEquals(setOf("acct-b"), e.replicas.keys, id)
            if (id == DriveMeta.ID || id == CloudSettingsEntry.ID) continue // saved again since
            assertEquals(content, e.content)
            assertEquals(readBefore[id], other.fleet.restore(e).toList(), id)
        }
        assertFalse(other.accountSettings()["acct-a"]!!.acceptsUploads)

        assertTrue(phone.wipe("acct-a") > 0)
        assertFalse(File(dir, "acct-a/vault.enc").exists())
        assertFalse(File(dir, "acct-a/manifest").walk().any { it.isFile })
        assertTrue(File(dir, "acct-b/vault.enc").exists())
    }

    @Test
    fun `a damaged copy isn't moved, keeps its place, and the library isn't deleted from that account`() {
        val dir = library()
        val phone = open(dir, "dev-shutterkeepmgr03")
        phone.setAccountSettings("acct-a", AccountSettings(cap = 50 * mb))
        phone.setAccountSettings("acct-b", AccountSettings(cap = 50 * mb, acceptsUploads = false))
        val id = phone.uploadTo(PhotoFile("photo.jpg", ByteArraySource(ByteArray(300_000) { it.toByte() }), null), null, Availability.STANDARD, 1).entryId
        phone.setAccountSettings("acct-b", AccountSettings(cap = 50 * mb))
        val blob = File(dir, "acct-a/" + ObjectName.blob(phone.manifest.get(id)!!.content!!).value)
        val bytes = blob.readBytes()
        bytes[bytes.size - 100] = (bytes[bytes.size - 100].toInt() xor 1).toByte()
        blob.writeBytes(bytes)

        val r = phone.drain("acct-a")
        assertEquals(listOf("photo.jpg"), r.failed.map { it.first })
        assertEquals(1, r.left)
        assertEquals(setOf("acct-a"), phone.manifest.get(id)!!.replicas.keys)
        assertFalse(File(dir, "acct-b/" + ObjectName.blob(phone.manifest.get(id)!!.content!!).value).exists(), "no half copy left")
        assertThrows<CloudException.Denied> { phone.wipe("acct-a") }
        phone.save()
        assertContentEquals(bytes, blob.readBytes())
    }
}

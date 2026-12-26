package com.githin.nikontransfer.cloud

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Which versions of the apps may open and change a library (`requires` in the vault). */
class LibraryLevelTest {
    @TempDir
    lateinit var temp: File

    private val pass = "correct horse battery"
    private val newer = LibraryLevel.SUPPORTED + 1

    private fun library(): File = File(temp, "library").also { dest ->
        File(javaClass.getResource("/lightcraft-library")!!.toURI()).copyRecursively(dest)
    }

    private fun providers(dir: File): (AccountSecret) -> Provider? = { s -> if (s.provider == "folder") FolderProvider(File(dir, s.id), s.label) else null }

    private fun account(id: String) = AccountSecret(id, "folder", "Account $id", buildJsonObject { put("token", JsonPrimitive("secret-$id")) })

    /** The sealed JSON of [v], as Vault.open reads it. */
    private fun json(v: Vault) = Json.parseToJsonElement(v.body().toString()).jsonObject

    @Test
    fun `a library at level 1 writes nothing new, and levels survive sealing and merging`() {
        val key = Key(ByteArray(32) { 3 })
        val base = Vault(key, listOf(account("a")))
        assertNull(json(base)["requires"], "vaults as LightCraft and older apps wrote them stay the same")
        assertEquals(Requires(), Vault.open(base.seal(pass, VaultParams.TEST), pass).requires)
        assertTrue(base.writable)

        val raised = base.requiring(Requires(write = newer))
        assertEquals(Requires(1, newer), Vault.open(raised.seal(pass, VaultParams.TEST), pass).requires)
        assertEquals(Requires(1, newer), raised.requiring(Requires()).requires, "levels are never lowered")
        assertFalse(raised.sameAs(base))
        // an older copy without levels (LightCraft's) doesn't lower them, whichever way it is merged
        val older = Vault(key, listOf(account("a"), account("b")))
        assertEquals(Requires(1, newer), raised.mergedWith(older).requires)
        assertEquals(Requires(1, newer), older.mergedWith(raised).requires)
        assertEquals(Requires(1, newer), VaultCopies.merge(raised, older).requires)
        // kept through the manager's changes and in a linked app's copy
        val link = Links.create("app", 0)
        val changed = raised.withAccount(account("c")).withoutAccount("a").withLink(link)
        assertEquals(Requires(1, newer), changed.requires)
        assertEquals(Requires(1, newer), Links.open(Links.seal(changed, link.id, link.key), link.id, link.key).requires)
        assertEquals(Requires(1, newer), changed.withoutLink(link.id).withoutLinks().requires)
        // a level that can't be read is a newer version's
        assertEquals(Requires(Requires.UNKNOWN, 1), Requires.fromJson(buildJsonObject { put("read", JsonPrimitive("x")); put("write", JsonPrimitive(-4)) }))
    }

    @Test
    fun `a library a newer app may only read can't be opened here`() {
        val v = Vault(Key(ByteArray(32) { 4 }), listOf(account("a"))).requiring(Requires(read = newer, write = newer))
        val e = assertFailsWith<CloudException.NeedsUpdate> { Vault.open(v.seal(pass, VaultParams.TEST), pass) }
        assertTrue("newer version" in e.message!!)
        val link = Links.create("app", 0)
        assertFailsWith<CloudException.NeedsUpdate> { Links.open(Links.seal(v, link.id, link.key), link.id, link.key) }
    }

    @Test
    fun `a library a newer app raised the write level of is shown but not changed`() {
        val dir = library()
        val vault = Vault.open(File(dir, "acct-a/vault.enc").readBytes(), pass).requiring(Requires(write = newer))
        val sync = DriveSync.open(vault, "dev-oldapp000000001", File(temp, "phone"), providers(dir))
        sync.pull()
        assertFalse(sync.writable)
        assertTrue(sync.manifest.entries().any(), "the library is read")
        val someFile = sync.manifest.entries().first { it.content != null }
        assertTrue(sync.fleet.restore(someFile).isNotEmpty(), "and its files")
        val before = dir.walkTopDown().filter { it.isFile }.associate { it.path to it.readBytes().toList() }

        val f = PhotoFile("new.txt", ByteArraySource("new".toByteArray()), null)
        val refused: List<Pair<String, () -> Unit>> = listOf(
            "upload" to { sync.upload(f, UploadOptions()) },
            "uploadTo" to { sync.uploadTo(f, null, Availability.STANDARD, 1) },
            "mkdir" to { sync.mkdir(null, "Folder") },
            "rename" to { sync.rename(someFile.id, "x") },
            "move" to { sync.move(listOf(someFile.id), null) },
            "star" to { sync.star(listOf(someFile.id), true) },
            "trash" to { sync.trash(listOf(someFile.id)) },
            "restore" to { sync.restore(listOf(someFile.id)) },
            "deleteForever" to { sync.deleteForever(listOf(someFile.id)) },
            "emptyTrash" to { sync.emptyTrash() },
            "setAccountSettings" to { sync.setAccountSettings("acct-a", sync.fleet.account("acct-a")!!.settings) },
            "forgetAccountSettings" to { sync.forgetAccountSettings("acct-a") },
            "wipe" to { sync.wipe("acct-a") },
            "drain" to { sync.drain("acct-a") },
            "sealAll" to { Links.sealAll(vault.withLink(Links.create("x", 0))) },
        )
        for ((what, call) in refused) assertFailsWith<CloudException.NeedsUpdate>(what) { call() }
        sync.save() // nothing was changed, so nothing is written
        val after = dir.walkTopDown().filter { it.isFile }.associate { it.path to it.readBytes().toList() }
        assertEquals(before, after, "the accounts are untouched")
    }

    @Test
    fun `a linked app stops when the manager raised the level beyond it`() {
        val dirs = listOf("a", "b").associateWith { File(temp, it).also(File::mkdirs) }
        val providers = dirs.mapValues { (_, d) -> FolderProvider(d) }
        val accounts = providers.map { (id, p) -> Account(id, p) }
        val link = Links.create("Shutterlink", 0)
        var manager = Vault(Key(ByteArray(32) { 6 }), listOf(account("a"), account("b"))).withLink(link)
        fun publish() {
            val files = Links.sealAll(manager)
            for (p in providers.values) Links.publish(p, files)
        }
        publish()
        val mine = Links.read(providers.getValue("a"), link.id)!!

        // a newer manager that this app may still read, not write: the app takes it and can't write
        manager = manager.requiring(Requires(write = newer))
        // sealed once, the same bytes on every account (as Links.sealAll does; it refuses here, the manager being newer)
        Links.seal(manager, link.id, link.key).let { bytes -> for (p in providers.values) p.put(Links.objectName(link.id), ByteArraySource(bytes)) }
        val r = assertIs<LinkedLibrary.Refresh.Newer>(LinkedLibrary.refresh(accounts, link.id, link.key, mine))
        assertFalse(r.vault.writable)

        // one it can't read at all: it stops instead of carrying on with its own copy
        manager = manager.requiring(Requires(read = newer, write = newer))
        // sealed once, the same bytes on every account (as Links.sealAll does; it refuses here, the manager being newer)
        Links.seal(manager, link.id, link.key).let { bytes -> for (p in providers.values) p.put(Links.objectName(link.id), ByteArraySource(bytes)) }
        assertFailsWith<CloudException.NeedsUpdate> { LinkedLibrary.refresh(accounts, link.id, link.key, mine) }
        // as a passphrase app reading the vault copies does
        val sealed = manager.seal(pass, VaultParams.TEST)
        val current = Vault(manager.dataKey, manager.accounts)
        assertFailsWith<CloudException.NeedsUpdate> { VaultCopies.choose(listOf(sealed, sealed), current.seal(pass, VaultParams.TEST), current, pass) }
    }

    @Test
    fun `link files and codes from a newer Shutterkeep say to update`() {
        val link = Links.create("app", 0)
        val v = Vault(Key(ByteArray(32) { 7 }), listOf(account("a")))
        val file = Links.seal(v, link.id, link.key).also { it[4] = 2 }
        assertFailsWith<CloudException.NeedsUpdate> { Links.open(file, link.id, link.key) }
        val code = LinkCode.of(link, account("a")).encode()
        assertFailsWith<CloudException.NeedsUpdate> { LinkCode.parse(code.replace("shutterkeep-link:1:", "shutterkeep-link:3:")) }
        assertEquals(link.id, LinkCode.parse(code).linkId)
    }
}

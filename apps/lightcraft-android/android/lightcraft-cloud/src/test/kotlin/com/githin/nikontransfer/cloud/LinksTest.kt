package com.githin.nikontransfer.cloud

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LinksTest {
    @TempDir
    lateinit var temp: File

    private val pass = "a long passphrase"
    private val key = Key(ByteArray(32) { 5 })

    private fun account(id: String) = AccountSecret(id, "folder", "Account $id", buildJsonObject { put("token", JsonPrimitive("secret-$id")) })

    @Test
    fun `links are kept in the vault and through merges`() {
        val link = Links.create("Shutterlink on the Pixel", 1_700_000_000_000)
        assertTrue(Links.ID.matches(link.id))
        val v = Vault(key, listOf(account("a"))).withLink(link)
        val back = Vault.open(v.seal(pass, VaultParams.TEST), pass)
        assertEquals(listOf(link), back.links)
        assertTrue(back.sameAs(v))
        // an older copy without links (LightCraft's) doesn't lose them
        val lightcraft = Vault(key, listOf(account("a"), account("b")))
        assertEquals(listOf(link), v.mergedWith(lightcraft).links)
        assertEquals(listOf(link), VaultCopies.merge(lightcraft, v).links)
        assertEquals(listOf(link), v.withAccount(account("c")).withoutAccount("a").links)
        // unlinked: gone, and an older copy that still has it doesn't bring it back
        val unlinked = v.withoutLink(link.id)
        assertEquals(emptyList(), unlinked.links)
        assertEquals(listOf(link.id), unlinked.removed)
        assertEquals(emptyList(), unlinked.mergedWith(v).links)
        assertEquals("LinkSecret(id=${link.id}, label=Shutterlink on the Pixel, …)", link.toString())
    }

    @Test
    fun `a link file holds the vault without the links, for that link's key only`() {
        val link = Links.create("phone", 0)
        val other = Links.create("other", 0)
        val v = Vault(key, listOf(account("a"), account("b")), listOf("gone")).withLink(link).withLink(other)
        val file = Links.seal(v, link.id, link.key)
        val opened = Links.open(file, link.id, link.key)
        assertEquals(key, opened.dataKey)
        assertEquals(listOf("a", "b"), opened.accounts.map { it.id })
        assertEquals(listOf("gone"), opened.removed)
        assertEquals(emptyList(), opened.links, "a linked app doesn't get the other links' keys")
        assertFailsWith<CloudException.Denied> { Links.open(file, link.id, other.key) }
        assertFailsWith<CloudException.Denied> { Links.open(file, other.id, link.key) }
        assertFailsWith<CloudException.Corrupt> { Links.open("nope".toByteArray(), link.id, link.key) }
        val damaged = file.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
        assertFailsWith<CloudException.Denied> { Links.open(damaged, link.id, link.key) }
        assertFailsWith<CloudException.InvalidName> { Links.objectName("../vault") }
    }

    @Test
    fun `a link code goes through text and back`() {
        val link = Links.create("phone", 0)
        val code = LinkCode.of(link, account("a"))
        val text = code.encode()
        assertTrue(text.startsWith("shutterkeep-link:1:"))
        val back = LinkCode.parse("  " + text.chunked(40).joinToString("\n") + " ")
        assertEquals(code, back)
        assertEquals("secret-a", (back.account.config["token"] as JsonPrimitive).content)
        assertFalse(code.toString().contains(link.key.toHex()))
        for (bad in listOf("", "hello", "shutterkeep-link:1:", "shutterkeep-link:1:!!!", "shutterkeep-link:1:" + "e30")) {
            assertFailsWith<CloudException.InvalidName>(bad) { LinkCode.parse(bad) }
        }
    }

    @Test
    fun `an app joins with a code and follows the manager's changes until it is unlinked`() {
        val dirs = listOf("a", "b", "c").associateWith { File(temp, it).also(File::mkdirs) }
        val providers = dirs.mapValues { (_, d) -> FolderProvider(d) }
        fun open(s: AccountSecret): Provider? = providers[s.id]
        fun accountsOf(v: Vault) = v.accounts.mapNotNull { s -> open(s)?.let { Account(s.id, it) } }
        // the manager: a library on a and b, linked to an app
        val link = Links.create("Shutterlink", 0)
        var manager = Vault(key, listOf(account("a"), account("b"))).withLink(link)
        fun publish() {
            val sealed = manager.seal(pass, VaultParams.TEST)
            val files = Links.sealAll(manager)
            for (a in accountsOf(manager)) {
                a.provider.put(ObjectName.VAULT, ByteArraySource(sealed))
                Links.publish(a.provider, files)
            }
        }
        publish()
        assertNotNull(Links.read(providers.getValue("a"), link.id))

        // the app keeps its link file and its code (which names account a)
        val code = LinkCode.parse(LinkCode.of(link, account("a")).encode())
        var mine = Links.read(providers.getValue("a"), link.id)!!
        val joined = code.open(mine)
        assertEquals(listOf("a", "b"), joined.accounts.map { it.id })
        assertIs<LinkedLibrary.Refresh.Same>(LinkedLibrary.refresh(accountsOf(joined), code, mine))

        // the manager adds c and removes nothing: the app picks it up
        manager = manager.withAccount(account("c"))
        publish()
        val newer = assertIs<LinkedLibrary.Refresh.Newer>(LinkedLibrary.refresh(accountsOf(joined), code, mine))
        assertEquals(listOf("a", "b", "c"), newer.vault.accounts.map { it.id })
        mine = newer.bytes
        assertIs<LinkedLibrary.Refresh.Same>(LinkedLibrary.refresh(accountsOf(newer.vault), code, mine))

        // another link made later: its file is there, this one's is unchanged in content
        val second = Links.create("LightCraft", 0)
        manager = manager.withLink(second)
        publish()
        assertNotNull(Links.read(providers.getValue("c"), second.id))

        // unlinked: its file goes from every account, and the app learns it
        manager = manager.withoutLink(link.id)
        publish()
        for (p in providers.values) assertNull(Links.read(p, link.id))
        assertNotNull(Links.read(providers.getValue("b"), second.id))
        assertIs<LinkedLibrary.Refresh.Unlinked>(LinkedLibrary.refresh(accountsOf(newer.vault), code, mine))
        // no account could be read: not taken for unlinked
        assertIs<LinkedLibrary.Refresh.Same>(LinkedLibrary.refresh(emptyList(), code, mine))
    }

    @Test
    fun `a link kept from before opens with the key shown then until Shutterkeep switched it over`() {
        val shown = Links.create("phone", 0)
        val own = Key(ByteArray(32) { 9 })
        val v = Vault(key, listOf(account("a")))
        val kept = LinkCode.parse(LinkCode(shown.id, own, account("a"), previous = shown.key).encode())
        assertEquals(shown.key, kept.previous)
        assertEquals(key, kept.open(Links.seal(v, shown.id, shown.key)).dataKey)
        assertEquals(key, kept.open(Links.seal(v, shown.id, own)).dataKey)
        assertFailsWith<CloudException.Denied> { kept.open(Links.seal(v, shown.id, Key(ByteArray(32) { 1 }))) }
    }

    /** Folder accounts, and the manager's vault on them. */
    private inner class Library(vararg ids: String) {
        val providers = ids.associateWith { FolderProvider(File(temp, it).also(File::mkdirs)) }
        var vault = Vault(key, ids.map(::account))
        val accounts get() = vault.accounts.map { Account(it.id, providers.getValue(it.id)) }

        fun publish(on: Collection<String> = providers.keys) {
            val files = Links.sealAll(vault)
            for (id in on) Links.publish(providers.getValue(id), files)
        }

        fun names(id: String) = providers.getValue(id).list("links/").map { it.name.value }
    }

    @Test
    fun `of two copies the one changed last is taken, however many accounts hold the other`() {
        val lib = Library("a", "b", "c")
        val link = Links.create("phone", 0)
        lib.vault = lib.vault.withLink(link)
        lib.publish()
        val code = LinkCode.of(link, account("a"))
        val first = Links.read(lib.providers.getValue("a"), link.id)!!
        // one account alone took the change (the others couldn't be reached)
        lib.vault = lib.vault.requiring(Requires(1, 1)).withAccount(account("c").copy(label = "Renamed"))
        lib.publish(on = listOf("b"))
        val newer = assertIs<LinkedLibrary.Refresh.Newer>(LinkedLibrary.refresh(lib.accounts, code, first))
        assertEquals("Renamed", newer.vault.accounts.single { it.id == "c" }.label)
        // from then on the older copies, still the most, don't bring the old state back
        assertIs<LinkedLibrary.Refresh.Same>(LinkedLibrary.refresh(lib.accounts, code, newer.bytes))
        // nor does another library's file under the same name
        val other = Vault(Key(ByteArray(32) { 7 }), listOf(account("a")), rev = 99)
        for (p in lib.providers.values) p.put(Links.objectName(link.id), ByteArraySource(Links.seal(other, link.id, link.key)))
        assertIs<LinkedLibrary.Refresh.Same>(LinkedLibrary.refresh(lib.accounts, code, newer.bytes))
    }

    @Test
    fun `an unlinked app stops though one account couldn't be reached`() {
        val lib = Library("a", "b")
        val link = Links.create("tablet", 0)
        val stays = Links.create("phone", 0)
        lib.vault = lib.vault.withLink(link).withLink(stays)
        lib.publish()
        val code = LinkCode.of(link, account("a"))
        val mine = Links.read(lib.providers.getValue("a"), link.id)!!
        lib.vault = lib.vault.withoutLink(link.id)
        lib.publish(on = listOf("a")) // b is out of reach: it still holds the file
        assertIs<LinkedLibrary.Refresh.Same>(LinkedLibrary.refresh(lib.accounts, code, mine))
        val end = Links.end(link.id, link.key)
        Links.close(lib.providers.getValue("a"), link.id, end)
        assertIs<LinkedLibrary.Refresh.Unlinked>(LinkedLibrary.refresh(lib.accounts, code, mine))
        // it counts for that app alone, and only Shutterkeep can make one
        val other = LinkCode.of(stays, account("a"))
        assertIs<LinkedLibrary.Refresh.Same>(LinkedLibrary.refresh(lib.accounts, other, Links.read(lib.providers.getValue("a"), stays.id)!!))
        lib.providers.getValue("a").put(Links.endName(stays.id), ByteArraySource(Links.end(stays.id, link.key)))
        assertIs<LinkedLibrary.Refresh.Same>(LinkedLibrary.refresh(lib.accounts, other, Links.read(lib.providers.getValue("a"), stays.id)!!))
        lib.publish(on = listOf("a"))
        assertTrue(Links.endName(link.id).value in lib.names("a"), "a change of the library leaves it")
        // b is back: its file goes, then the note, which nobody needs any more
        for (p in lib.providers.values) Links.close(p, link.id, null)
        assertTrue(lib.names("a").none { link.id in it } && lib.names("b").none { link.id in it })
        assertIs<LinkedLibrary.Refresh.Unlinked>(LinkedLibrary.refresh(lib.accounts, code, mine))
    }

    @Test
    fun `an older copy of the vault doesn't bring back old sign-ins`() {
        fun signedIn(token: String) = AccountSecret("g", "gdrive", "Drive", buildJsonObject { put("refresh_token", JsonPrimitive(token)) })
        fun token(v: Vault) = (v.accounts.single { it.id == "g" }.config["refresh_token"] as JsonPrimitive).content
        val old = Vault(key, emptyList()).withAccount(signedIn("old"))
        val now = old.withAccount(signedIn("new"))
        assertEquals(listOf(1L, 2L), listOf(old.rev, now.rev))
        assertEquals("new", token(now.mergedWith(old)))
        assertTrue(now.mergedWith(old).sameAs(now))
        assertEquals("new", token(old.mergedWith(now)))
        // a copy that doesn't say (LightCraft's, which renews sign-ins too) counts as before
        val theirs = Vault(key, listOf(signedIn("renewed")))
        assertEquals("renewed", token(now.mergedWith(theirs)))
        assertEquals(2, now.mergedWith(theirs).rev)
        // most accounts holding the old one doesn't make it the one to use
        val sealed = old.seal(pass, VaultParams.TEST)
        assertNull(VaultCopies.choose(listOf(sealed, sealed), now.seal(pass, VaultParams.TEST), now, pass))
        assertEquals(now.rev, Vault.open(now.seal(pass, VaultParams.TEST), pass).rev)
        assertEquals(now.rev, now.withoutLinks().rev)
    }
}

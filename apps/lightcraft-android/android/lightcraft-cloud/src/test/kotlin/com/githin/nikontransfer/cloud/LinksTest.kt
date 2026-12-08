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

        // the app joins with the code (which names account a)
        val code = LinkCode.parse(LinkCode.of(link, account("a")).encode())
        val (joined, bytes) = LinkedLibrary.join(code, ::open)
        assertEquals(listOf("a", "b"), joined.accounts.map { it.id })
        var mine = bytes
        assertIs<LinkedLibrary.Refresh.Same>(LinkedLibrary.refresh(accountsOf(joined), link.id, link.key, mine))

        // the manager adds c and removes nothing: the app picks it up
        manager = manager.withAccount(account("c"))
        publish()
        val newer = assertIs<LinkedLibrary.Refresh.Newer>(LinkedLibrary.refresh(accountsOf(joined), link.id, link.key, mine))
        assertEquals(listOf("a", "b", "c"), newer.vault.accounts.map { it.id })
        mine = newer.bytes
        assertIs<LinkedLibrary.Refresh.Same>(LinkedLibrary.refresh(accountsOf(newer.vault), link.id, link.key, mine))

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
        assertIs<LinkedLibrary.Refresh.Unlinked>(LinkedLibrary.refresh(accountsOf(newer.vault), link.id, link.key, mine))
        assertFailsWith<CloudException.NotFound> { LinkedLibrary.join(code, ::open) }
        // no account could be read: not taken for unlinked
        assertIs<LinkedLibrary.Refresh.Same>(LinkedLibrary.refresh(emptyList(), link.id, link.key, mine))
    }
}

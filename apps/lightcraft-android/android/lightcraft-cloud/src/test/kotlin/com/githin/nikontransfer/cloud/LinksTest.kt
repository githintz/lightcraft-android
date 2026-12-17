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
        assertFailsWith<CloudException.NotFound> { LinkedLibrary.join(code, ::open) }
        // no account could be read: not taken for unlinked
        assertIs<LinkedLibrary.Refresh.Same>(LinkedLibrary.refresh(emptyList(), code, mine))
    }

    @Test
    fun `a version 2 code is claimed once, then opens nothing`() {
        val dirs = listOf("a", "b").associateWith { File(temp, it).also(File::mkdirs) }
        val providers = dirs.mapValues { (_, d) -> FolderProvider(d) }
        fun open(s: AccountSecret): Provider? = providers[s.id]
        fun accountsOf(v: Vault) = v.accounts.mapNotNull { s -> open(s)?.let { Account(s.id, it) } }
        val link = Links.create("Link an app", 0)
        var manager = Vault(key, listOf(account("a"), account("b"))).withLink(link)
        fun publish() {
            val files = Links.sealAll(manager)
            for (a in accountsOf(manager)) Links.publish(a.provider, files)
        }
        publish()

        // the code Shutterkeep shows: the link's key, and a claim key only it holds
        val claimKey = LinkClaims.newKeyPair()
        val shown = LinkCode(link.id, link.key, account("a"), claim = claimKey.public)
        val text = shown.encode()
        assertTrue(text.startsWith("shutterkeep-link:2:"))
        assertEquals(shown, LinkCode.parse(text))

        // the phone joins: it keeps its own key, with the code's key as the previous one, and claims the link
        val joined = LinkedLibrary.join(LinkCode.parse(text), ::open, "Shutterlink on the Pixel")
        assertEquals(key, joined.vault.dataKey)
        val kept = LinkCode.parse(joined.code.encode())
        assertEquals(link.key, kept.previous)
        assertFalse(kept.key == link.key)
        assertNull(kept.claim)
        assertEquals(key, kept.open(joined.bytes).dataKey, "the link file as it was, through the previous key")

        // Shutterkeep reads the one claim and seals the link file with the phone's key from then on
        val claims = LinkClaims.read(providers.getValue("a"), link.id)
        assertEquals(1, claims.size)
        val claim = LinkClaims.open(claims.single(), link.id, claimKey)
        assertEquals("Shutterlink on the Pixel", claim.label)
        assertFailsWith<CloudException.Denied> { LinkClaims.open(claims.single(), link.id, LinkClaims.newKeyPair()) }
        // the claim key as kept while the link wasn't finished (Shutterkeep closed meanwhile) reads it too
        val kept2 = LinkClaims.KeyPair.restore(claimKey.privateEncoded(), claimKey.public)
        assertEquals("Shutterlink on the Pixel", LinkClaims.open(claims.single(), link.id, kept2).label)
        assertFailsWith<CloudException.Corrupt> { LinkClaims.KeyPair.restore(ByteArray(10), claimKey.public) }
        manager = manager.withLink(LinkSecret(link.id, claim.label, claim.key, 0))
        publish()
        assertTrue(LinkClaims.read(providers.getValue("a"), link.id).isEmpty(), "the claim is removed with the next publish")

        // the phone follows; the code it scanned opens nothing now
        val newer = assertIs<LinkedLibrary.Refresh.Newer>(LinkedLibrary.refresh(accountsOf(joined.vault), kept, joined.bytes))
        assertIs<LinkedLibrary.Refresh.Same>(LinkedLibrary.refresh(accountsOf(newer.vault), kept, newer.bytes))
        assertFailsWith<CloudException.Denied> { LinkedLibrary.join(LinkCode.parse(text), ::open) }
    }

    @Test
    fun `a code made for a device carries a short-lived token, not the account's sign-in`() {
        val google = AccountSecret("g", "gdrive", "you@gmail.com", buildJsonObject {
            put("client_id", JsonPrimitive("client.apps.googleusercontent.com"))
            put("client_secret", JsonPrimitive("the-secret"))
            put("refresh_token", JsonPrimitive("the-refresh-token"))
        })
        val code = LinkCode.issue(Links.create("x", 0), google, "the-access-token", LinkClaims.newKeyPair())
        val text = code.encode()
        assertFalse(text.decodeBody().contains("the-refresh-token"))
        assertFalse(text.decodeBody().contains("the-secret"))
        val cfg = GoogleDriveConfig.fromJson(LinkCode.parse(text).account.config)
        assertEquals("the-access-token", cfg.accessToken)
        assertEquals("", cfg.refreshToken)
        GoogleDriveProvider(cfg, "you@gmail.com") // usable as it is
    }

    private fun String.decodeBody() = String(java.util.Base64.getUrlDecoder().decode(substringAfter("shutterkeep-link:2:")))
}

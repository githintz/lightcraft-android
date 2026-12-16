package com.githin.nikontransfer.cloud

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VaultCopiesTest {
    @TempDir
    lateinit var temp: File

    private val pass = "a long passphrase"
    private val key = Key(ByteArray(32) { 3 })

    private fun account(id: String, token: String = "rt-$id", label: String = id) = AccountSecret(id, "gdrive", label, buildJsonObject {
        put("client_id", JsonPrimitive("123-abc.apps.googleusercontent.com"))
        put("refresh_token", JsonPrimitive(token))
    })

    private fun seal(v: Vault) = v.seal(pass, VaultParams.TEST)

    @Test
    fun `the removed list survives sealing and merging`() {
        val v = Vault(key, listOf(account("a"), account("b"))).withoutAccount("b").withAccount(account("c"))
        assertEquals(listOf("a", "c"), v.accounts.map { it.id })
        assertEquals(listOf("b"), v.removed)
        val back = Vault.open(seal(v), pass)
        assertTrue(back.sameAs(v))
        // an older copy that still lists b doesn't bring it back
        val merged = back.mergedWith(Vault(key, listOf(account("a"), account("b"))))
        assertEquals(listOf("a", "c"), merged.accounts.map { it.id })
        assertEquals(listOf("b"), merged.removed)
        // a vault without the field (LightCraft's) opens with none removed
        assertEquals(emptyList(), Vault.open(seal(Vault(key, listOf(account("a")))), pass).removed)
    }

    @Test
    fun `the copy most accounts hold is taken`() {
        val mineVault = Vault(key, listOf(account("a"), account("b")))
        val mine = seal(mineVault)
        val manager = Vault(key, listOf(account("a"), account("b"), account("c")))
        val theirs = seal(manager)

        // more accounts hold the manager's copy than the phone's: taken as it is
        val c = assertNotNull(VaultCopies.choose(listOf(theirs, theirs, mine), mine, mineVault, pass))
        assertTrue(c.asIs)
        assertTrue(c.vault.sameAs(manager))
        assertEquals(theirs.toList(), c.from.toList())

        // as many hold the phone's: kept
        assertNull(VaultCopies.choose(listOf(theirs, mine), mine, mineVault, pass))
        // two other copies, held by as many: no telling which is newer
        val other = seal(Vault(key, listOf(account("a"))))
        assertNull(VaultCopies.choose(listOf(theirs, other), mine, mineVault, pass))
        // the phone's is the one held
        assertNull(VaultCopies.choose(listOf(mine, mine), mine, mineVault, pass))
        assertNull(VaultCopies.choose(emptyList(), mine, mineVault, pass))
        // already merged with that copy
        assertNull(VaultCopies.choose(listOf(theirs), mine, mineVault, pass, seen = theirs))
        // another passphrase, or another library: kept
        assertNull(VaultCopies.choose(listOf(manager.seal("another passphrase", VaultParams.TEST)), mine, mineVault, pass))
        assertNull(VaultCopies.choose(listOf(seal(Vault(Key(ByteArray(32) { 9 }), listOf(account("a"))))), mine, mineVault, pass))
        // not a vault at all
        assertNull(VaultCopies.choose(listOf("hello".toByteArray()), mine, mineVault, pass))
    }

    @Test
    fun `an older copy from LightCraft is merged with the phone's`() {
        // the phone has the manager's vault: d added, b removed
        val phone = Vault(key, listOf(account("a"), account("c", label = "Work"), account("d")), listOf("b"))
        val mine = seal(phone)
        // LightCraft then wrote its older copy everywhere: b still in, d unknown, c's sign-in renewed
        val lightcraft = seal(Vault(key, listOf(account("a"), account("b"), account("c", "rt-renewed", label = "c"))))
        val c = assertNotNull(VaultCopies.choose(listOf(lightcraft, lightcraft), mine, phone, pass))
        assertFalse(c.asIs, "sealed again")
        assertEquals(listOf("a", "c", "d"), c.vault.accounts.map { it.id })
        assertEquals(listOf("b"), c.vault.removed)
        val renewed = c.vault.accounts.first { it.id == "c" }
        assertEquals("rt-renewed", renewed.config["refresh_token"]!!.jsonPrimitive.content)
        assertEquals("c", renewed.label, "the accounts' copy is taken for an account both list")
    }

    @Test
    fun `the vault is read from an account`() {
        val p = FolderProvider(File(temp, "acct").also(File::mkdirs))
        assertNull(VaultCopies.read(p))
        val sealed = seal(Vault(key, listOf(account("a"))))
        p.put(ObjectName.VAULT, ByteArraySource(sealed))
        assertEquals(sealed.toList(), VaultCopies.read(p)!!.toList())
        assertEquals(VaultParams.TEST, VaultCopies.paramsOf(sealed))
        assertEquals(VaultParams.DEFAULT, VaultCopies.paramsOf("junk".toByteArray()))
    }
}

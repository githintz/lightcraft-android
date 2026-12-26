package com.githin.nikontransfer.cloud

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Shutterkeep's placement rules: backup accounts, largest files, split by share or in order; saved and read back. */
class PlacementRulesTest {
    @TempDir
    lateinit var temp: File

    private val mb = 1L shl 20

    private fun account(id: String, kind: String, settings: AccountSettings): Account {
        val folder = FolderProvider(File(temp, id).apply { mkdirs() }, id)
        return Account(id, object : Provider by folder {
            override val info get() = ProviderInfo(kind, id, null)
        }, settings)
    }

    private fun fleet(vararg accounts: Account) = Fleet(accounts.toList(), Key(ByteArray(32) { it.toByte() }), "dev-placementrules1", Manifest())

    private fun store(fleet: Fleet, i: Int, size: Long = mb, copies: Int = 1): List<String> {
        val data = ByteArray(size.toInt()) { (it * 31 + i).toByte() }
        val content = ContentId.of(ByteArraySource(data))
        return fleet.storeFile(Entry.file("drive.%016x".format(i), "file$i.bin", null, content, data.size.toLong()), copies, ByteArraySource(data), content)
    }

    private val room = AccountSettings(cap = 200 * mb)

    @Test
    fun `split by share, 90 percent here and 10 percent there`() {
        val f = fleet(account("google", "gdrive", room), account("opendrive", "webdav", room))
        f.rules = PlacementRules(SplitMode.SHARE, mapOf("google" to AccountRule(share = 0.9), "opendrive" to AccountRule(share = 0.1)))
        val on = (0 until 50).map { store(f, it).single() }
        val counts = on.groupingBy { it }.eachCount()
        assertEquals(45, counts["google"], "$counts")
        assertEquals(5, counts["opendrive"], "$counts")
    }

    @Test
    fun `fill in order, the first until its limit, then the next`() {
        val f = fleet(account("a", "gdrive", AccountSettings(cap = 5 * mb)), account("b", "gdrive", room))
        f.rules = PlacementRules(SplitMode.ORDER, mapOf("a" to AccountRule(order = 1), "b" to AccountRule(order = 2)))
        val on = (0 until 8).map { store(f, it).single() }
        assertEquals(listOf("a", "a", "a", "a"), on.take(4), "$on")
        assertTrue(on.drop(4).all { it == "b" }, "$on")
    }

    @Test
    fun `a backup account never takes a first copy, and is read last`() {
        val f = fleet(account("main", "gdrive", room), account("backup", "webdav", AccountSettings(cap = 1000 * mb)))
        f.rules = PlacementRules(accounts = mapOf("backup" to AccountRule(role = AccountRole.BACKUP)))
        repeat(5) { assertEquals(listOf("main"), store(f, it)) }
        // with two copies asked for, the second can't go to the backup either: one copy
        assertEquals(listOf("main"), store(f, 10, copies = 2))
        val takers = f.placementAccounts(emptyList(), backups = true).filter { it.acceptsUploads }.map { it.id }
        assertEquals(listOf("backup"), takers, "the background backup's placement")
        val e = Entry.file("x", "x", null, ContentId.of(ByteArray(1)), 1).copy(replicas = mapOf("backup" to "k1", "main" to "k2"))
        assertEquals(listOf("main", "backup"), f.readOrder(e).map { it.first })
    }

    @Test
    fun `a rule's largest file keeps big files off an account`() {
        val f = fleet(account("small", "webdav", room), account("big", "gdrive", AccountSettings(cap = 10 * mb)))
        f.rules = PlacementRules(SplitMode.ORDER, mapOf("small" to AccountRule(order = 1, maxFileSize = 2 * mb), "big" to AccountRule(order = 2)))
        assertEquals(listOf("small"), store(f, 1, size = mb))
        assertEquals(listOf("big"), store(f, 2, size = 3 * mb))
    }

    @Test
    fun `rules round trip as JSON, keeping what this version doesn't know`() {
        val json = """{"version":2,"mode":"share","future":{"x":1},"accounts":{"a":{"role":"backup","share":0.25,"order":2,"maxFileSize":100000000,"later":true},"b":{"role":"weird"}}}"""
        val r = PlacementRules.fromJson(json.toByteArray())
        assertEquals(SplitMode.SHARE, r.mode)
        assertEquals(AccountRule(AccountRole.BACKUP, 0.25, 2, 100_000_000, more = kotlinx.serialization.json.JsonObject(mapOf("later" to kotlinx.serialization.json.JsonPrimitive(true)))), r.rule("a"))
        assertEquals(AccountRole.MAIN, r.rule("b").role, "an unknown role is a main account")
        val again = PlacementRules.fromJson(r.toJson())
        assertEquals(r, again)
        assertTrue("\"future\"" in String(again.toJson()))
        assertThrows<CloudException.Corrupt> { PlacementRules.fromJson("not json".toByteArray()) }
    }

    @Test
    fun `rules are saved to the library, read by another device, and kept on the phone until saved`() {
        val fixture = File(javaClass.getResource("/lightcraft-library")!!.toURI())
        val dir = File(temp, "library").also { fixture.copyRecursively(it) }
        val vault = Vault.open(File(dir, "acct-a/vault.enc").readBytes(), "correct horse battery")
        val providers = { s: AccountSecret -> if (s.provider == "folder") FolderProvider(File(dir, s.id), s.label) else null }
        val phone = File(temp, "phone")
        val a = DriveSync.open(vault, "dev-rulestestphone1", phone, providers).also { it.pull() }
        val id = a.fleet.accounts.first().id
        val rules = PlacementRules(SplitMode.ORDER, mapOf(id to AccountRule(order = 1, maxFileSize = 5 * mb)))
        a.setPlacementRules(rules)
        // the app closed before saving: the change is still there when it opens again
        val reopened = DriveSync.open(vault, "dev-rulestestphone1", phone, providers).also { it.pull() }
        assertEquals(rules, reopened.placementRules())
        reopened.save()
        val other = DriveSync.open(vault, "dev-rulestestother1", File(temp, "other"), providers).also { it.pull() }
        assertEquals(rules, other.placementRules())
        assertEquals(5 * mb, other.fleet.placementAccounts(emptyList()).first { it.id == id }.maxFileSize)
    }
}

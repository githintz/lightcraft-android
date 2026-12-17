package com.githin.nikontransfer.cloud

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The balance score, rebalancing towards the split rules, and backup copies on backup accounts. */
@OptIn(StorageManagerApi::class)
class BalanceTest {
    @TempDir
    lateinit var temp: File

    private val mb = 1L shl 20

    private fun acc(id: String, cap: Long, takes: Boolean = true) =
        PlacementAccount(id, "folder", cap, cap, SpeedClass.STANDARD, 1.0, 0.5, takes, null)

    @Test
    fun `targets by share stay within each limit, and what one can't hold goes to the others`() {
        val rules = PlacementRules(SplitMode.SHARE, mapOf("a" to AccountRule(share = 0.9), "b" to AccountRule(share = 0.1)))
        val stored = mapOf("a" to 100L, "b" to 0L)
        assertEquals(mapOf("a" to 90L, "b" to 10L), Balance.targets(rules, listOf(acc("a", 1000), acc("b", 1000)), stored))
        // a can hold only 50: the rest goes to b
        assertEquals(mapOf("a" to 50L, "b" to 50L), Balance.targets(rules, listOf(acc("a", 50), acc("b", 1000)), stored))
    }

    @Test
    fun `targets in order fill the first, and automatic moves only what is over a limit`() {
        val stored = mapOf("a" to 30L, "b" to 70L)
        val order = PlacementRules(SplitMode.ORDER, mapOf("a" to AccountRule(order = 1), "b" to AccountRule(order = 2)))
        assertEquals(mapOf("a" to 80L, "b" to 20L), Balance.targets(order, listOf(acc("a", 80), acc("b", 1000)), stored))
        val auto = PlacementRules()
        assertEquals(mapOf("a" to 30L, "b" to 70L), Balance.targets(auto, listOf(acc("a", 1000), acc("b", 1000)), stored), "balanced as it is")
        assertEquals(mapOf("a" to 40L, "b" to 60L), Balance.targets(auto, listOf(acc("a", 1000), acc("b", 60)), stored), "b is over its limit")
        assertEquals(10L, Balance.misplaced(stored, mapOf("a" to 40L, "b" to 60L)))
    }

    private fun library(): File = File(temp, "library").also { dest ->
        File(javaClass.getResource("/lightcraft-library")!!.toURI()).copyRecursively(dest)
    }

    private fun open(dir: File, device: String): DriveSync = DriveSync.open(
        Vault.open(File(dir, "acct-a/vault.enc").readBytes(), "correct horse battery"), device, File(temp, device),
        { s -> if (s.provider == "folder") FolderProvider(File(dir, s.id), s.label) else null },
    ).also { it.pull() }

    private fun upload(s: DriveSync, i: Int, size: Int = mb.toInt()): Pair<String, ByteArray> {
        val data = ByteArray(size) { (it * 13 + i).toByte() }
        return s.uploadTo(PhotoFile("f$i.bin", ByteArraySource(data), null), null, Availability.STANDARD, 1).entryId to data
    }

    @Test
    fun `a rebalance moves files towards the shares, within its byte cap, and they read back the same`() {
        val dir = library()
        val s = open(dir, "dev-balancetest0001")
        s.setAccountSettings("acct-a", AccountSettings(cap = 100 * mb))
        s.setAccountSettings("acct-b", AccountSettings(cap = 100 * mb))
        s.setPlacementRules(PlacementRules(SplitMode.ORDER, mapOf("acct-a" to AccountRule(order = 1), "acct-b" to AccountRule(order = 2))))
        val files = (0 until 10).map { upload(s, it) }
        assertTrue(files.all { (id, _) -> s.manifest.get(id)!!.replicas.keys == setOf("acct-a") })
        s.save()

        s.setPlacementRules(PlacementRules(SplitMode.SHARE, mapOf("acct-a" to AccountRule(share = 0.5), "acct-b" to AccountRule(share = 0.5))))
        val before = s.balance()
        assertTrue(before.score > 0.3, "$before")

        // at most 2 MB this time
        val first = s.rebalance(2 * mb)
        assertEquals(2, first.files, "$first")
        assertTrue(first.failed.isEmpty())
        val rest = s.rebalance(100 * mb)
        s.save()
        val after = s.balance()
        assertTrue(after.score < 0.1, "$after")
        assertTrue(first.files + rest.files >= 4, "$first $rest")
        for ((id, data) in files) {
            val e = s.manifest.get(id)!!
            assertEquals(1, e.replicas.size, "moved, not copied: $e")
            assertContentEquals(data, s.fleet.restore(e))
        }
        // nothing more to do: a second run moves nothing
        assertEquals(0, s.rebalance(100 * mb).files)
    }

    @Test
    fun `backup copies go only to the backup account, are read last, and a lost one is copied again`() {
        val dir = library()
        val s = open(dir, "dev-balancetest0002")
        s.setAccountSettings("acct-a", AccountSettings(cap = 100 * mb))
        s.setAccountSettings("acct-b", AccountSettings(cap = 100 * mb))
        s.setPlacementRules(PlacementRules(accounts = mapOf("acct-b" to AccountRule(role = AccountRole.BACKUP, maxFileSize = 3 * mb))))
        val small = (0 until 4).map { upload(s, it) }
        val big = upload(s, 99, size = 4 * mb.toInt())
        assertTrue((small + big).all { (id, _) -> s.manifest.get(id)!!.replicas.keys == setOf("acct-a") }, "first copies on the main account only")
        val before = s.balance()
        assertTrue(before.unbackedFiles >= 5, "$before")

        val r = s.backUp(Long.MAX_VALUE)
        s.save()
        assertTrue(r.files >= 4, "$r")
        assertEquals(listOf("f99.bin"), r.tooLarge)
        for ((id, data) in small) {
            val e = s.manifest.get(id)!!
            assertEquals(setOf("acct-a", "acct-b"), e.replicas.keys)
            assertEquals("acct-a", s.fleet.readOrder(e).first().first)
            assertContentEquals(data, s.fleet.restore(e))
        }
        assertEquals(1, s.balance().unbackedFiles, "only the one too large")

        // one backup copy disappears from the account: the check drops it, the next backup copies it again
        val lost = s.manifest.get(small[0].first)!!
        val key = lost.replicas["acct-b"]!!
        FolderProvider(File(dir, "acct-b"), "b").delete(RemoteRef(key))
        assertEquals(1, s.checkBackups())
        assertEquals(setOf("acct-a"), s.manifest.get(small[0].first)!!.replicas.keys)
        assertEquals(1, s.backUp(Long.MAX_VALUE).files)
        assertEquals(setOf("acct-a", "acct-b"), s.manifest.get(small[0].first)!!.replicas.keys)
    }

    @Test
    fun `an archived folder's files keep only their backup copy, once they have one`() {
        val dir = library()
        val s = open(dir, "dev-balancetest0003")
        s.setAccountSettings("acct-a", AccountSettings(cap = 100 * mb))
        s.setAccountSettings("acct-b", AccountSettings(cap = 100 * mb))
        s.setPlacementRules(PlacementRules(accounts = mapOf("acct-b" to AccountRule(role = AccountRole.BACKUP))))
        val lights = s.folderPath(listOf("Astro", "2024-03-04 Orion", "Lights"))
        val subs = (0 until 3).map { i ->
            val data = ByteArray(mb.toInt()) { (it * 7 + i).toByte() }
            s.uploadTo(PhotoFile("DSC_$i.NEF", ByteArraySource(data), null), lights, Availability.STANDARD, 1).entryId to data
        }
        val other = upload(s, 50)
        s.setPlacementRules(s.placementRules().withArchive(folders = setOf(lights)))
        // no backup copy yet: nothing removed
        assertEquals(0, s.archive().files)
        assertTrue(subs.all { (id, _) -> s.manifest.get(id)!!.replicas.keys == setOf("acct-a") })
        s.backUp(Long.MAX_VALUE)
        val r = s.archive()
        assertEquals(3, r.files, "$r")
        s.save()
        for ((id, data) in subs) {
            val e = s.manifest.get(id)!!
            assertEquals(setOf("acct-b"), e.replicas.keys)
            assertContentEquals(data, s.fleet.restore(e))
        }
        assertEquals(setOf("acct-a", "acct-b"), s.manifest.get(other.first)!!.replicas.keys, "the rest keeps both copies")
        assertTrue(s.fleet.planMoves(Long.MAX_VALUE).none { m -> subs.any { it.first == m.id } })
    }
}

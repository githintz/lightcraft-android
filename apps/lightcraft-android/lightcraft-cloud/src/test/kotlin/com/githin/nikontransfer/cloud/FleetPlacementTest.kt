package com.githin.nikontransfer.cloud

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Files spread over several accounts of one provider (several Google Drives), as LightCraft's fleet places them. */
class FleetPlacementTest {
    @TempDir
    lateinit var temp: File

    private val mb = 1L shl 20

    /** A folder account that says it is [kind] (placement keeps copies on different providers). */
    private fun account(id: String, kind: String, settings: AccountSettings): Account {
        val folder = FolderProvider(File(temp, id).apply { mkdirs() }, id)
        return Account(id, object : Provider by folder {
            override val info get() = ProviderInfo(kind, id, null)
        }, settings)
    }

    private fun fleet(accounts: List<Account>) = Fleet(accounts, Key(ByteArray(32) { it.toByte() }), "dev-placementtest1", Manifest())

    private fun store(fleet: Fleet, i: Int, copies: Int): List<String> {
        val data = ByteArray(mb.toInt()) { (it * 31 + i).toByte() }
        val content = ContentId.of(ByteArraySource(data))
        val id = "drive.%016x".format(i)
        return fleet.storeFile(Entry.file(id, "file$i.bin", null, content, data.size.toLong()), copies, ByteArraySource(data), content)
    }

    @Test
    fun `files spread over every Google Drive account with room, one copy each as they share a provider`() {
        val capped = AccountSettings(cap = 8 * mb)
        val fleet = fleet(listOf(
            account("g1", "gdrive", capped),
            account("g2", "gdrive", capped),
            account("g3", "gdrive", capped),
            account("paused", "gdrive", capped.copy(acceptsUploads = false)),
            account("nocap", "gdrive", AccountSettings()), // a folder says nothing of its size: nothing until a cap is set
        ))
        val on = (0 until 12).map { store(fleet, it, copies = 1).single() }
        val counts = on.groupingBy { it }.eachCount()
        assertEquals(setOf("g1", "g2", "g3"), counts.keys, "$counts")
        assertTrue(counts.values.all { it >= 3 }, "spread by free space: $counts")
        // two copies asked for, but every account is Google Drive: one copy (LightCraft's rule)
        assertEquals(1, store(fleet, 100, copies = 2).size)
    }

    @Test
    fun `a second copy goes to another provider when there is one`() {
        val capped = AccountSettings(cap = 8 * mb)
        val fleet = fleet(listOf(account("g1", "gdrive", capped), account("g2", "gdrive", capped), account("d1", "dropbox", capped)))
        repeat(4) { i ->
            val on = store(fleet, i, copies = 2)
            assertEquals(2, on.size)
            assertTrue("d1" in on && on.any { it.startsWith("g") }, "$on")
        }
    }
}

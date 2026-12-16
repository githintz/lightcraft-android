package com.githin.nikontransfer.cloud

import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DownloadMeterTest {
    private fun provider(): Pair<Provider, RemoteRef> {
        val dir = Files.createTempDirectory("meter").toFile()
        val p = FolderProvider(File(dir, "acct").also { it.mkdirs() }, "acct")
        val ref = p.put(ObjectName.blob(ContentId.of(ByteArray(1000) { it.toByte() })), ByteArraySource(ByteArray(1000) { it.toByte() }))
        return p to ref
    }

    @Test
    fun `reads are counted per account and day`() {
        var day = LocalDate.of(2026, 12, 15)
        val meter = DownloadMeter({ day })
        val (p, ref) = provider()
        val m = MeteredProvider(p, "od", "OpenDrive", meter)
        m.get(ref, 10_000)
        m.getRange(ref, 100, 200)
        assertEquals(1200, meter.used("od"))
        assertEquals(0, meter.used("other"))
        day = day.plusDays(1)
        assertEquals(0, meter.used("od"))
    }

    @Test
    fun `background reads stop near the limit, your own don't`() {
        val meter = DownloadMeter({ LocalDate.of(2026, 12, 15) })
        meter.limits = mapOf("od" to 2000)
        val (p, ref) = provider()
        val m = MeteredProvider(p, "od", "OpenDrive", meter)
        m.get(ref, 10_000)
        meter.background { m.getRange(ref, 0, 500) } // 1500 of 1800
        val e = assertFailsWith<CloudException.Transient> { meter.background { m.getRange(ref, 0, 500) } }
        assertTrue("tomorrow" in e.message.orEmpty())
        assertTrue(!meter.backgroundStopped("od"))
        m.getRange(ref, 0, 500) // viewing goes on
        assertEquals(2000, meter.used("od"))
        assertTrue(meter.backgroundStopped("od"))
    }

    @Test
    fun `counts are kept and taken in again on the same day only`() {
        var saved: ByteArray? = null
        val meter = DownloadMeter({ LocalDate.of(2026, 12, 15) }, { saved = it }, saveEveryMs = 0)
        meter.add("od", 123)
        val again = DownloadMeter({ LocalDate.of(2026, 12, 15) })
        again.load(saved!!)
        assertEquals(123, again.used("od"))
        val tomorrow = DownloadMeter({ LocalDate.of(2026, 12, 16) })
        tomorrow.load(saved!!)
        assertEquals(0, tomorrow.used("od"))
        tomorrow.load("not json".toByteArray())
    }

    @Test
    fun `the daily download limit is kept in the account rule`() {
        val r = PlacementRules().withRule("od", AccountRule(role = AccountRole.BACKUP, dailyDownload = 50_000_000_000))
        assertEquals(50_000_000_000, PlacementRules.fromJson(r.toJson()).rule("od").dailyDownload)
    }
}

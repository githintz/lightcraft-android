package ai.storyteller.lightcraft.ui

import ai.storyteller.lightcraft.core.PhotoFlag
import ai.storyteller.lightcraft.core.PhotoInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

class QuickStartTest {
    private fun photo(i: Int) = PhotoInfo(
        id = (1000 + i).toULong(), fileName = "DSC_$i.NEF", format = "NEF", raw = true, width = 8256u, height = 5504u,
        captured = if (i % 2 == 0) "2025-06-13T10:00:0${i % 10}" else null, rating = (i % 6).toUByte(),
        flag = PhotoFlag.entries[i % 3], edited = i % 4 == 0, settingsHash = (i * 7919L).toULong() + 18_000_000_000_000_000_000uL,
        title = "Title $i", camera = "NIKON Z 8", lens = "", aspect = 1.5, imported = "2026-12-01T00:00:00", modified = null,
    )

    @Test
    fun `the kept list reads back the same`() {
        val f = File.createTempFile("quick", ".bin").apply { deleteOnExit() }
        val list = (0 until 500).map(::photo)
        QuickStart.write(f, list)
        assertEquals(list, QuickStart.read(f))
    }

    @Test
    fun `a missing or damaged file gives nothing`() {
        val f = File.createTempFile("quick", ".bin").apply { deleteOnExit() }
        f.writeBytes(byteArrayOf(1, 2, 3))
        assertNull(QuickStart.read(f))
        assertNull(QuickStart.read(File(f.path + ".none")))
    }
}

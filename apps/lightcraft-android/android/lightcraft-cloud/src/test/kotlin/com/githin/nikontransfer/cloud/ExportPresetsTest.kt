package com.githin.nikontransfer.cloud

import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Export presets in the library, and what is drawn on copies (`docs/STORAGE.md` › Export presets). */
@OptIn(StorageManagerApi::class)
class ExportPresetsTest {
    @TempDir
    lateinit var temp: File

    private val dir by lazy { File(temp, "library").also { File(javaClass.getResource("/lightcraft-library")!!.toURI()).copyRecursively(it) } }

    private fun open(device: String): DriveSync = DriveSync.open(
        Vault.open(File(dir, "acct-a/vault.enc").readBytes(), "correct horse battery"), device, File(temp, device),
        { s -> if (s.provider == "folder") FolderProvider(File(dir, s.id), s.label, File(dir, "plain-${s.id}")) else null },
    ).also { it.pull() }

    private fun DriveSync.presets() = ExportPresets.read(exportRecords()) { readExportRecord(it.id) }

    private val finish = CopyFinish(CopyBorder("4:5", 6, 0x101010), CopyMark("© Anna", null, "bottom", 40, 200, 55, 0xFFEEDD))
    private val web = ExportPreset("p1", "Web", CopyFile(2048, 82, preview = true, finish = finish), 10)
    private val print = ExportPreset("p2", "Print", CopyFile(keepLocation = true), 11)

    @Test
    fun `presets are the same on every device, and the last word counts`() {
        val phone = open("dev-phone000000001")
        assertEquals(emptyMap(), phone.presets())
        phone.writeExportPresets(listOf(web, print))
        phone.save()
        val tablet = open("dev-tablet00000001")
        assertEquals(listOf(print, web), ExportPresets.listed(tablet.presets()))
        // renamed on the tablet, the other one deleted there
        tablet.writeExportPresets((tablet.presets() + ("p1" to web.copy(name = "Internet", at = 20)) + ("p2" to print.copy(at = 21, gone = true))).values)
        tablet.save()
        phone.pull()
        assertEquals(listOf("Internet"), ExportPresets.listed(phone.presets()).map { it.name })
        assertEquals(finish, phone.presets().getValue("p1").file.finish)
        // a change made on the phone before it knew comes back to nothing
        assertTrue(ExportPresets.merge(listOf(listOf(print), phone.presets().values)).getValue("p2").gone)
        // the same again sends nothing
        val before = tablet.manifest.get(DriveSync.exportRecordId("dev-tablet00000001"))
        tablet.writeExportPresets(tablet.presets().values.reversed())
        assertEquals(before, tablet.manifest.get(DriveSync.exportRecordId("dev-tablet00000001")))
        assertFailsWith<CloudException.NotFound> { phone.readExportRecord("drive.other") }
    }

    @Test
    fun `a watermark's picture is kept once and read on another device`() {
        val phone = open("dev-phone000000001")
        val png = ByteArray(900) { (it * 7).toByte() }
        val name = phone.storeLogo(png)
        assertEquals(name, phone.storeLogo(png))
        phone.save()
        val tablet = open("dev-tablet00000001")
        assertEquals(setOf(name), tablet.logos().keys)
        assertContentEquals(png, tablet.readLogo(name))
        assertNull(tablet.readLogo("0".repeat(32)))
        assertFailsWith<IllegalArgumentException> { phone.storeLogo(ByteArray(DriveSync.LOGO_MAX + 1)) }
    }

    @Test
    fun `records that are damaged or hold nonsense do no harm`() {
        assertNull(ExportPresets.decode("nonsense".encodeToByteArray()))
        assertNull(ExportPresets.decode("""{"format":"shutterkeep-exports","version":9,"presets":[]}""".encodeToByteArray()))
        val odd = """{"format":"shutterkeep-exports","version":1,"presets":[5,{"id":"a"},{"id":"b","name":" ","at":1},
            {"id":"c","name":"C","at":2,"edge":-4,"quality":900,"finish":{"border":{"ratio":"x","thickness":7000,"color":-1},"watermark":{"logo":"../../x","text":"","place":"moon","opacity":0}}}]}"""
        val c = assertNotNull(ExportPresets.decode(odd.encodeToByteArray())).single()
        assertEquals(CopyFile(finish = CopyFinish(CopyBorder("original", 100, 0xFFFFFF), CopyMark("", null, opacity = 1))), c.file)
        assertTrue(c.file.finish!!.mark!!.empty)
    }

    @Test
    fun `borders are as wide as LightCraft draws them`() {
        // its own shape: a tenth more of each side
        assertEquals(300 to 200, CopyBorder("original", 10).margins(6000, 4000))
        // even: half the thickness of the long side everywhere
        assertEquals(300 to 300, CopyBorder("even", 10).margins(6000, 4000))
        assertEquals(300 to 300, CopyBorder("even", 10).margins(4000, 6000))
        // padded out to the shape first, then the thickness
        assertEquals(300 to 1300, CopyBorder("1:1", 10).margins(6000, 4000))
        val (x, y) = CopyBorder("4:5", 1).margins(4000, 6000)
        assertEquals(.8, (4000 + 2 * x) / (6000.0 + 2 * y), .001)
    }

    @Test
    fun `a watermark sits where it was put`() {
        assertEquals(25f to 25f, CopyMark.at("topLeft", 2000, 1000, 300f, 100f))
        assertEquals(850f to 450f, CopyMark.at("center", 2000, 1000, 300f, 100f))
        assertEquals(1675f to 875f, CopyMark.at("bottomRight", 2000, 1000, 300f, 100f))
        assertEquals(850f to 875f, CopyMark.at("bottom", 2000, 1000, 300f, 100f))
    }

    @Test
    fun `a rolling album keeps them, and one written without them doesn't win`() {
        val r = ClientRolling("day", true, 5, look = ClientLook("Warm", "{}"), hdr = ClientHdr(file = LookFile.TIFF), finish = null, at = 9)
        val a = ClientAlbum("k", 1, ClientSettings("Shoot"), rolling = r)
        val drawn = a.copy(rolling = r.with(CopyFile(1600, 80, finish = finish)).copy(again = 9))
        assertEquals(drawn, ClientAlbum.decode(drawn.encode()))
        assertEquals(LookFile.JPEG, drawn.rolling!!.hdr!!.file, "a merged photo goes as a JPEG then")
        assertEquals(1600, drawn.rolling!!.hdr!!.edge, "and in the same size, as before")
        assertEquals(drawn.rolling, drawn.merge(a).rolling)
        assertEquals(drawn.rolling, a.merge(drawn).rolling)
        // who develops the photo doesn't have to know: it goes by the same name
        assertEquals(drawn.rolling!!.copy(finish = null).lookPrint, drawn.rolling!!.lookPrint)
        assertEquals(CopyFile(1600, 80, finish = finish), drawn.rolling!!.file(false))
    }
}

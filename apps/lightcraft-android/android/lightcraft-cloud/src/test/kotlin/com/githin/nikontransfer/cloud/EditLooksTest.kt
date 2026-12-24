package com.githin.nikontransfer.cloud

import org.junit.jupiter.api.Test
import java.util.Base64
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class EditLooksTest {
    private fun record(extra: String = "", modified: Long = 100, device: String = "dev-a") = """
        {"format":"lightcraft-edit","version":1,"photo":"drive.1","content":"c1","device":"$device",
         "deviceName":"Pixel 8","modified":$modified,"engine":"1","develop":{},"edited":true,
         "rating":0,"flag":"none","label":null,"thumbnail":"${Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3))}"$extra}
    """.trimIndent().toByteArray()

    @Test
    fun `a record without variants reads as one edit`() {
        val look = assertNotNull(EditLook.decode(record()))
        assertEquals("drive.1", look.photo)
        assertContentEquals(byteArrayOf(1, 2, 3), look.thumbnail)
        assertNull(look.mainName)
        assertEquals(emptyList(), look.variants)
    }

    @Test
    fun `variants and the main one are read`() {
        val look = assertNotNull(EditLook.decode(record(""","variant":"Black and white","main":"Warm",
            "variants":[{"name":"Warm","created":"x","develop":{}},{"name":"Black and white","created":"y","develop":{}}]""")))
        assertEquals("Warm", look.mainName)
        assertEquals(listOf("Warm", "Black and white"), look.variants)
        val noMain = assertNotNull(EditLook.decode(record(""","variant":"Moody"""")))
        assertEquals("Moody", noMain.mainName)
    }

    @Test
    fun `each variant has its picture and a fingerprint of its own`() {
        fun b64(vararg b: Byte) = Base64.getEncoder().encodeToString(b)
        fun variants(warm: String) = ""","variant":"Black and white","main":"Warm","mainAt":77,
            "variants":[{"name":"Warm","created":"x","develop":{"t":$warm},"thumbnail":"${b64(4)}"},{"name":"Black and white","created":"y","develop":{},"thumbnail":"${b64(5)}"},{"name":"Old","develop":{}}]"""
        val look = assertNotNull(EditLook.decode(record(variants("1"))))
        assertEquals(setOf("Warm", "Black and white"), look.pictures.keys)
        assertContentEquals(byteArrayOf(5), look.pictures["Black and white"])
        assertEquals(77, look.mainAt)
        assertEquals(look.fingerprint, look.fingerprints["Warm"])
        val changed = assertNotNull(EditLook.decode(record(variants("2"))))
        assertEquals(setOf("Warm"), look.fingerprints.keys.filter { look.fingerprints[it] != changed.fingerprints[it] }.toSet())
    }

    @Test
    fun `other formats and versions are left alone`() {
        assertNull(EditLook.decode("""{"format":"other","version":1}""".toByteArray()))
        assertNull(EditLook.decode(record().decodeToString().replace("\"version\":1", "\"version\":2").toByteArray()))
        assertNull(EditLook.decode("not json".toByteArray()))
    }

    @Test
    fun `the newest record wins`() {
        val a = EditLook.decode(record(modified = 100, device = "dev-a"))!!
        val b = EditLook.decode(record(modified = 200, device = "dev-b"))!!
        val c = EditLook.decode(record(modified = 200, device = "dev-c"))!!
        assertEquals("dev-c", EditLook.newest(listOf(a, b, c))!!.device)
    }

    @Test
    fun `variant export names`() {
        assertEquals("DSC_1234 (Warm).jpg", EditLook.exportName("DSC_1234.NEF", "Warm", "jpg"))
        assertEquals("DSC_1234 (a b).jpg", EditLook.exportName("DSC_1234.NEF", "a/b", "jpg"))
        assertEquals("DSC_1234.jpg", EditLook.exportName("DSC_1234.NEF", "  ", "jpg"))
        assertEquals("Warm", EditLook.variantOf("DSC_1234 (Warm).jpg", "DSC_1234.NEF"))
        assertEquals("Black and white", EditLook.variantOf("dsc_1234 (Black and white).jpg", "DSC_1234.NEF"))
        assertNull(EditLook.variantOf("DSC_1234 (2).jpg", "DSC_1234.NEF"))
        assertNull(EditLook.variantOf("DSC_1234.jpg", "DSC_1234.NEF"))
        assertNull(EditLook.variantOf("DSC_9999 (Warm).jpg", "DSC_1234.NEF"))
    }
}

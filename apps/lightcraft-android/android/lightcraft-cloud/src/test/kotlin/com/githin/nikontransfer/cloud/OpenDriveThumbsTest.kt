package com.githin.nikontransfer.cloud

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OpenDriveThumbsTest {
    private val webp = "RIFF".toByteArray() + ByteArray(4) + "WEBP".toByteArray() + ByteArray(500) { it.toByte() }
    private val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47) + ByteArray(500)

    /** OpenDrive's API as its guide describes it: one folder with a photo and a file without a thumbnail. */
    private inner class Api : Http {
        val asked = ArrayList<String>()
        var login = 200
        var loginReply: String? = null
        var logins = 0
        var busy = 0
        /** Sessions that ended. */
        val ended = HashSet<String>()

        override fun send(
            method: String, url: String, headers: List<Pair<String, String>>, body: ByteSource?, bodyRange: LongRange?, maxResponse: Long, onSent: (Long) -> Unit,
        ): HttpResponse {
            val what = url.removePrefix("https://api.test/v1")
            asked += "$method $what"
            if (busy > 0) { busy--; return reply(429, "") }
            val sent = body?.let { b -> ByteArray(b.size.toInt()).also { b.read(0, it, 0, it.size) } }?.let { Json.parseToJsonElement(String(it)).jsonObject }
            fun field(k: String) = sent!![k]!!.jsonPrimitive.content
            if (what == "/session/login.json") {
                assertEquals("me" to "pw", field("username") to field("passwd"))
                logins++
                return reply(login, loginReply ?: """{"SessionID":"session-$logins","Active2FA":"0"}""")
            }
            val session = sent?.let { field("session_id") } ?: Regex("session-\\d+").find(what)?.value
            if (session == null || session in ended) return reply(401, """{"error":{"code":401}}""")
            return when {
                what == "/folder/idbypath.json" -> if (field("path") == "Photos/2022/2022-03-05 A & B") reply(200, """{"FolderId":"F_1"}""") else reply(404, "{}")
                what == "/folder/list.json/$session/F_1" -> reply(200, """{"Name":"x","Files":[{"FileId":"ph_1","Name":"DSC_1.JPG","Size":"9"},{"FileId":"tx_1","Name":"notes.txt"}]}""")
                what == "/file/thumb.json/ph_1?session_id=$session" -> HttpResponse(200, emptyMap(), webp)
                what == "/file/thumb.json/tx_1?session_id=$session" -> HttpResponse(200, emptyMap(), png)
                else -> reply(404, "{}")
            }
        }

        private fun reply(status: Int, text: String) = HttpResponse(status, emptyMap(), text.toByteArray())
    }

    private val api = Api()
    private val waits = ArrayList<Long>()
    private val thumbs = OpenDriveThumbs("me", "pw", api, { waits += it }, "https://api.test/v1")
    private val folder = listOf("Photos", "2022", "2022-03-05 A & B")

    @Test
    fun `a photo's thumbnail comes with one sign-in and one listing of its folder`() {
        assertContentEquals(webp, thumbs.picture(folder + "DSC_1.JPG"))
        assertEquals(4, api.asked.size)
        assertContentEquals(webp, thumbs.picture(folder + "DSC_1.JPG"))
        assertEquals(5, api.asked.size)
        assertEquals(1, api.logins)
    }

    @Test
    fun `a type icon, a missing file and a missing folder are no picture`() {
        assertNull(thumbs.picture(folder + "notes.txt"))
        assertNull(thumbs.picture(folder + "DSC_2.JPG"))
        assertNull(thumbs.picture(listOf("Photos", "gone", "DSC_1.JPG")))
        assertNull(thumbs.picture(listOf("top.jpg")))
    }

    @Test
    fun `a session that ended is replaced`() {
        thumbs.picture(folder + "DSC_1.JPG")
        api.ended += "session-1"
        assertContentEquals(webp, thumbs.picture(folder + "DSC_1.JPG"))
        assertEquals(2, api.logins)
    }

    @Test
    fun `a refused sign-in is not tried again`() {
        api.login = 401
        assertFailsWith<CloudException.Unsupported> { thumbs.picture(folder + "DSC_1.JPG") }
        val e = assertFailsWith<CloudException.Unsupported> { thumbs.picture(folder + "DSC_1.JPG") }
        assertEquals(1, api.logins)
        assertTrue("pw" !in e.message!!)
    }

    @Test
    fun `an account with a second sign-in step is left alone`() {
        api.loginReply = """{"SessionID":"session-1","Active2FA":"1"}"""
        assertFailsWith<CloudException.Unsupported> { thumbs.picture(folder + "DSC_1.JPG") }
    }

    @Test
    fun `too many requests are tried again, then left for later`() {
        api.busy = 2
        assertContentEquals(webp, thumbs.picture(folder + "DSC_1.JPG"))
        assertEquals(listOf(1000L, 2000L), waits)
        api.busy = 100
        assertFailsWith<CloudException.Transient> { thumbs.picture(folder + "DSC_1.JPG") }
    }

    @Test
    fun `only OpenDrive's own WebDAV address is asked, and through the meter`() {
        fun dav(url: String) = WebDavProvider(WebDavConfig(url, "me", "pw"), "x", api)
        val ref = RemoteRef("/" + (folder + "DSC_1.JPG").joinToString("/"))
        assertNull(dav("https://cloud.example.com/LightCraft/").readyPicture(ref))
        assertEquals(0, api.asked.size)
        val here = WebDavProvider(WebDavConfig("https://dav.test/LightCraft/", "me", "pw"), "x", api, thumbsApi = "https://api.test/v1")
        val meter = DownloadMeter()
        assertContentEquals(webp, MeteredProvider(here, "od", "OpenDrive", meter).readyPicture(ref))
        assertEquals(webp.size.toLong(), meter.used("od"))
        assertNull(here.readyPicture(RemoteRef("blobs/ab/x.bin")))
    }
}

package com.githin.nikontransfer.cloud

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.LocalDateTime
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PictureLogTest {
    @TempDir
    lateinit var temp: File

    private fun http(answer: () -> HttpResponse) = object : Http {
        override fun send(
            method: String, url: String, headers: List<Pair<String, String>>, body: ByteSource?, bodyRange: LongRange?,
            maxResponse: Long, onSent: (Long) -> Unit,
        ) = answer()
    }

    private val secret = listOf("Authorization" to "Bearer s3cret", "Range" to "bytes=0-9")

    @Test
    fun `a tile's requests are listed as its own, without the address or the password`() {
        val f = File(temp, "logs/pictures.txt")
        val log = PictureLog(now = { LocalDateTime.of(2026, 12, 22, 11, 0) }) { f }
        val ok = log.watch(http { HttpResponse(206, emptyMap(), ByteArray(2048)) })
        log.reading("DSC_1.NEF") { ok.send("GET", "https://www.googleapis.com/drive/v3/files/abc?alt=media", secret) }
        val down = log.watch(http { throw CloudException.Transient("network: timeout for me@example.com") })
        assertFailsWith<CloudException.Transient> { log.reading("DSC_2.NEF") { down.send("GET", "https://webdav.opendrive.com/Photos/x.NEF", secret) } }
        ok.send("GET", "https://webdav.opendrive.com/Photos/y.NEF", secret)
        val refused = log.watch(http { HttpResponse(509, emptyMap(), ByteArray(0)) })
        refused.send("GET", "https://nas.example/y.NEF", secret)
        val busy = log.watch(http { HttpResponse(429, mapOf("retry-after" to "5"), ByteArray(0)) })
        busy.send("GET", "https://webdav.opendrive.com/Photos/y.NEF", secret)
        ok.send("PUT", "https://www.googleapis.com/upload/abc", secret, ByteArraySource(ByteArray(3072)))
        val text = log.text()
        assertTrue("HTTP 429, 0 KB in " in text && "asks to wait 5" in text, text)
        assertTrue("12-22 11:00:00.000 DSC_1.NEF: GET Google Drive bytes 0-9: HTTP 206, 2 KB in " in text, text)
        assertTrue("DSC_2.NEF: GET OpenDrive bytes 0-9: failed after " in text && "timeout for <email>" in text, text)
        assertTrue("(background) GET WebDAV bytes 0-9: HTTP 509" in text, text)
        assertTrue(Regex("""\(background\) in \d+ s: Google Drive 1 requests, 2 KB, 3 KB sent, \d+ ms each; OpenDrive 2 requests, 2 KB, \d+ ms each; WebDAV 1 requests, 0 KB""").containsMatchIn(text), text)
        for (never in listOf("s3cret", "Photos/", "abc", "example")) assertFalse(never in text, text)
        assertTrue("DSC_1.NEF" in f.readText())
    }

    @Test
    fun `lines wait for a place, and the file stays small`() {
        var f: File? = null
        val log = PictureLog(maxBytes = 5_000) { f }
        log.note("before the app was ready")
        assertTrue("before the app was ready" in log.text())
        f = File(temp, "p.txt")
        repeat(500) { log.note("line $it of the log") }
        val text = log.text()
        assertTrue(text.trimEnd().endsWith("line 499 of the log"))
        assertTrue(text.length < 12_000, "${text.length}")
    }

    @Test
    fun `the report says where photos without a picture are kept, by month`() {
        val lib = File(temp, "library").also { File(javaClass.getResource("/lightcraft-library")!!.toURI()).copyRecursively(it) }
        val s = DriveSync.open(
            Vault.open(File(lib, "acct-a/vault.enc").readBytes(), "correct horse battery"), "dev-aaaaaaaaaaaaaaaa", File(temp, "state"),
            { a -> if (a.provider == "folder") FolderProvider(File(lib, a.id), a.label) else null },
        ).also { it.pull() }
        val day = s.folderPath(listOf("2026-12-06 Venice"))
        val ids = (1..3).map { i ->
            val e = s.manifest.entries().first { it.kind == EntryKind.FILE && it.content != null && !it.trashed && it.id.startsWith(DriveSync.PREFIX) }
            if (i == 1) s.move(listOf(e.id), day)
            e.id
        }.toSet() + "gone"
        val report = s.fleet.pictureReport(ids, hasPicture = { false }, packed = { true })
        assertTrue(report.startsWith("All: 1 photos, 1 without a picture here; 1 on folder (encrypted)"), report)
        assertTrue("2026-12: 1 photos" in report && "picture packed" in report, report)
        assertEquals("All: 1 photos, 0 without a picture here", s.fleet.pictureReport(ids, hasPicture = { true }, packed = { false }).lines().first())
    }
}

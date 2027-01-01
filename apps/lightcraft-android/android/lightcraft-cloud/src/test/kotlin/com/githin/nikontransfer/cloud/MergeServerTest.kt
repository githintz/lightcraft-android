package com.githin.nikontransfer.cloud

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import java.net.URLDecoder
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MergeServerTest {
    private val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private val start = ServerStart("my-project", "us-central1", "shutterkeep-worker", "shutterkeep-wake@my-project.iam.gserviceaccount.com", pair.private.encoded)
    private val now = 1_800_000_000_000L

    private class Answers(vararg val of: HttpResponse) : Http {
        val asked = ArrayList<Triple<String, List<Pair<String, String>>, String>>()
        override fun send(method: String, url: String, headers: List<Pair<String, String>>, body: ByteSource?, bodyRange: LongRange?, maxResponse: Long, onSent: (Long) -> Unit): HttpResponse {
            val b = ByteArray(body!!.size.toInt()).also { body.read(0, it, 0, it.size) }
            asked += Triple(url, headers, b.decodeToString())
            return of[asked.size - 1]
        }
    }

    private fun answer(status: Int, text: String) = HttpResponse(status, emptyMap(), text.toByteArray())

    @Test
    fun `waking signs in with the key and starts that one job`() {
        val http = Answers(answer(200, """{"access_token":"tok"}"""), answer(200, "{}"))
        ServerWake(http) { now }.wake(start)
        assertEquals("https://oauth2.googleapis.com/token", http.asked[0].first)
        val note = URLDecoder.decode(http.asked[0].third.substringAfter("assertion="), "UTF-8").split(".")
        assertTrue(Signature.getInstance("SHA256withRSA").run { initVerify(pair.public); update("${note[0]}.${note[1]}".toByteArray()); verify(Base64.getUrlDecoder().decode(note[2])) })
        val says = Json.parseToJsonElement(Base64.getUrlDecoder().decode(note[1]).decodeToString()).jsonObject
        assertEquals(start.account, says["iss"]!!.jsonPrimitive.content)
        assertEquals("https://run.googleapis.com/v2/projects/my-project/locations/us-central1/jobs/shutterkeep-worker:run", http.asked[1].first)
        assertTrue(("Authorization" to "Bearer tok") in http.asked[1].second)
        assertFalse(start.toString().contains("my-project"), "nothing of it in logs")
    }

    @Test
    fun `a key that no longer works says so, and a busy Google is tried again`() {
        val gone = assertFailsWith<CloudException.Denied> { ServerWake(Answers(answer(400, """{"error":"invalid_grant"}"""))) { now }.wake(start) }
        assertTrue(gone.message!!.contains("invalid_grant"))
        assertFailsWith<CloudException.Denied> { ServerWake(Answers(answer(200, """{"access_token":"t"}"""), answer(403, """{"error":{"status":"PERMISSION_DENIED"}}"""))) { now }.wake(start) }
        assertFailsWith<CloudException.Transient> { ServerWake(Answers(answer(503, ""))) { now }.wake(start) }
    }

    @Test
    fun `a key file as Google writes it is read, and an odd name is refused`() {
        val pem = "-----BEGIN PRIVATE KEY-----\\n" + Base64.getEncoder().encodeToString(pair.private.encoded).chunked(64).joinToString("\\n") + "\\n-----END PRIVATE KEY-----\\n"
        assertEquals(start, ServerStart.of("my-project", "us-central1", "shutterkeep-worker", """{"type":"service_account","private_key":"$pem","client_email":"${start.account}"}"""))
        assertFailsWith<IllegalArgumentException> { ServerStart("my-project/../x", "us-central1", "job", start.account, start.key) }
        assertFailsWith<IllegalArgumentException> { ServerStart("p", "us-central1", "job", "somebody@example.com", start.key) }
    }

    private fun record(device: String, server: MergeServer) = MergeRecord(MergeServer.KEY, device, "x", server = server.copy(device = device))

    @Test
    fun `the server is used once set up, until the owner's switch says otherwise`() {
        val set = record("dev-server", MergeServer(start, setAt = 100, seenAt = 150))
        val read = MergeRecord.decode(set.encode())!!
        assertEquals(set, read)
        assertTrue(MergeState.of(listOf(read)).server!!.on)

        val off = MergeRecord.decode(record("dev-phone", MergeServer(use = false, useAt = 200)).encode())!!
        assertNull(off.server!!.start)
        val state = MergeState.of(listOf(off, read)).server!!
        assertFalse(state.on)
        assertEquals(start, state.start)
        assertEquals("dev-server", state.device)
        // set up again later: it is wanted
        assertTrue(MergeState.of(listOf(off, record("dev-server2", MergeServer(start, setAt = 300)))).server!!.on)
        // the switch alone is no server
        assertNull(MergeState.of(listOf(off)).server)
        // a record that isn't whole is skipped, as a type not known is
        assertNull(MergeRecord.decode(set.encode().decodeToString().replace("startKey", "other").toByteArray()))
    }

    @Test
    fun `a phone leaves a set to the server for a while, and longer while the server is at work`() {
        val asked = MergeSet(MergeKind.HDR, "a", listOf("1", "2", "3"), foundAt = now - 1_000_000, decision = MergeDecision.MERGE, decisionAt = now)
        val other = asked.copy(photos = listOf("4", "5"), work = MergeWork.DONE, workAt = now + 600_000, workDevice = "dev-server")
        val server = MergeServer(start, setAt = 1, device = "dev-server")
        assertEquals(0, MergeState(mapOf("a" to asked), emptyMap()).serverHas(asked))
        assertEquals(0, MergeState(mapOf("a" to asked), emptyMap(), server.copy(use = false, useAt = 5)).serverHas(asked))
        assertEquals(now + SERVER_WAIT_MS, MergeState(mapOf("a" to asked), emptyMap(), server).serverHas(asked))
        assertEquals(now + 600_000 + SERVER_WAIT_MS, MergeState(mapOf("a" to asked, "b" to other), emptyMap(), server).serverHas(asked))
        assertNotNull(server.start)
        // never for ever
        val busy = other.copy(workAt = now + 24L * 3600 * 1000)
        assertEquals(now + MERGE_LEASE_MS, MergeState(mapOf("a" to asked, "b" to busy), emptyMap(), server).serverHas(asked))
    }

    @Test
    fun `a suggested panorama isn't left to a server that can't check it`() {
        val old = MergeServer(start, setAt = 1, sets = true, hand = true, device = "dev-server")
        val found = MergeSet(MergeKind.PANORAMA, "a", listOf("1", "2", "3"), foundAt = now, work = MergeWork.FOUND, workAt = now)
        fun left(s: MergeSet, server: MergeServer) = MergeState(mapOf("a" to s), emptyMap(), server).serverHas(s)
        assertEquals(0, left(found, old))
        val new = old.copy(rules = PanoramaCheck.RULES)
        assertEquals(now + SERVER_WAIT_MS, left(found, new))
        // what the user said yes to is merged there as before, and HDR sets don't need the check
        assertTrue(left(found.copy(decision = MergeDecision.MERGE, decisionAt = now), old) > 0)
        assertTrue(left(found.copy(kind = MergeKind.HDR), old) > 0)
        // the record says it, and one without it is an older program's
        val record = MergeRecord(MergeServer.KEY, "dev-server", "Google Cloud", server = new)
        assertEquals(PanoramaCheck.RULES, MergeRecord.decode(record.encode())!!.server!!.rules)
        assertEquals(0, MergeRecord.decode(record.copy(server = old).encode())!!.server!!.rules)
    }

    @Test
    fun `the server is at work while it merges a set, until its time for it is up`() {
        val server = MergeServer(start, setAt = 1, device = "dev-server")
        val set = MergeSet(MergeKind.HDR, "a", listOf("1", "2"), work = MergeWork.MERGING, workAt = now, workUntil = now + 1000, workDevice = "dev-server")
        fun busy(s: MergeSet, on: MergeServer? = server, at: Long = now) = MergeState(mapOf("a" to s), emptyMap(), on).serverBusy(at)
        assertTrue(busy(set))
        assertFalse(busy(set, at = now + 1000), "it was stopped in it")
        assertFalse(busy(set.copy(work = MergeWork.DONE)))
        assertFalse(busy(set.copy(workDevice = "dev-phone")))
        assertFalse(busy(set, on = null))
        assertFalse(busy(set, on = server.copy(use = false, useAt = 5)))
    }

    @Test
    fun `the server says while it is at work, and a word of long ago or of a wrong clock counts for nothing`() {
        val server = MergeServer(start, setAt = 1, awake = now + SERVER_AWAKE_MS, device = "dev-server")
        assertEquals(server, MergeRecord.decode(record("dev-server", server).encode())!!.server)
        fun busy(s: MergeServer) = MergeState(emptyMap(), emptyMap(), s).serverBusy(now)
        assertTrue(busy(server))
        assertFalse(busy(server.copy(awake = 0)) || busy(server.copy(awake = null)) || busy(server.copy(awake = now)))
        assertFalse(busy(server.copy(awake = now + 3 * SERVER_AWAKE_MS)))
        assertFalse(busy(server.copy(use = false, useAt = 5)))
    }

    @Test
    fun `a phone leaves a photo to the server for ten minutes, and as long as the server is at work`() {
        val photo = ClientPhoto("p", now - 50 * 60_000, "p", preset = "x", asked = now)
        val a = ClientAlbum("k", 1, ClientSettings("A"), rolling = ClientRolling("f", true, since = 5, server = true))
        val server = MergeServer(start, setAt = 1, awake = 0, device = "dev-server")
        assertTrue(MergeRecord.decode(record("dev-server", server).encode())!!.server!!.develops)
        assertFalse(MergeRecord.decode(record("dev-server", server.copy(awake = null)).encode())!!.server!!.develops)
        val wait = SERVER_DEVELOP_WAIT_MS
        assertEquals(0, a.serverHas(photo, server.copy(awake = null), now), "its program is too old for this")
        assertEquals(0, a.serverHas(photo, null, now))
        assertEquals(0, a.serverHas(photo, server.copy(use = false, useAt = 5), now))
        assertEquals(now + 7 + wait, a.serverHas(photo.copy(at = now + 7), server, now), "taken out, and in again")
        assertEquals(0, a.copy(rolling = a.rolling!!.copy(server = false)).serverHas(photo, server, now))
        assertEquals(now + wait, a.serverHas(photo, server, now), "from when it was asked for, not from when the photo came in")
        assertEquals(now + 90_000 + wait, a.copy(rolling = a.rolling!!.copy(at = now + 90_000)).serverHas(photo, server, now + 90_000), "from when it goes on")
        val later = now + 25 * 60_000
        val busy = server.copy(awake = later + SERVER_AWAKE_MS)
        assertTrue(a.serverHas(photo, server, later) < later)
        assertEquals(later + SERVER_AWAKE_MS, a.serverHas(photo, busy, later))
        // never for ever, and never because of a clock
        val end = now + MERGE_LEASE_MS
        assertEquals(end, a.serverHas(photo, server.copy(awake = end + 60_000), end))
        assertEquals(0, a.serverHas(photo.copy(asked = now + 24L * 3600 * 1000), server, now))
        assertEquals(now - 50 * 60_000 + wait, a.serverHas(photo.copy(asked = null), server, now))
    }

    @Test
    fun `a merged photo is left only to a server that develops those`() {
        val server = MergeServer(start, setAt = 1, awake = 0)
        val r = ClientRolling("d", true, 5, server = true, hdr = ClientHdr())
        val a = ClientAlbum("k", 1, ClientSettings("n"), rolling = r)
        val p = ClientPhoto("m", 1_000_000, "dng", preset = a.hdrPrint, set = "s1")
        assertEquals(0, a.serverHas(p, server, 1_000_001))
        assertEquals(1_000_000 + SERVER_DEVELOP_WAIT_MS, a.serverHas(p, server.copy(sets = true), 1_000_001))
        assertEquals(1_000_000 + SERVER_DEVELOP_WAIT_MS, a.serverHas(p.copy(set = null), server, 1_000_001))
    }
}

package com.githin.nikontransfer.cloud

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Linking a device: the code, its answer, the number, and the link file only at the end. */
class LinkingTest {
    @TempDir
    lateinit var temp: File

    private val account = AccountSecret("a", "folder", "you@gmail.com", buildJsonObject { })
    private val vault = Vault(Key(ByteArray(32) { 5 }), listOf(account, AccountSecret("b", "folder", "OpenDrive", buildJsonObject { })))
    private val drive by lazy { FolderProvider(temp) }
    private val id = Links.create("x", 0).id
    private val claimKey = LinkAnswers.newKeyPair()
    private val invite get() = LinkInvite.parse(LinkInvite.issue(id, vault, account, null, claimKey, until = 1_000_000).encode())
    private fun names() = drive.list("links/").map { it.name.value }

    @Test
    fun `a device is linked once its number was confirmed, and nothing opens the library before`() {
        val seen = invite
        assertEquals(listOf("you@gmail.com", "OpenDrive"), seen.accounts)
        assertEquals(vault.libraryId, seen.library)
        assertFalse(vault.dataKey.toHex() in seen.toJson().toString())
        assertIs<LinkAnswers.Answers.None>(LinkAnswers.read(drive, id, claimKey))
        assertTrue(names().isEmpty(), "showing the code stores nothing")

        val wait = LinkWait.answer(seen, drive, "LightCraft on\n Pixel 9")
        assertIs<LinkWait.Step.Waiting>(wait.check(drive, 0))
        val answer = assertIs<LinkAnswers.Answers.One>(LinkAnswers.read(drive, id, claimKey)).answer
        assertEquals("LightCraft on Pixel 9", answer.label)

        val number = LinkAnswers.ask(drive, id, claimKey, answer)
        assertTrue(Regex("\\d{6}").matches(number))
        assertEquals(number, assertIs<LinkWait.Step.Number>(wait.check(drive, 0)).number)
        // closed and opened again meanwhile
        val again = assertNotNull(LinkWait.decode(wait.encode()))
        assertEquals(number, assertIs<LinkWait.Step.Number>(again.check(drive, 0)).number)
        assertTrue(names().none { it.endsWith(".enc") })

        // confirmed: now the link is made, with the device's own key
        val linked = vault.withLink(LinkSecret(id, answer.label, answer.key, 1))
        Links.publish(drive, Links.sealAll(linked))
        val joined = assertIs<LinkWait.Step.Linked>(again.check(drive, 0)).joined
        assertEquals(vault.dataKey, joined.vault.dataKey)
        assertEquals(vault.dataKey, LinkCode.parse(joined.code.encode()).open(joined.bytes).dataKey)
        assertEquals(listOf("links/$id.enc"), names(), "what they said to each other is gone")
        assertIs<LinkedLibrary.Refresh.Same>(LinkedLibrary.refresh(listOf(Account("a", drive)), joined.code, joined.bytes))
        assertNull(LinkWait.decode("{}"))
    }

    @Test
    fun `a second answer is noticed, and so is one that isn't for this code`() {
        val mine = LinkWait.answer(invite, drive, "Phone")
        val answer = assertIs<LinkAnswers.Answers.One>(LinkAnswers.read(drive, id, claimKey)).answer
        LinkAnswers.ask(drive, id, claimKey, answer)
        LinkWait.answer(invite, drive, "Phone")
        assertIs<LinkAnswers.Answers.Several>(LinkAnswers.read(drive, id, claimKey))
        // Shutterkeep takes everything back: the device learns that nothing was linked
        LinkAnswers.clear(drive, id)
        assertIs<LinkWait.Step.Number>(mine.run { LinkAnswers.ask(drive, id, claimKey, answer); check(drive, 0) })
        LinkAnswers.clear(drive, id)
        assertIs<LinkWait.Step.Waiting>(mine.check(drive, 0), "a list can lag: not at the first look")
        assertIs<LinkWait.Step.Refused>(mine.check(drive, 0))

        drive.put(LinkAnswers.answerName(id, "0123456789abcdef"), ByteArraySource(ByteArray(300) { 1 }))
        assertIs<LinkAnswers.Answers.Several>(LinkAnswers.read(drive, id, claimKey))
        LinkAnswers.clear(drive, id)
        drive.put(ObjectName.parse("links/$id.claim"), ByteArraySource(ByteArray(300) { 1 }))
        assertIs<LinkAnswers.Answers.Several>(LinkAnswers.read(drive, id, claimKey))
    }

    @Test
    fun `a device whose answer was replaced never shows a number, nor takes the other's link`() {
        val mine = LinkWait.answer(invite, drive, "Phone")
        val name = drive.list("links/").single().name
        // someone who saw the code puts an answer of their own in its place
        val theirs = Key(ByteArray(32) { 8 })
        drive.put(name, ByteArraySource(LinkAnswers.seal(name, invite.claim, theirs, "Phone")))
        val answer = assertIs<LinkAnswers.Answers.One>(LinkAnswers.read(drive, id, claimKey)).answer
        assertEquals(theirs, answer.key)
        LinkAnswers.ask(drive, id, claimKey, answer)
        assertIs<LinkWait.Step.Refused>(mine.check(drive, 0))
        Links.publish(drive, Links.sealAll(vault.withLink(LinkSecret(id, "Phone", theirs, 1))))
        assertIs<LinkWait.Step.Refused>(mine.check(drive, 0))
    }

    @Test
    fun `the number changes with every try, and an answer can't be moved to another name`() {
        val wait = LinkWait.answer(invite, drive, "Phone")
        val answer = assertIs<LinkAnswers.Answers.One>(LinkAnswers.read(drive, id, claimKey)).answer
        val numbers = (1..6).map { LinkAnswers.ask(drive, id, claimKey, answer) }
        assertTrue(numbers.toSet().size > 1, "it depends on what Shutterkeep adds")
        assertEquals(numbers.last(), assertIs<LinkWait.Step.Number>(wait.check(drive, 0)).number)
        val file = drive.list("links/").single { it.name.value.endsWith(".claim") }
        val bytes = drive.get(file.remote, 4096)
        drive.delete(file.remote)
        drive.put(LinkAnswers.answerName(id, "0123456789abcdef"), ByteArraySource(bytes))
        assertIs<LinkAnswers.Answers.Several>(LinkAnswers.read(drive, id, claimKey))
    }

    @Test
    fun `three numbers to pick from, that can't be mistaken for each other`() {
        val places = HashSet<Int>()
        repeat(60) {
            val all = LinkAnswers.choices("482913")
            assertEquals(3, all.toSet().size)
            assertTrue(all.all { Regex("\\d{6}").matches(it) })
            assertEquals(3, all.map { it.take(3) }.toSet().size)
            assertEquals(3, all.map { it.takeLast(3) }.toSet().size)
            places += all.indexOf("482913")
        }
        assertEquals(setOf(0, 1, 2), places)
        assertEquals("482 913", LinkAnswers.spaced("482913"))
    }

    @Test
    fun `cancelled on the device, or too late`() {
        val wait = LinkWait.answer(invite, drive, "Phone")
        assertIs<LinkWait.Step.Waiting>(wait.check(drive, 1_000_000))
        assertIs<LinkWait.Step.Expired>(wait.check(drive, 1_000_000 + 6 * 60_000))
        val refused = object : Provider by drive {
            override fun list(prefix: String): List<Listed> = throw CloudException.Denied("HTTP 401")
            override fun put(name: ObjectName, data: ByteSource, onProgress: (Long) -> Unit): RemoteRef = throw CloudException.Denied("HTTP 401")
        }
        assertIs<LinkWait.Step.Expired>(wait.check(refused, 0))
        assertTrue("expired" in assertFailsWith<CloudException.Denied> { LinkWait.answer(invite, refused, "Phone") }.message!!)
        wait.withdraw(drive)
        assertTrue(names().isEmpty())
        assertIs<LinkAnswers.Answers.None>(LinkAnswers.read(drive, id, claimKey))
    }

    @Test
    fun `a link file for another library than the code named is refused`() {
        val wait = LinkWait.answer(invite, drive, "Phone")
        val answer = assertIs<LinkAnswers.Answers.One>(LinkAnswers.read(drive, id, claimKey)).answer
        val other = Vault(Key(ByteArray(32) { 6 }), listOf(account)).withLink(LinkSecret(id, "Phone", answer.key, 1))
        Links.publish(drive, Links.sealAll(other))
        assertIs<LinkWait.Step.Refused>(wait.check(drive, 0))
    }

    @Test
    fun `the vault may change while a device is being linked`() {
        val wait = LinkWait.answer(invite, drive, "Phone")
        val other = Links.create("other", 0)
        Links.publish(drive, Links.sealAll(vault.withLink(other)), linking = setOf(id))
        assertIs<LinkAnswers.Answers.One>(LinkAnswers.read(drive, id, claimKey))
        assertIs<LinkWait.Step.Waiting>(wait.check(drive, 0))
        // left over from a linking that came to nothing: gone with the next change
        Links.publish(drive, Links.sealAll(vault.withLink(other)))
        assertEquals(listOf("links/${other.id}.enc"), names())
    }

    @Test
    fun `the code carries a short-lived token, not the account's sign-in`() {
        val google = AccountSecret("g", "gdrive", "you@gmail.com", buildJsonObject {
            put("client_id", JsonPrimitive("client.apps.googleusercontent.com"))
            put("client_secret", JsonPrimitive("the-secret"))
            put("refresh_token", JsonPrimitive("the-refresh-token"))
        })
        val text = LinkInvite.issue(id, vault, google, "the-access-token", claimKey, 5).encode()
        assertTrue(text.startsWith("shutterkeep-link:3:"))
        val body = String(Base64.getUrlDecoder().decode(text.substringAfter(":3:")))
        for (secret in listOf("the-refresh-token", "the-secret", vault.dataKey.toHex())) assertFalse(secret in body)
        val back = LinkInvite.parse("  " + text.chunked(40).joinToString("\n") + " ")
        assertEquals(5, back.until)
        val cfg = GoogleDriveConfig.fromJson(back.account.config)
        assertEquals("the-access-token", cfg.accessToken)
        assertEquals("", cfg.refreshToken)
        assertEquals("LightCraft", cfg.folder)
        GoogleDriveProvider(cfg, "you@gmail.com") // usable as it is
        assertFalse(LinkInvite.holdsPassword(google))
        assertTrue(LinkInvite.holdsPassword(AccountSecret("o", "webdav", "OpenDrive", buildJsonObject { })))
    }

    @Test
    fun `codes of other versions say which app to update`() {
        for (bad in listOf("", "hello", "shutterkeep-link:3:", "shutterkeep-link:3:!!!", "shutterkeep-link:3:e30")) {
            assertFailsWith<CloudException.InvalidName>(bad) { LinkInvite.parse(bad) }
        }
        assertTrue("older Shutterkeep" in assertFailsWith<CloudException.NeedsUpdate> { LinkInvite.parse("shutterkeep-link:2:e30") }.message!!)
        assertTrue("newer Shutterkeep" in assertFailsWith<CloudException.NeedsUpdate> { LinkInvite.parse("shutterkeep-link:4:e30") }.message!!)
    }

    @Test
    fun `signing out everywhere ends the sign-in at Google`() {
        val sent = ArrayList<Pair<String, String>>()
        var reply = HttpResponse(200, emptyMap(), "{}".toByteArray())
        val http = object : Http {
            override fun send(method: String, url: String, headers: List<Pair<String, String>>, body: ByteSource?, bodyRange: LongRange?, maxResponse: Long, onSent: (Long) -> Unit): HttpResponse {
                val b = ByteArray(body!!.size.toInt()).also { body.read(0, it, 0, it.size) }
                sent += url to String(b)
                return reply
            }
        }
        val p = GoogleDriveProvider(GoogleDriveConfig("client.apps.googleusercontent.com", null, "1//token"), "you@gmail.com", http, sleep = { })
        p.signOutEverywhere()
        assertEquals("https://oauth2.googleapis.com/revoke" to "token=1%2F%2Ftoken", sent.single())
        reply = HttpResponse(400, emptyMap(), """{"error":"invalid_token"}""".toByteArray())
        p.signOutEverywhere() // it had ended already
        reply = HttpResponse(400, emptyMap(), """{"error":"other"}""".toByteArray())
        assertFailsWith<CloudException.Transient> { p.signOutEverywhere() }
        assertEquals(3, sent.size)
    }
}

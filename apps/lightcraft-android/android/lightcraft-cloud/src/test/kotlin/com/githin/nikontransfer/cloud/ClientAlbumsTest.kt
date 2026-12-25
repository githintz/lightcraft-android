package com.githin.nikontransfer.cloud

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ClientAlbumsTest {
    private val drive = FakeDrive()

    @AfterEach
    fun close() = drive.close()

    private fun provider() = GoogleDriveProvider(
        GoogleDriveConfig("client", "secret", "refresh", "LightCraft", drive.url, "${drive.url}/token"), "Test Drive", sleep = {}, chunk = GoogleDriveProvider.CHUNK_UNIT,
    )

    private fun sharing() = provider().clientSharing()

    private val settings = ClientSettings("Dolomites", "Anna", people = emptyList(), end = 5_000, at = 1)

    private fun album(vararg photos: ClientPhoto) = ClientAlbum("k1", 1, settings, photos = photos.associateBy { it.id })

    @Test
    fun `a record reads back as it was written`() {
        val a = album(ClientPhoto("p1", 2, "e1", "r1", order = 0), ClientPhoto("p2", 2, null, order = 1), ClientPhoto("p3", 3, "p3", on = false, order = 2)).copy(
            settings = settings.copy(people = listOf("a@example.com"), size = ClientSize.SMALL, version = ClientVersion.ONLY_EDITED, download = false, remind = false, keepLocation = true, days = null),
            folders = mapOf("f1" to ClientFolder("f1", "acc", 4, "https://x", 1)),
            copies = mapOf("c1" to ClientCopy("c1", "f1", "p1", "e1", "aa", 2, "a.jpg", 9), "c0" to ClientCopy("c0", "f1", "p1", "", "", 1, "", 0, gone = true)),
            made = mapOf("p2" to ClientMade("p2", 2, "made")), failed = mapOf("p1" to ClientMade("p1", 1, error = "no")),
        )
        assertEquals(a, ClientAlbum.decode(a.encode()))
        assertNull(ClientAlbum.decode("{}".toByteArray()))
        assertFalse("a@example.com" in a.toString(), "addresses stay out of logs")
    }

    @Test
    fun `two devices' records combine part by part, whichever comes first`() {
        val base = album(ClientPhoto("p1", 2, "p1"))
        val phone = base.copy(
            status = ClientStatus(ClientState.ENDED, 9),
            folders = mapOf("f1" to ClientFolder("f1", "acc", 3, "https://x", 1)),
            copies = mapOf("c1" to ClientCopy("c1", "f1", "p1", "p1", "aa", 2, "a.jpg", 9)),
        )
        val tablet = base.copy(
            settings = settings.copy(name = "Dolomites 2025", at = 7),
            photos = base.photos + ("p2" to ClientPhoto("p2", 6, "p2", order = 1)),
            folders = mapOf("f1" to ClientFolder("f1", "acc", 3, gone = true)),
            copies = mapOf("c1" to ClientCopy("c1", "f1", "p1", "p1", "aa", 2, "a.jpg", 9, gone = true)),
        )
        val m = phone.merge(tablet)
        assertEquals(m, tablet.merge(phone))
        assertEquals("Dolomites 2025", m.settings.name)
        assertEquals(ClientState.ENDED, m.status.state)
        assertEquals(listOf("p1", "p2"), m.wanted.map { it.id })
        assertNull(m.folder, "gone on one device is gone")
        assertTrue(m.copies.getValue("c1").gone)
        assertEquals(m, m.merge(phone).merge(tablet))
    }

    @Test
    fun `a rolling album reads back, and survives an app that doesn't know it`() {
        val r = ClientRolling("folder", true, since = 10, from = 0, picked = true, days = 7, until = 99, edge = 2048, quality = 80, mark = true)
        val a = album(ClientPhoto("p1", 12, "p1", rolled = 12)).copy(rolling = r)
        assertEquals(a, ClientAlbum.decode(a.encode()))
        // an older Shutterkeep on another phone renamed the album: its record has no such part
        val old = album(ClientPhoto("p1", 12, "p1")).copy(settings = settings.copy(name = "New name", at = 50))
        val m = old.merge(a)
        assertEquals(m, a.merge(old))
        assertEquals("New name", m.settings.name)
        assertEquals(r, m.rolling)
        assertEquals(12, m.photos.getValue("p1").rolled)
        // turned off at the same moment as something else was changed: off
        assertFalse(a.merge(a.copy(rolling = r.copy(on = false))).rolls)
        assertFalse(a.copy(rolling = r.copy(on = false)).merge(a).rolls)
        assertFalse(a.copy(status = ClientStatus(ClientState.ENDED, 20)).rolls)
        assertTrue(a.merge(a.copy(rolling = r.copy(on = false, at = 9))).rolls, "an older change")
    }

    @Test
    fun `rolling turns off some days after the last photo or after it was turned on, whichever is later`() {
        val day = ClientRolling.DAY
        val a = album().copy(rolling = ClientRolling("folder", true, since = 10 * day))
        assertEquals(13 * day, a.rollingOff)
        // a photo that was in the album before doesn't shorten it
        assertEquals(13 * day, a.copy(photos = mapOf("p" to ClientPhoto("p", 1, "p", rolled = 2 * day))).rollingOff)
        assertEquals(15 * day, a.copy(photos = mapOf("p" to ClientPhoto("p", 1, "p", rolled = 12 * day))).rollingOff)
        assertEquals(20 * day, a.copy(rolling = a.rolling!!.copy(until = 20 * day)).rollingOff)
        assertEquals(17 * day, a.copy(rolling = a.rolling!!.copy(days = 7)).rollingOff)
        assertNull(a.copy(rolling = a.rolling!!.copy(on = false)).rollingOff)
        assertNull(album().rollingOff)
    }

    @Test
    fun `what is to be developed is told alike to the phone and the server`() {
        val look = ClientLook("Warm", """{"light":{"contrast":20.0}}""")
        val r = ClientRolling("folder", true, since = 10, edge = 2048, quality = 80, look = look, server = true)
        val p = r.lookPrint!!
        val photos = listOf(ClientPhoto("a", 12, "a", preset = p, asked = 40, order = 1), ClientPhoto("b", 12, "b", preset = p), ClientPhoto("edited", 12, "e"), ClientPhoto("old look", 12, "o", preset = "x"), ClientPhoto("out", 12, "u", preset = p, on = false))
        val a = album(*photos.toTypedArray()).copy(rolling = r)
        assertEquals(a, ClientAlbum.decode(a.encode()))
        assertEquals(listOf("b", "a"), a.toDevelop(50).map { it.id })
        assertEquals(LookRecipe(look, 2048, 80), a.recipes.values.single())
        assertEquals(95, a.copy(rolling = r.copy(mark = true)).recipes.values.single().quality, "made once more on the phone, to write on it")
        assertEquals(ClientRolling.QUALITY, a.copy(rolling = r.copy(quality = null)).recipes.values.single().quality)
        assertEquals(p, r.copy(server = false).lookPrint, "whoever makes it, it is the same picture")
        // paused, stopped, ended, over: nothing; only turned off: what came in before still goes
        assertTrue(a.copy(rolling = r.copy(paused = true)).toDevelop(50).isEmpty())
        assertTrue(a.copy(failed = mapOf("" to ClientMade("", 1, error = "full"))).toDevelop(50).isEmpty())
        assertTrue(a.copy(status = ClientStatus(ClientState.ENDED, 60)).toDevelop(70).isEmpty())
        assertTrue(a.copy(settings = settings.copy(end = 50)).toDevelop(50).isEmpty())
        assertEquals(2, a.copy(rolling = r.copy(on = false, paused = true)).toDevelop(50).size)
        assertTrue(a.copy(rolling = null).toDevelop(50).isEmpty() && a.copy(rolling = null).recipes.isEmpty())
    }

    @Test
    fun `an ended link never opens again because of a tie`() {
        val a = album()
        val open = a.copy(status = ClientStatus(ClientState.ACTIVE, 5))
        val ended = a.copy(status = ClientStatus(ClientState.ENDED, 5))
        assertEquals(ClientState.ENDED, open.merge(ended).status.state)
        assertEquals(ClientState.ENDED, ended.merge(open).status.state)
    }

    @Test
    fun `an edit LightCraft saves becomes the photo's source, for the request it answers`() {
        val p = ClientPhoto("p1", 5, null)
        val a = album(p)
        assertTrue(a.waiting(p))
        val old = a.copy(made = mapOf("p1" to ClientMade("p1", 4, "old")))
        assertTrue(old.waiting(p))
        val made = a.copy(made = mapOf("p1" to ClientMade("p1", 5, "file")))
        assertFalse(made.waiting(p))
        assertEquals("file", made.sourceOf(p))
        val failed = a.copy(made = mapOf("p1" to ClientMade("p1", 5, error = "too large")))
        assertEquals("too large", failed.problem(p))
        assertFalse(failed.waiting(p))
    }

    @Test
    fun `a client folder is found again, shared by link, and closed`() {
        val s = sharing()
        val id = s.clientFolder("Dolomites", "k1")
        val f = drive.files.getValue(id)
        assertEquals("Shutterkeep client albums", drive.files.getValue(f.parents.single()).name)
        // made again by nobody: another phone finds it by its tag
        assertEquals(id, sharing().clientFolder("Renamed since", "k1"))
        assertEquals(id, s.clientFolder("Dolomites", "k1", known = id))
        assertNotEquals(id, s.clientFolder("Other", "k2"))
        assertTrue(f.shared.isEmpty(), "private until it is shared")

        val link = s.shareClientFolder(id, emptyList(), end = null)
        assertTrue(link.startsWith("https://drive.google.com/drive/folders/$id"))
        assertEquals(listOf("anyone"), f.shared.values.map { it.first })
        s.shareClientFolder(id, emptyList(), end = null)
        assertEquals(1, f.shared.size)

        s.renameClientFolder(id, "Dolomites, June")
        assertEquals("Dolomites, June", f.name)
        s.unshareClientFolder(id)
        assertTrue(f.shared.isEmpty())
        s.dropClientFolder(id)
        assertTrue(f.trashed)
        assertNotEquals(id, s.clientFolder("Dolomites", "k1", known = id), "one in the trash isn't used again")
        s.unshareClientFolder("nothere")
    }

    @Test
    fun `sharing with people closes the link, ends by itself and sends no emails`() {
        val s = sharing()
        val id = s.clientFolder("Dolomites", "k1")
        val f = drive.files.getValue(id)
        s.shareClientFolder(id, emptyList(), null)
        s.shareClientFolder(id, listOf("Anna@Example.com", "ben@example.com"), end = 1_800_000_000_000)
        assertEquals(listOf("anna@example.com", "ben@example.com"), f.shared.values.map { it.second })
        assertEquals(setOf<String?>("2027-01-15T08:00:00Z"), f.shared.values.map { it.third }.toSet())
        assertEquals(0, drive.emailsSent)
        s.shareClientFolder(id, listOf("ben@example.com"), end = null)
        assertEquals(listOf("ben@example.com" to null), f.shared.values.map { it.second to it.third })
        drive.unknownPeople += "nobody@example.com"
        val e = assertThrows<CloudException.Denied> { s.shareClientFolder(id, listOf("nobody@example.com"), null) }
        assertTrue("nobody@example.com" in e.message!!)
    }

    @Test
    fun `copies carry their tag, and whether they can be downloaded`() {
        val s = sharing()
        val id = s.clientFolder("Dolomites", "k1")
        val ids = (1..4).map { s.putClientCopy(id, "$it.jpg", "image/jpeg", "t$it", download = it != 2, data = ByteArraySource(ByteArray(it))) }
        val big = s.putClientCopy(id, "big.jpg", "image/jpeg", "big", download = false, data = ByteArraySource(ByteArray(GoogleDriveProvider.MULTIPART_MAX + 9)))
        assertEquals(listOf("t1", "t2", "t3", "t4", "big"), s.clientCopies(id).map { it.tag })
        assertEquals(listOf(1L, 2, 3, 4), s.clientCopies(id).take(4).map { it.size })
        assertEquals(listOf(false, true, false, false, true), (ids + big).map { drive.files.getValue(it).noDownload })
        s.setClientDownload(ids[1], true)
        assertFalse(drive.files.getValue(ids[1]).noDownload)
        s.deleteClientCopy(ids[0])
        s.deleteClientCopy(ids[0])
        assertEquals(4, s.clientCopies(id).size)
        s.setClientDownload(ids[0], true) // gone: fine
    }
}

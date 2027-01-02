package com.githin.nikontransfer.cloud

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** Videos of rolling client albums: their records, and the talk with FilmCraft about them. */
class ClientFilmsTest {
    private val key = Key(ByteArray(32) { it.toByte() })
    private val video = ClientVideo(FilmLook("cube:aa", "Nikon Rec.709", 80), "phone", "My phone", from = 5)
    private val folder = ClientFolder("F", "drive", 10)
    private fun film(id: String = "m1", at: Long = 20, raw: String? = "r1", file: String? = id, order: Int = 0) = ClientFilm(id, at, 15, raw, file, order = order, print = video.print)
    private fun album(vararg films: ClientFilm, v: ClientVideo? = video) = ClientAlbum(
        "k", 1, ClientSettings("Anna", at = 1), folders = mapOf("F" to folder), rolling = ClientRolling("A", true, 1, video = v), films = films.associateBy { it.id },
    )
    private fun copy(id: String, film: String, asked: Long, raw: Boolean) = ClientCopy(id, "F", film, if (raw) "r1" else "m1", "00", asked, "DSC_0001.mp4", 9, raw)
    private fun ClientAlbum.sent(vararg c: ClientCopy) = copy(filmCopies = filmCopies + c.associateBy { it.id })

    @Test
    fun `a record keeps its videos`() {
        val a = album(film(), film("m2", raw = null).copy(on = false, now = true, hand = true), v = video.copy(source = FilmSource.RAW, size = 2160, best = true, sound = false, charging = false, redo = 7))
            .sent(copy("c1", "m1", 20, false)).copy(filmFailed = mapOf("m1 raw" to ClientMade("m1 raw", 20, error = "no")))
        assertEquals(a, ClientAlbum.decode(a.encode()))
        // without videos a record is what it was before them
        assertFalse("film" in ClientAlbum("k", 1, ClientSettings("Anna")).encode().decodeToString())
    }

    @Test
    fun `the quick version first, then the one from the RAW`() {
        val f = film()
        val a = album(f, film("m2", raw = "r2", order = 1))
        assertEquals(listOf("m1" to false, "m2" to false, "m1" to true, "m2" to true), a.filmsToMake(100, "phone").map { (f, raw) -> f.id to raw })
        val quick = a.sent(copy("c1", "m1", 20, false))
        assertEquals(listOf(true), quick.filmsLeft(f))
        val both = quick.sent(copy("c2", "m1", 20, true))
        assertTrue(both.filmDone(f))
        // the RAW one came first: the quick one isn't made any more
        assertTrue(a.sent(copy("c2", "m1", 20, true)).filmDone(f))
        // asked for again
        assertFalse(both.filmDone(f.copy(at = 30)))
    }

    @Test
    fun `what it is made from follows what there is`() {
        val a = album()
        assertEquals(listOf(false), a.versionsOf(film(raw = null)))
        assertEquals(listOf(true), a.versionsOf(film("r1", file = null)))
        assertEquals(listOf(true), a.versionsOf(film().copy(source = FilmSource.RAW)))
        assertEquals(listOf(false), a.versionsOf(film().copy(source = FilmSource.SMALL)))
        assertEquals(listOf(true), a.versionsOf(film("r1", file = null).copy(source = FilmSource.SMALL)))
    }

    @Test
    fun `one that fails leaves the other`() {
        val f = film()
        val a = album(f)
        fun failed(raw: Boolean, at: Long = 20) = ClientAlbum.filmKey("m1", raw).let { it to ClientMade(it, at, error = "why $raw") }
        val noRaw = a.sent(copy("c1", "m1", 20, false)).copy(filmFailed = mapOf(failed(true)))
        assertTrue(noRaw.filmDone(f))
        assertNull(noRaw.filmProblem(f))
        val noQuick = a.copy(filmFailed = mapOf(failed(false)))
        assertEquals(listOf(true), noQuick.filmsLeft(f))
        assertNull(noQuick.filmProblem(f))
        val none = a.copy(filmFailed = mapOf(failed(false), failed(true)))
        assertEquals("why true", none.filmProblem(f))
        // asked for again since: it counts no more
        assertEquals(listOf(false, true), none.filmsLeft(f.copy(at = 21)))
    }

    @Test
    fun `only the phone it was set up on makes them, and not while it rests`() {
        val a = album(film())
        assertEquals(2, a.filmsToMake(100, "phone").size)
        assertEquals(0, a.filmsToMake(100, "tablet").size)
        assertEquals(0, a.copy(rolling = a.rolling!!.copy(paused = true)).filmsToMake(100, "phone").size)
        assertEquals(0, a.copy(settings = a.settings.copy(end = 90)).filmsToMake(100, "phone").size)
        assertEquals(0, a.copy(rolling = a.rolling!!.copy(video = null)).filmsToMake(100, "phone").size)
        assertEquals(0, a.copy(failed = mapOf("" to ClientMade("", 50, error = "full"))).filmsToMake(100, "phone").size)
        // one asked for with another look waits until it is asked for with this one
        assertEquals(0, album(film().copy(print = "old")).filmsToMake(100, "phone").size)
    }

    @Test
    fun `two devices say different things of a video`() {
        val a = album(film(raw = null)).sent(copy("c1", "m1", 20, false))
        val b = album(film().copy(now = true), v = null)
        val m = a.merge(b)
        assertEquals(m, b.merge(a))
        assertEquals("r1", m.films.getValue("m1").raw)
        assertTrue(m.films.getValue("m1").now)
        assertEquals(1, m.presentFilms.size)
        assertNotNull(m.rolling?.video)
        // taken out at the same moment wins, and a copy that is gone stays gone
        assertFalse(a.merge(album(film().copy(on = false))).films.getValue("m1").on)
        assertTrue(a.merge(a.sent(copy("c1", "m1", 20, false).copy(gone = true))).presentFilms.isEmpty())
    }

    @Test
    fun `a video keeps rolling on`() {
        val a = album(film().copy(rolled = 900))
        assertEquals(900, a.lastRolled)
    }

    @Test
    fun `a video is known by how it is made, not by what from or when`() {
        for (v in listOf(video.copy(look = video.look.copy(strength = 50)), video.copy(look = video.look.copy(id = "cube:bb")), video.copy(size = 2160), video.copy(best = true), video.copy(sound = false))) assertNotEquals(video.print, v.print)
        for (v in listOf(video.copy(look = video.look.copy(name = "renamed")), video.copy(source = FilmSource.RAW), video.copy(charging = false), video.copy(from = 0), video.copy(device = "x"))) assertEquals(video.print, v.print)
    }

    private fun heard(q: FilmQuestion) = FilmTalk.hear(key, FilmTalk.ask(key, q))
    private fun told(a: FilmAnswer) = FilmTalk.ask(key, FilmQuestion.Names).let { FilmTalk.read(key, it, FilmTalk.tell(key, it, a)) }

    @Test
    fun `questions and answers about videos arrive as they were said`() {
        val file = FilmVideo("e1", "DSC_0001.NEV", "ab", 9, listOf("drive" to "blob:1", "open" to "plain:x/y"))
        val job = FilmJob("m1", 5, "pp", true, file, charging = true)
        for (q in listOf(FilmQuestion.Names, FilmQuestion.Try(file, listOf(video.look), 320, true), FilmQuestion.Make(listOf(job, job.copy(raw = false, charging = false)), mapOf("pp" to video.recipe), true), FilmQuestion.Get("m1", 5, "pp", true)))
            assertEquals(q, heard(q))
        for (a in listOf(
            FilmAnswer.Names(listOf(FilmLookName("natural", "Natural"), FilmLookName("cube:aa", "Mine", mine = true, forLog = true)), true, awake = true), FilmAnswer.Fine, FilmAnswer.Sorry("no"),
            FilmAnswer.Made(FilmAnswer.Made.WORKING, 0.5, "Waiting for the charger"), FilmAnswer.Made(FilmAnswer.Made.READY, size = 9, sha = "ff"), FilmAnswer.Made(FilmAnswer.Made.FAILED, error = "why"),
        )) assertEquals(a, told(a))
        val t = assertIs<FilmAnswer.Tried>(told(FilmAnswer.Tried(listOf(byteArrayOf(1, 2), ByteArray(0)))))
        assertContentEquals(byteArrayOf(1, 2), t.pictures[0])
        assertEquals(0, t.pictures[1].size)
    }

    @Test
    fun `talk about videos isn't talk about photos`() {
        assertNull(LookTalk.hear(key, FilmTalk.ask(key, FilmQuestion.Names)))
        assertNull(FilmTalk.hear(key, LookTalk.ask(key, LookQuestion.Names)))
        assertNull(FilmTalk.hear(Key(ByteArray(32)), FilmTalk.ask(key, FilmQuestion.Names)))
    }

    @Test
    fun `a LightCraft from before understands the questions as they are sealed now`() {
        // the keys and names of the seal, as every LightCraft so far has them
        val sealed = LookTalk.ask(key, LookQuestion.Names)
        val k = javax.crypto.Mac.getInstance("HmacSHA256").run { init(javax.crypto.spec.SecretKeySpec(key.bytes, "HmacSHA256")); doFinal("shutterkeep looks".encodeToByteArray()) }
        val text = Gcm.open(k, sealed.copyOf(12), "shutterkeep looks 1 ask".encodeToByteArray(), sealed, 12, sealed.size - 12)
        assertEquals(LookQuestion.Names.toJson(), Json.parseToJsonElement(text!!.decodeToString()).jsonObject as JsonObject)
    }
}

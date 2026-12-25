package com.githin.nikontransfer.cloud

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class LookTalkTest {
    private val key = Key(ByteArray(32) { it.toByte() })
    private val other = Key(ByteArray(32) { 9 })
    private val look = ClientLook("Warm Film", """{"wb":{"temp":6900.0},"light":{"contrast":8.0}}""", 80)

    private fun heard(q: LookQuestion) = LookTalk.hear(key, LookTalk.ask(key, q))
    private fun told(a: LookAnswer): LookAnswer? = LookTalk.ask(key, LookQuestion.Names).let { LookTalk.read(key, it, LookTalk.tell(key, it, a)) }

    @Test
    fun `questions arrive as they were asked`() {
        val develop = LookQuestion.Develop(listOf(LookJob("p1", 5, "aa", "raw1", "jpg1"), LookJob("p2", 6, "aa", "jpg2")), mapOf("aa" to LookRecipe(look, 2048, 80), "bb" to LookRecipe(look, null, 92)), mobile = true)
        for (q in listOf(LookQuestion.Names, LookQuestion.Settings("lc.warm-film"), develop, LookQuestion.Get("p1", 5, "aa"))) assertEquals(q, heard(q))
        val t = assertIs<LookQuestion.Try>(heard(LookQuestion.Try(byteArrayOf(1, 2, 3), listOf("a", "b"), 5000, 50)))
        assertContentEquals(byteArrayOf(1, 2, 3), t.picture)
        assertEquals(listOf("a", "b"), t.ids)
        assertEquals(512 to 50, t.edge to t.amount)
    }

    @Test
    fun `answers arrive as they were given`() {
        val names = LookAnswer.Names(listOf(LookName("lc.a", "A", "Film", favorite = true, own = true), LookName("user.b", "B", "Mine")), more = 3)
        for (a in listOf(names, LookAnswer.Settings(look), LookAnswer.Fine, LookAnswer.Developed(LookAnswer.Developed.READY, 12, "ff"), LookAnswer.Developed(LookAnswer.Developed.FAILED, error = "why"), LookAnswer.Sorry("no")))
            assertEquals(a, told(a))
        assertContentEquals(byteArrayOf(7), assertIs<LookAnswer.Tried>(told(LookAnswer.Tried(mapOf("a" to byteArrayOf(7))))).pictures["a"])
    }

    @Test
    fun `another library, a changed byte and an old answer aren't understood`() {
        val q = LookTalk.ask(key, LookQuestion.Names)
        assertNull(LookTalk.hear(other, q))
        assertNull(LookTalk.hear(key, q.clone().also { it[20] = (it[20] + 1).toByte() }))
        assertNull(LookTalk.hear(key, ByteArray(5)))
        val a = LookTalk.tell(key, q, LookAnswer.Fine)
        assertEquals(LookAnswer.Fine, LookTalk.read(key, q, a))
        assertNull(LookTalk.read(other, q, a))
        // the same question asked again is another one: its answer can't be played back
        assertNull(LookTalk.read(key, LookTalk.ask(key, LookQuestion.Names), a))
        // and a question isn't taken for an answer
        assertNull(LookTalk.read(key, q, q))
    }

    @Test
    fun `a look is kept in the rolling album, and what changes a photo changes its print`() {
        val r = ClientRolling("d", true, 5, look = look)
        val a = ClientAlbum("k", 1, ClientSettings("n"), ClientStatus(ClientState.ACTIVE, 1), mapOf("p" to ClientPhoto("p", 2, "raw", rolled = 2, preset = r.lookPrint)), rolling = r)
        val b = ClientAlbum.decode(a.encode())!!
        assertEquals(r, b.rolling)
        assertEquals(r.lookPrint, b.photos["p"]!!.preset)
        assertEquals(r.lookPrint, r.copy(days = 7, paused = true, at = 9, look = look.copy(name = "Renamed")).lookPrint)
        val changed = listOf(r.copy(edge = 2048), r.copy(quality = 80), r.copy(mark = true), r.copy(look = look.copy(amount = 100)), r.copy(look = look.copy(settings = "{}")))
        changed.forEach { assertNotEquals(r.lookPrint, it.lookPrint) }
        assertNull(r.copy(look = null).lookPrint)
    }

    @Test
    fun `a photo to be developed isn't an edit an older LightCraft waits for`() {
        val r = ClientRolling("d", true, 5, look = look)
        val a = ClientAlbum("k", 1, ClientSettings("n"), ClientStatus(ClientState.ACTIVE, 1), mapOf("p" to ClientPhoto("p", 2, "raw", rolled = 2, preset = r.lookPrint)), rolling = r)
        assertEquals(false, a.waiting(a.photos["p"]!!))
        assertEquals(true, a.developing(a.photos["p"]!!))
        assertEquals(false, a.copy(failed = mapOf("p" to ClientMade("p", 2, error = "x"))).let { it.developing(it.photos["p"]!!) })
    }
}

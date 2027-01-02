package com.githin.nikontransfer.cloud

import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/**
 * Questions and answers between two of our apps on one phone ([LookTalk], [FilmTalk]), sealed with a
 * key made from the library's for talk about [about]: one app can't be taken for another, and one
 * kind of talk not for the other.
 */
internal class SealedTalk(about: String) {
    private val name = "shutterkeep $about"
    private val ask = "$name 1 ask".encodeToByteArray()
    private val tell = "$name 1 tell".encodeToByteArray()
    private val random = SecureRandom()

    private fun key(dataKey: Key): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(dataKey.bytes, "HmacSHA256"))
        doFinal(name.encodeToByteArray())
    }

    private fun seal(dataKey: Key, aad: ByteArray, body: JsonObject): ByteArray {
        val nonce = ByteArray(NONCE).also(random::nextBytes)
        return nonce + Gcm.seal(key(dataKey), nonce, aad, body.toString().encodeToByteArray())
    }

    private fun open(dataKey: Key, aad: ByteArray, sealed: ByteArray): JsonObject? {
        if (sealed.size < NONCE + Gcm.TAG_LEN) return null
        val text = Gcm.open(key(dataKey), sealed.copyOf(NONCE), aad, sealed, NONCE, sealed.size - NONCE)?.decodeToString() ?: return null
        return runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()
    }

    /** An answer belongs to its question: one kept from before doesn't pass for a new one. */
    private fun told(question: ByteArray) = tell + question.copyOf(NONCE)

    fun ask(dataKey: Key, q: JsonObject): ByteArray = seal(dataKey, ask, q)
    fun hear(dataKey: Key, sealed: ByteArray): JsonObject? = open(dataKey, ask, sealed)
    fun tell(dataKey: Key, question: ByteArray, a: JsonObject): ByteArray = seal(dataKey, told(question), a)
    fun read(dataKey: Key, question: ByteArray, sealed: ByteArray): JsonObject? = open(dataKey, told(question), sealed)

    private companion object {
        const val NONCE = 12
    }
}

package com.githin.nikontransfer.cloud

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * How much this device has downloaded from each account today, for services with a daily download
 * allowance (OpenDrive: about 50 GB a day). Days are UTC days. Each device counts its own reads;
 * another device's don't show here.
 *
 * Work marked as background ([background]) stops at [BACKGROUND_SHARE] of an account's limit, with
 * [CloudException.Transient], so viewing photos keeps the rest; it carries on the next day.
 * Reads you start yourself are never stopped here (the service may refuse them past its limit).
 */
class DownloadMeter(
    private val today: () -> LocalDate = { LocalDate.now(ZoneOffset.UTC) },
    /** Called (at most every [saveEveryMs]) with the counts to keep, as [toJson]. */
    private val save: (ByteArray) -> Unit = {},
    private val saveEveryMs: Long = 15_000,
) {
    private var day: LocalDate = today()
    private val counts = HashMap<String, Long>()
    private var lastSave = 0L
    private var dirty = false

    /** Each account's daily limit in bytes (absent: none). */
    @Volatile
    var limits: Map<String, Long> = emptyMap()

    private val inBackground = ThreadLocal.withInitial { false }

    /** Run [block] as background work on this thread: its reads stop near the limit. */
    fun <T> background(block: () -> T): T {
        val was = inBackground.get()
        inBackground.set(true)
        try {
            return block()
        } finally {
            inBackground.set(was)
        }
    }

    @Synchronized
    private fun roll() {
        val d = today()
        if (d != day) {
            day = d
            counts.clear()
            dirty = true
        }
    }

    /** Bytes downloaded from [account] today. */
    @Synchronized
    fun used(account: String): Long {
        roll()
        return counts[account] ?: 0L
    }

    /** Whether background reads from [account] wait for tomorrow now. */
    fun backgroundStopped(account: String): Boolean {
        val limit = limits[account] ?: return false
        return used(account) >= (limit * BACKGROUND_SHARE).toLong()
    }

    /** Before a read of [length] bytes from [account]: refused for background work past its share. */
    fun check(account: String, label: String, length: Long) {
        if (!inBackground.get()) return
        val limit = limits[account] ?: return
        if (used(account) + length > (limit * BACKGROUND_SHARE).toLong()) {
            throw CloudException.Transient("$label's daily download allowance is nearly used: background work carries on tomorrow")
        }
    }

    /** [bytes] were downloaded from [account]. */
    fun add(account: String, bytes: Long) {
        if (bytes <= 0) return
        val out: ByteArray?
        synchronized(this) {
            roll()
            counts[account] = (counts[account] ?: 0L) + bytes
            dirty = true
            val now = System.currentTimeMillis()
            out = if (now - lastSave >= saveEveryMs) {
                lastSave = now
                dirty = false
                toJsonLocked()
            } else {
                null
            }
        }
        out?.let { runCatching { save(it) } }
    }

    /** Keep the counts now if any changed since the last save. */
    fun flush() {
        val out = synchronized(this) {
            if (!dirty) return
            dirty = false
            lastSave = System.currentTimeMillis()
            toJsonLocked()
        }
        runCatching { save(out) }
    }

    /** The library is gone from this device: forget its accounts. */
    @Synchronized
    fun clear() {
        counts.clear()
        limits = emptyMap()
        dirty = false
    }

    @Synchronized
    fun toJson(): ByteArray = toJsonLocked()

    private fun toJsonLocked(): ByteArray = JsonObject(
        mapOf("day" to JsonPrimitive(day.toString()), "accounts" to JsonObject(counts.mapValues { JsonPrimitive(it.value) })),
    ).toString().toByteArray(Charsets.UTF_8)

    /** Take in counts kept earlier ([toJson]); ignored when they are of another day or unreadable. */
    @Synchronized
    fun load(json: ByteArray) {
        runCatching {
            val o = Json.parseToJsonElement(json.toString(Charsets.UTF_8)).jsonObject
            val d = LocalDate.parse(o["day"]!!.jsonPrimitive.content)
            roll()
            if (d != day) return
            for ((k, v) in o["accounts"]!!.jsonObject) {
                val n = v.jsonPrimitive.longOrNull ?: continue
                if (n > 0) counts[k] = maxOf(counts[k] ?: 0L, n)
            }
        }
    }

    companion object {
        /** Background work uses at most this share of a daily limit; the rest is kept for viewing. */
        const val BACKGROUND_SHARE = 0.9

        /** OpenDrive's daily download allowance, "50 GB" as Settings shows sizes. */
        const val OPENDRIVE_DAILY = 50L shl 30

        private val OPENDRIVE = Regex("(^|[/.])opendrive\\.com([/:]|$)", RegexOption.IGNORE_CASE)

        /** The daily download allowance a WebDAV service at [url] is known to have (OpenDrive's), null: none known. */
        fun knownAllowance(url: String): Long? = if (OPENDRIVE.containsMatchIn(url)) OPENDRIVE_DAILY else null
    }
}

/** [inner] with its downloads counted on [meter] as account [account] (named [label] in messages). */
class MeteredProvider(
    private val inner: Provider,
    private val account: String,
    private val label: String,
    private val meter: DownloadMeter,
) : Provider by inner {
    override fun get(remote: RemoteRef, maxLen: Long): ByteArray {
        meter.check(account, label, 0)
        return inner.get(remote, maxLen).also { meter.add(account, it.size.toLong()) }
    }

    override fun aboutToRead(bytes: Long) = meter.check(account, label, bytes)

    override fun getRange(remote: RemoteRef, offset: Long, length: Int, maxLen: Long): ByteArray {
        meter.check(account, label, length.toLong())
        return inner.getRange(remote, offset, length, maxLen).also { meter.add(account, it.size.toLong()) }
    }

    override fun readyPicture(remote: RemoteRef): ByteArray? {
        meter.check(account, label, 0)
        return inner.readyPicture(remote)?.also { meter.add(account, it.size.toLong()) }
    }
}

package ai.storyteller.lightcraft.search

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.math.sqrt

/**
 * What the model saw in the photos ([Vectors.ROW] for each), on this phone: one file that grows at
 * its end. Only each photo's place in it is in memory; a search reads through the file (75 MB for
 * 93,000 photos, which the system mostly keeps at hand). A photo is known by its file's content id.
 */
class SeenList(file: File) : AutoCloseable {
    private val raf = RandomAccessFile(file, "rw")
    private val channel: FileChannel = raf.channel
    private val places = HashMap<Long, Int>()

    /** Counts up with every change. */
    @Volatile var version = 0
        private set

    @Volatile var size = 0
        private set

    init {
        // (a row the phone stopped in the middle of is written over)
        val n = (channel.size() / LINE).toInt()
        val chunk = ByteBuffer.allocate(CHUNK * LINE)
        var i = 0
        while (i < n) {
            val rows = minOf(CHUNK, n - i)
            fill(chunk, i, rows)
            for (k in 0 until rows) places.putIfAbsent(chunk.getLong(k * LINE + 4), i + k)
            i += rows
        }
        size = n
    }

    private fun fill(into: ByteBuffer, row: Int, rows: Int) {
        into.clear().limit(rows * LINE)
        while (into.hasRemaining()) {
            val done = into.position().toLong()
            if (channel.read(into, row.toLong() * LINE + done) < 0) throw java.io.EOFException("the list of what is in the photos ends early")
        }
    }

    /** The row of the photo with content id [content]; −1: not looked at. */
    fun rowOf(content: String): Int = keyOf(content)?.let { synchronized(places) { places[it] } } ?: -1

    /** Add [rows] (content id and [Vectors.ROW] bytes); ones there already are left out. [from]: who has them already. */
    @Synchronized
    fun add(rows: List<Pair<String, ByteArray>>, from: From) {
        val new = LinkedHashMap<Long, Pair<String, ByteArray>>()
        for (r in rows) {
            val k = keyOf(r.first) ?: continue
            if (r.second.size == Vectors.ROW && synchronized(places) { k !in places }) new.putIfAbsent(k, r)
        }
        if (new.isEmpty()) return
        val out = ByteBuffer.allocate(new.size * LINE)
        for ((content, data) in new.values) {
            out.putInt(from.ordinal)
            for (i in 0 until 32) out.put(content.substring(2 * i, 2 * i + 2).toInt(16).toByte())
            out.put(data)
        }
        out.flip()
        val at = size
        // (one call after the other: the place in the buffer moves with what was written)
        while (out.hasRemaining()) {
            val done = out.position().toLong()
            channel.write(out, at.toLong() * LINE + done)
        }
        synchronized(places) { new.keys.forEachIndexed { i, k -> places[k] = at + i } }
        size = at + new.size
        version++
    }

    /** Rows seen here that the library doesn't have yet, at most [most]: content id, row and place. */
    fun toShare(most: Int): List<Triple<String, ByteArray, Int>> {
        val out = ArrayList<Triple<String, ByteArray, Int>>()
        each { chunk, first, rows ->
            for (k in 0 until rows) if (out.size < most && chunk.getInt(k * LINE) == From.HERE.ordinal) {
                val content = (0 until 32).joinToString("") { "%02x".format(chunk.get(k * LINE + 4 + it)) }
                val data = ByteArray(Vectors.ROW) { chunk.get(k * LINE + KEY + it) }
                out += Triple(content, data, first + k)
            }
        }
        return out
    }

    @Synchronized
    fun shared(rows: List<Int>) {
        val one = ByteBuffer.allocate(4)
        for (r in rows) {
            one.clear()
            one.putInt(From.LIBRARY.ordinal).flip()
            channel.write(one, r.toLong() * LINE)
        }
    }

    fun vector(row: Int): FloatArray {
        val b = ByteBuffer.allocate(LINE)
        fill(b, row, 1)
        return Vectors.ofRow(b.array().copyOfRange(KEY, LINE))
    }

    /** How well each row fits [to], from −1 to 1. */
    fun fits(to: FloatArray, threads: Int = 4): FloatArray {
        val n = size
        val out = FloatArray(n)
        // whole numbers all the way: several times faster, and finer than a row is
        val top = to.maxOf { kotlin.math.abs(it) }.coerceAtLeast(1e-9f)
        val q = IntArray(Vectors.SIZE) { (to[it] / top * 2047f).toInt() }
        val next = AtomicInteger()
        var failed: Throwable? = null
        List(threads.coerceIn(1, 8)) {
            thread(name = "search-$it") {
                val chunk = ByteBuffer.allocate(CHUNK * LINE)
                val b = chunk.array()
                try {
                    while (true) {
                        val first = next.getAndAdd(CHUNK)
                        if (first >= n) break
                        val rows = minOf(CHUNK, n - first)
                        fill(chunk, first, rows)
                        for (k in 0 until rows) {
                            val at = k * LINE + KEY
                            var s = 0
                            for (i in 0 until Vectors.SIZE) s += q[i] * b[at + 4 + i]
                            out[first + k] = s * chunk.getFloat(at) * top / 2047f
                        }
                    }
                } catch (e: Throwable) {
                    failed = e
                }
            }
        }.forEach { it.join() }
        failed?.let { throw it }
        return out
    }

    private fun each(what: (ByteBuffer, Int, Int) -> Unit) {
        val chunk = ByteBuffer.allocate(CHUNK * LINE)
        val n = size
        var i = 0
        while (i < n) {
            val rows = minOf(CHUNK, n - i)
            fill(chunk, i, rows)
            what(chunk, i, rows)
            i += rows
        }
    }

    override fun close() = raf.close()

    /** Who has a row: only this phone, the library too, or it is of a photo the library doesn't have. */
    enum class From { HERE, LIBRARY, ONLY_HERE }

    companion object {
        private const val KEY = 4 + 32
        private const val LINE = KEY + Vectors.ROW
        private const val CHUNK = 256

        /** The start of a content id, enough to tell photos apart. */
        private fun keyOf(content: String): Long? = if (content.length != 64) null else runCatching { java.lang.Long.parseUnsignedLong(content.substring(0, 16), 16) }.getOrNull()

        fun meanAndSpread(of: FloatArray): Pair<Float, Float> {
            if (of.isEmpty()) return 0f to 0f
            var s = 0.0
            var q = 0.0
            for (x in of) {
                s += x
                q += x.toDouble() * x
            }
            val m = s / of.size
            return m.toFloat() to sqrt((q / of.size - m * m).coerceAtLeast(0.0)).toFloat()
        }
    }
}

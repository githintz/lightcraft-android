package ai.storyteller.lightcraft.search

import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.util.Locale
import java.util.zip.InflaterInputStream

/**
 * The pieces the search model reads words as (256,000 of them, `search-pieces.bin`, made by
 * `tools/search-model/make.py` in Shutterkeep's repository), and a text split into them as the
 * model's own tokenizer does: from single letters, the two neighbours that make the piece with the
 * lowest number are joined, again and again. Kept as bytes and one table: about 5 MB.
 */
class WordPieces private constructor(private val bytes: ByteArray, private val starts: IntArray) {
    private val table = IntArray(Integer.highestOneBit(starts.size) * 4)

    init {
        for (i in 0 until starts.size - 1) {
            var at = slot(bytes, starts[i], starts[i + 1])
            while (table[at] != 0) at = (at + 1) and (table.size - 1)
            table[at] = i + 1
        }
    }

    private fun slot(b: ByteArray, from: Int, to: Int): Int {
        var h = -2128831035
        for (i in from until to) h = (h xor b[i].toInt()) * 16777619
        return (h xor (h ushr 15)) and (table.size - 1)
    }

    /** The number of the piece [b] holds from [from] until [to]; −1: there is none. */
    private fun number(b: ByteArray, from: Int, to: Int): Int {
        var at = slot(b, from, to)
        while (true) {
            val i = table[at] - 1
            if (i < 0) return -1
            if (starts[i + 1] - starts[i] == to - from && (0 until to - from).all { bytes[starts[i] + it] == b[from + it] }) return i
            at = (at + 1) and (table.size - 1)
        }
    }

    /** [text] as the numbers of its pieces, with the end mark. */
    fun read(text: String): IntArray {
        val b = text.lowercase(Locale.ROOT).replace(' ', '▁').toByteArray()
        // each piece's number and where it is in [b]; a byte no piece has stands for itself and joins nothing
        val ids = ArrayList<Int>()
        val from = ArrayList<Int>()
        val to = ArrayList<Int>()
        var i = 0
        while (i < b.size) {
            val lead = b[i].toInt() and 0xff
            val end = (i + if (lead < 0x80) 1 else if (lead < 0xe0) 2 else if (lead < 0xf0) 3 else 4).coerceAtMost(b.size)
            val n = number(b, i, end)
            if (n >= 0) {
                ids += n
                from += i
                to += end
            } else for (k in i until end) {
                val raw = "<0x%02X>".format(Locale.ROOT, b[k].toInt() and 0xff).toByteArray()
                ids += number(raw, 0, raw.size).coerceAtLeast(0)
                from += -1
                to += -1
            }
            i = end
        }
        while (true) {
            var best = Int.MAX_VALUE
            var at = -1
            for (k in 0 until ids.size - 1) {
                if (from[k] < 0 || from[k + 1] < 0) continue
                val n = number(b, from[k], to[k + 1])
                if (n in 0 until best) {
                    best = n
                    at = k
                }
            }
            if (at < 0) break
            ids[at] = best
            to[at] = to[at + 1]
            ids.removeAt(at + 1)
            from.removeAt(at + 1)
            to.removeAt(at + 1)
        }
        return (ids + END).toIntArray()
    }

    /** [read] as the model takes it: [LENGTH] numbers, what is left filled with nothing. */
    fun input(text: String): LongArray {
        val ids = read(text)
        val out = LongArray(LENGTH)
        val n = minOf(ids.size, LENGTH)
        for (i in 0 until n) out[i] = ids[i].toLong()
        if (ids.size > LENGTH) out[LENGTH - 1] = END.toLong()
        return out
    }

    companion object {
        const val LENGTH = 64
        private const val END = 1
        private const val MOST = 1_000_000

        fun load(file: InputStream): WordPieces = DataInputStream(InflaterInputStream(file).buffered(1 shl 16)).use { d ->
            val magic = ByteArray(6).also(d::readFully)
            if (!magic.contentEquals("LCWL1\n".toByteArray())) throw IOException("not a list of word pieces")
            val n = d.readInt()
            if (n !in 1..MOST) throw IOException("not a list of word pieces")
            val starts = IntArray(n + 1)
            var bytes = ByteArray(n * 8)
            for (i in 0 until n) {
                val len = d.readUnsignedByte()
                if (starts[i] + len > bytes.size) bytes = bytes.copyOf(bytes.size * 2)
                d.readFully(bytes, starts[i], len)
                starts[i + 1] = starts[i] + len
            }
            WordPieces(bytes.copyOf(starts[n]), starts)
        }
    }
}

package ai.storyteller.lightcraft.shutterkeep

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.time.LocalDate
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * The trips and day albums as last made ([SkAlbums]), kept on the phone so the albums menu shows
 * them at once when LightCraft starts; they are made again from the library in the background.
 */
object KeptAlbums {
    private const val MAGIC = 0x4C434B41 // "LCKA"
    private const val VERSION = 3

    fun write(file: File, a: SkAlbums) {
        file.parentFile?.mkdirs()
        val part = File(file.path + ".part")
        DataOutputStream(BufferedOutputStream(GZIPOutputStream(part.outputStream(), 1 shl 16), 1 shl 16)).use { out ->
            out.writeInt(MAGIC)
            out.writeInt(VERSION)
            out.writeLong(a.made)
            // each day once; trips and years name them by index
            val days = a.years.flatMap { it.days }
            val index = HashMap<String, Int>(days.size * 2)
            out.writeInt(days.size)
            days.forEachIndexed { i, d ->
                index[d.album] = i
                writeDay(out, d)
            }
            out.writeInt(a.years.size)
            for (y in a.years) {
                out.writeInt(y.year ?: NO_YEAR)
                out.writeInt(y.days.size)
                for (d in y.days) out.writeInt(index.getValue(d.album))
            }
            out.writeInt(a.trips.size)
            for (t in a.trips) {
                out.writeUTF(t.id)
                out.writeUTF(t.name)
                out.writeBoolean(t.growing)
                out.writeInt(t.days.size)
                for (d in t.days) {
                    val i = index[d.album]
                    out.writeInt(i ?: -1)
                    if (i == null) writeDay(out, d)
                }
            }
            out.writeInt(a.sessions.size)
            for (s in a.sessions) {
                out.writeUTF(s.id.take(4000))
                out.writeUTF(s.name.take(4000))
                out.writeLong(s.day?.toEpochDay() ?: Long.MIN_VALUE)
                out.writeInt(s.state.ordinal)
                out.writeInt(s.groups.size)
                for (g in s.groups) {
                    out.writeUTF(g.name.take(4000))
                    out.writeInt(g.photos.size)
                    for (p in g.photos) out.writeLong(p)
                }
            }
        }
        if (!part.renameTo(file)) part.delete()
    }

    fun read(file: File): SkAlbums? {
        if (!file.isFile) return null
        return runCatching {
            DataInputStream(BufferedInputStream(GZIPInputStream(file.inputStream(), 1 shl 16), 1 shl 16)).use { inp ->
                if (inp.readInt() != MAGIC || inp.readInt() != VERSION) return null
                val made = inp.readLong()
                val days = List(inp.readInt()) { readDay(inp) }
                val years = List(inp.readInt()) {
                    val year = inp.readInt().takeIf { it != NO_YEAR }
                    SkYear(year, List(inp.readInt()) { days[inp.readInt()] })
                }
                val trips = List(inp.readInt()) {
                    val id = inp.readUTF()
                    val name = inp.readUTF()
                    val growing = inp.readBoolean()
                    val tripDays = List(inp.readInt()) { inp.readInt().let { i -> if (i >= 0) days[i] else readDay(inp) } }
                    SkTrip(id, name, tripDays, growing)
                }
                val sessions = List(inp.readInt()) {
                    val id = inp.readUTF()
                    val name = inp.readUTF()
                    val day = inp.readLong().takeIf { it != Long.MIN_VALUE }?.let { LocalDate.ofEpochDay(it) }
                    val state = AstroState.entries[inp.readInt()]
                    SkSession(id, name, day, state, List(inp.readInt()) { SkGroup(inp.readUTF(), LongArray(inp.readInt()) { inp.readLong() }.asList()) })
                }
                SkAlbums(trips, years, made, sessions)
            }
        }.getOrNull()
    }

    private fun writeDay(out: DataOutputStream, d: SkDay) {
        out.writeUTF(d.album)
        out.writeUTF(d.label.take(4000))
        out.writeLong(d.day?.toEpochDay() ?: Long.MIN_VALUE)
        out.writeInt(d.photos.size)
        for (p in d.photos) out.writeLong(p)
    }

    private fun readDay(inp: DataInputStream): SkDay {
        val album = inp.readUTF()
        val label = inp.readUTF()
        val day = inp.readLong().takeIf { it != Long.MIN_VALUE }?.let { LocalDate.ofEpochDay(it) }
        val photos = LongArray(inp.readInt()) { inp.readLong() }.asList()
        return SkDay(album, label, day, photos)
    }

    private const val NO_YEAR = Int.MIN_VALUE
}

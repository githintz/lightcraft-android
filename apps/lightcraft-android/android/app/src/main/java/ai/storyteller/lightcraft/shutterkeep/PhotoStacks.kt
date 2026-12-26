package ai.storyteller.lightcraft.shutterkeep

import ai.storyteller.lightcraft.core.PhotoInfo
import com.githin.nikontransfer.cloud.MediaItem
import com.githin.nikontransfer.cloud.MediaKind
import com.githin.nikontransfer.cloud.MergeDecision
import com.githin.nikontransfer.cloud.MergeKind
import com.githin.nikontransfer.cloud.MergeState
import com.githin.nikontransfer.cloud.MergeWork
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** A camera's RAW and the JPEG (or HEIF) it saved with it: LightCraft's ids of both. */
data class StackPair(val raw: Long, val jpeg: Long, val heif: Boolean = false) {
    val label: String get() = if (heif) "HEIF" else "JPG"
}

/** An HDR or panorama merged for Shutterkeep, and the photos it was made from (LightCraft's ids, in the order they were taken). */
data class StackMerge(
    val photo: Long,
    val shots: List<Long>,
    val hdr: Boolean,
    /** How many photos it was made from, also ones no longer here. */
    val count: Int,
    /** Where it was merged, and what the merge says about itself. */
    val device: String = "",
    val note: String = "",
) {
    val kind: String get() = if (hdr) "HDR" else "Panorama"
}

/**
 * Photos of the Shutterkeep library that belong together, shown as one, as Shutterkeep does
 * (its `RawPairs` and `MergeStacks`): a RAW and the camera's JPEG of it, and a merged HDR or
 * panorama in the place of its shots. Here a pair's RAW stands for it (this is the editor), unless
 * only the JPEG was edited. Nothing in LightCraft's library changes: only what the grid shows.
 */
class PhotoStacks(val pairs: List<StackPair>, val merges: List<StackMerge>) {
    /** What a grid shows of a list: [items], what each stack's tile says ([badges]), and the tile a photo is folded under ([under]). */
    class Shown(val items: List<PhotoInfo>, val badges: Map<ULong, String>, val under: Map<ULong, ULong>)

    private val partner = HashMap<Long, Long>(pairs.size * 4).also { m -> pairs.forEach { m[it.raw] = it.jpeg; m[it.jpeg] = it.raw } }
    private val pairOf = HashMap<Long, StackPair>(pairs.size * 2).also { m -> pairs.forEach { m[it.raw] = it } }
    private val mergeOf = merges.associateBy { it.photo }
    private val shotOf = HashMap<Long, StackMerge>().also { m -> merges.forEach { s -> s.shots.forEach { m[it] = s } } }

    val isEmpty: Boolean get() = pairs.isEmpty() && merges.isEmpty()

    /** The other file of [photo]'s RAW+JPG pair. */
    fun partnerOf(photo: Long): Long? = partner[photo]

    /** The pair [photo] is in. */
    fun pairOf(photo: Long): StackPair? = pairOf[photo] ?: partner[photo]?.let { pairOf[it] }

    /** The merge [photo] is, or was made into (its pair's other file too). */
    fun mergeOf(photo: Long): StackMerge? = mergeOf[photo] ?: shotOf[photo] ?: partner[photo]?.let { shotOf[it] }

    /** The photos folded under another when all of them are shown. */
    val folded: Set<Long> by lazy {
        HashSet<Long>(pairs.size + merges.size * 4).also { s ->
            pairs.forEach { s += it.jpeg }
            merges.forEach { m -> m.shots.forEach { shot -> s += shot; partner[shot]?.let { s += it } } }
        }
    }

    /**
     * [list], in its order, with what belongs together as one. Files the list leaves out (a filter)
     * leave the rest as they are. [byCapture]: the list goes by the time taken, so a merge stands
     * where its shots were; in any other order by what it says of itself.
     */
    fun arrange(list: List<PhotoInfo>, byCapture: Boolean = true): Shown {
        if (isEmpty || list.isEmpty()) return Shown(list, emptyMap(), emptyMap())
        val at = HashMap<Long, Int>()
        list.forEachIndexed { i, p -> p.id.toLong().let { if (it in partner || it in mergeOf || it in shotOf) at[it] = i } }
        if (at.isEmpty()) return Shown(list, emptyMap(), emptyMap())
        val lead = HashMap<Int, PhotoInfo>()
        val hidden = HashSet<Int>()
        val badges = HashMap<ULong, String>()
        val under = HashMap<ULong, ULong>()
        // (only what this list holds: a day of a trip is short, the library's pairs are many)
        for (m in at.keys.mapNotNull { mergeOf[it] }) {
            val own = at[m.photo] ?: continue
            badges[list[own].id] = "${if (m.hdr) "HDR" else "PANORAMA"} ⧉ ${m.count}"
            val shots = m.shots.flatMap { listOfNotNull(it, partner[it]) }.mapNotNull { at[it] }.filter { it !in hidden }
            // its shots are gone from here (deleted, in another album): it stays where it is
            if (shots.isEmpty()) continue
            val place = if (byCapture) shots.min() else own
            hidden += own
            for (i in shots) {
                hidden += i
                under[list[i].id] = list[own].id
            }
            // (a merged file's own date isn't known until it is read: it would stand far from its shots)
            lead[place] = list[own].copy(captured = list[shots.min()].captured ?: list[own].captured)
        }
        for (p in at.keys.mapNotNull { pairOf[it] }) {
            val raw = at[p.raw]?.takeIf { it !in hidden } ?: continue
            val jpeg = at[p.jpeg]?.takeIf { it !in hidden } ?: continue
            val (shown, other) = if (list[jpeg].edited && !list[raw].edited) jpeg to raw else raw to jpeg
            hidden += raw
            hidden += jpeg
            lead[if (byCapture) minOf(raw, jpeg) else shown] = list[shown]
            under[list[other].id] = list[shown].id
            badges[list[shown].id] = "RAW+${p.label}"
        }
        if (lead.isEmpty()) return Shown(list, badges, under)
        val out = ArrayList<PhotoInfo>(list.size)
        list.forEachIndexed { i, p -> lead[i]?.let { out += it } ?: run { if (i !in hidden) out += p } }
        return Shown(out, badges, under)
    }

    override fun equals(other: Any?) = other is PhotoStacks && pairs == other.pairs && merges == other.merges
    override fun hashCode() = 31 * pairs.hashCode() + merges.hashCode()

    companion object {
        val NONE = PhotoStacks(emptyList(), emptyList())

        private val CAMERA_JPEG = setOf("jpg", "jpeg", "heic", "heif")
        private val TIFF = setOf("tif", "tiff")

        /**
         * From the library's photos ([items], those LightCraft shows), its merges ([merged]) and the
         * LightCraft photo of each library entry ([photoOf]; null: not in LightCraft). A pair is one
         * RAW and one JPEG of the same name in the same album, as Shutterkeep pairs them.
         */
        fun of(items: List<MediaItem>, merged: MergeState, photoOf: (String) -> Long?): PhotoStacks {
            val groups = HashMap<Pair<String, String>, MutableList<MediaItem>>()
            for (m in items) if (isRaw(m) || isJpeg(m)) groups.getOrPut(m.album to m.name.substringBeforeLast('.').lowercase()) { ArrayList(2) } += m
            val pairs = groups.values.mapNotNull { g ->
                if (g.size != 2) return@mapNotNull null
                val raw = g.singleOrNull(::isRaw) ?: return@mapNotNull null
                val jpeg = g.singleOrNull(::isJpeg) ?: return@mapNotNull null
                StackPair(photoOf(raw.id) ?: return@mapNotNull null, photoOf(jpeg.id) ?: return@mapNotNull null, extension(jpeg) !in setOf("jpg", "jpeg"))
            }.sortedBy { it.raw }
            val taken = HashSet<Long>()
            val merges = merged.sets.toSortedMap().values.mapNotNull { s ->
                if (s.decision == MergeDecision.SKIP || s.work != MergeWork.DONE) return@mapNotNull null
                val photo = s.result?.let(photoOf) ?: return@mapNotNull null
                // (a photo stands under one merge only)
                val shots = s.used.mapNotNull(photoOf).filter { it != photo && taken.add(it) }
                StackMerge(photo, shots, s.kind == MergeKind.HDR, s.used.size, s.workDeviceName, s.note.orEmpty())
            }
            return if (pairs.isEmpty() && merges.isEmpty()) NONE else PhotoStacks(pairs, merges)
        }

        private fun extension(m: MediaItem) = MediaKind.extension(m.name).lowercase()
        private fun isRaw(m: MediaItem) = m.kind == MediaKind.RAW && extension(m) !in TIFF
        private fun isJpeg(m: MediaItem) = m.kind == MediaKind.PHOTO && extension(m) in CAMERA_JPEG

        private const val MAGIC = 0x4C435354 // "LCST"
        private const val VERSION = 1

        /** Kept on the phone, so the grid is stacked from the moment LightCraft starts. */
        fun write(file: File, s: PhotoStacks) {
            file.parentFile?.mkdirs()
            val part = File(file.path + ".part")
            DataOutputStream(BufferedOutputStream(GZIPOutputStream(part.outputStream(), 1 shl 16), 1 shl 16)).use { out ->
                out.writeInt(MAGIC)
                out.writeInt(VERSION)
                out.writeInt(s.pairs.size)
                for (p in s.pairs) {
                    out.writeLong(p.raw)
                    out.writeLong(p.jpeg)
                    out.writeBoolean(p.heif)
                }
                out.writeInt(s.merges.size)
                for (m in s.merges) {
                    out.writeLong(m.photo)
                    out.writeBoolean(m.hdr)
                    out.writeInt(m.count)
                    out.writeUTF(m.device.take(200))
                    out.writeUTF(m.note.take(1000))
                    out.writeInt(m.shots.size)
                    m.shots.forEach(out::writeLong)
                }
            }
            if (!part.renameTo(file)) part.delete()
        }

        fun read(file: File): PhotoStacks? {
            if (!file.isFile) return null
            return runCatching {
                DataInputStream(BufferedInputStream(GZIPInputStream(file.inputStream(), 1 shl 16), 1 shl 16)).use { inp ->
                    if (inp.readInt() != MAGIC || inp.readInt() != VERSION) return null
                    val pairs = List(inp.readInt()) { StackPair(inp.readLong(), inp.readLong(), inp.readBoolean()) }
                    val merges = List(inp.readInt()) {
                        val photo = inp.readLong()
                        val hdr = inp.readBoolean()
                        val count = inp.readInt()
                        val device = inp.readUTF()
                        val note = inp.readUTF()
                        StackMerge(photo, List(inp.readInt()) { inp.readLong() }, hdr, count, device, note)
                    }
                    PhotoStacks(pairs, merges)
                }
            }.getOrNull()
        }
    }
}

package ai.storyteller.lightcraft.ui

import ai.storyteller.lightcraft.core.PhotoInfo
import ai.storyteller.lightcraft.search.Limits
import ai.storyteller.lightcraft.shutterkeep.SkAlbums
import ai.storyteller.lightcraft.shutterkeep.SkTrip

/** Puts what a search found under its headings: what fits, what fits only partly, or the nearest there is. */
object FoundPlan {
    const val GOOD = "found:good"
    const val LESS = "found:less"
    const val NEAR = "found:near"
    const val NAMED = "found:named"
    const val ALL = "found:all"
    const val SAME = "found:same"
    const val KIND = "found:kind"

    /** How many are shown when nothing fits well. */
    private const val NEAREST = 12

    /** How well each photo fits (null: not looked at yet), with the mean and spread of all photos. */
    class Fits(val mean: Float, val spread: Float, val of: (ULong) -> Float?)

    /** Each tile of [base] with how well it fits: a stack as well as the best photo in it. */
    private fun scored(base: LibraryGrid, fits: Fits): List<Pair<PhotoInfo, Float>> {
        val best = HashMap<ULong, Float>()
        for ((photo, over) in base.under) {
            val f = fits.of(photo) ?: continue
            val tile = base.under[over] ?: over
            best.merge(tile, f, ::maxOf)
        }
        return base.photos.mapNotNull { p ->
            val own = fits.of(p.id)
            val inside = best[p.id]
            (if (own == null) inside else if (inside == null) own else maxOf(own, inside))?.let { p to it }
        }.sortedByDescending { it.second }
    }

    private fun grid(base: LibraryGrid, sections: List<GridSection>) =
        LibraryGrid(base.of, sections.flatMap { it.photos }, sections, base.badges, base.under, base.marks, base.counts, base.pending)

    private fun newest(list: List<PhotoInfo>) = list.sortedByDescending { it.captured.orEmpty() }
    private fun section(key: String, title: String, photos: List<PhotoInfo>, sub: String? = null) = GridSection(key, title, sub, photos)

    /**
     * Photos for words: [base] is what they are looked for in (filtered, in no order that matters).
     * [named]: photos whose file is called that; [fits] null: only those can be found now.
     */
    fun words(base: LibraryGrid, words: String, fits: Fits?, named: Set<ULong>, newestFirst: Boolean): LibraryGrid {
        val called = if (named.isEmpty()) emptyList() else base.photos.filter { it.id in named }
        val sections = ArrayList<GridSection>()
        if (called.isNotEmpty()) sections += section(NAMED, "Called “$words”", newest(called))
        if (fits != null) {
            val all = scored(base, fits)
            val limits = Limits.words(all.firstOrNull()?.second ?: 0f, fits.mean, fits.spread)
            val good = all.takeWhile { it.second >= limits.good }.take(Limits.MOST)
            val less = all.drop(good.size).takeWhile { it.second >= limits.less }.take(Limits.MOST)
            fun order(l: List<Pair<PhotoInfo, Float>>) = l.map { it.first }.let { if (newestFirst) newest(it) else it }
            if (good.isNotEmpty()) {
                sections += section(GOOD, "Looks like this", order(good))
                if (less.isNotEmpty()) sections += section(LESS, "Less sure", order(less), "They may fit only partly")
            } else if (called.isEmpty() && all.isNotEmpty()) {
                sections += section(NEAR, "The nearest there is", all.take(NEAREST).map { it.first })
            }
        }
        return grid(base, sections)
    }

    /** Without words: everything that passes, newest first. */
    fun all(base: LibraryGrid): LibraryGrid =
        grid(base, if (base.photos.isEmpty()) emptyList() else listOf(section(ALL, LibraryPlan.photoCount(base.photos.size), newest(base.photos))))

    /** Photos like the one whose tile is [source]. */
    fun alike(base: LibraryGrid, source: ULong, fits: Fits): LibraryGrid {
        val all = scored(base, fits).filter { it.first.id != source }
        val same = all.takeWhile { it.second >= Limits.PHOTO.good }.take(Limits.MOST_ALIKE)
        val kind = all.drop(same.size).takeWhile { it.second >= Limits.PHOTO.less }.take(Limits.MOST_ALIKE)
        return grid(
            base,
            listOfNotNull(
                same.takeIf { it.isNotEmpty() }?.let { l -> section(SAME, "Nearly the same", l.map { it.first }) },
                kind.takeIf { it.isNotEmpty() }?.let { l -> section(KIND, "Same kind of picture", l.map { it.first }) },
                // (nothing like it: the nearest, so the page isn't empty)
                if (same.isEmpty() && kind.isEmpty() && all.isNotEmpty()) section(NEAR, "The nearest there is", all.take(NEAREST).map { it.first }) else null,
            ),
        )
    }

    /** The trips the photos of [grid] are from, with how many: most first. */
    fun trips(grid: LibraryGrid, albums: SkAlbums?): List<Pair<SkTrip, Int>> {
        if (albums == null || grid.photos.isEmpty()) return emptyList()
        val shown = grid.photos.mapTo(HashSet()) { it.id }
        return albums.trips.mapNotNull { t ->
            val tiles = HashSet<ULong>()
            for (d in t.days) for (id in d.photos) {
                val p = id.toULong()
                val tile = grid.under[p]?.let { grid.under[it] ?: it } ?: p
                if (tile in shown) tiles += tile
            }
            if (tiles.isEmpty()) null else t to tiles.size
        }.sortedByDescending { it.second }
    }
}

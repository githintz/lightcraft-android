package ai.storyteller.lightcraft.ui

import ai.storyteller.lightcraft.core.FoundStays
import ai.storyteller.lightcraft.core.FoundThing

/** What Remove can look for by itself. */
enum class FindKind(val button: String, private val one: String, private val many: String) {
    PEOPLE("People", "person", "people"),
    LINES("Power lines", "line", "lines"),
    ;

    fun count(n: Int) = "$n ${if (n == 1) one else many}"

    val looking: String get() = if (this == PEOPLE) "Looking for people" else "Looking for power lines"
    val none: String get() = if (this == PEOPLE) "No people found" else "No power lines found"
    val noneHint: String get() = if (this == PEOPLE) "If you see someone, tap or circle them." else "If you see one, stroke along it."
    val nobody: String get() = if (this == PEOPLE) "Nobody chosen" else "No line chosen"
}

/** One of the things found: where its tick stands (0–1). */
class FoundOne(val thing: FoundThing, width: Int, height: Int) {
    val at: Pair<Double, Double> = middle(thing).let { (x, y) -> (thing.x.toInt() + x + 0.5) / width to (thing.y.toInt() + y + 0.5) / height }

    val stays: FoundStays? get() = thing.stays

    internal val size: Int = thing.on.count { it.toInt() != 0 }

    private companion object {
        /** The place of [t] nearest to the middle of what it covers: on it, also on a line that sags. */
        fun middle(t: FoundThing): Pair<Int, Int> {
            val w = t.width.toInt()
            var n = 0L
            var (sx, sy) = 0L to 0L
            t.on.forEachIndexed { i, v -> if (v.toInt() != 0) { n++; sx += i % w; sy += i / w } }
            if (n == 0L) return 0 to 0
            val (mx, my) = (sx / n).toInt() to (sy / n).toInt()
            var best = 0
            var far = Int.MAX_VALUE
            t.on.forEachIndexed { i, v ->
                if (v.toInt() != 0) {
                    val (dx, dy) = i % w - mx to i / w - my
                    val d = dx * dx + dy * dy
                    if (d < far) { far = d; best = i }
                }
            }
            return best % w to best / w
        }
    }
}

/**
 * What was found on a photo and which of it goes, over [width] × [height] places of the photo as the
 * editor shows it. What was painted or rubbed out stays so when a tick is changed. Never changed:
 * each step makes a new one.
 */
class RemovePlan private constructor(val kind: FindKind, val width: Int, val height: Int, val things: List<FoundOne>, val on: Set<Int>, private val brushed: ByteArray?) {
    constructor(kind: FindKind, width: Int, height: Int, found: List<FoundThing>) :
        this(kind, width, height, found.map { FoundOne(it, width, height) }, found.indices.filter { found[it].stays == null }.toSet(), null)

    val all: Boolean get() = on.size == things.size

    /** The tick of thing [i], changed. */
    fun toggled(i: Int) = with(if (i in on) on - i else on + i)

    fun allOrNone() = with(if (all) emptySet() else things.indices.toSet())

    private fun with(on: Set<Int>) = RemovePlan(kind, width, height, things, on, brushed)

    /** A stroke of the brush: adds to what goes, or takes from it. */
    fun painted(path: List<Pair<Double, Double>>, radius: Double, rub: Boolean): RemovePlan {
        val stroke = ObjectArea(width, height, ByteArray(width * height)).painted(path, radius, rub = false).on
        val was = brushed
        val now = ByteArray(width * height) { i -> if (stroke[i].toInt() != 0) (if (rub) RUBBED else PAINTED) else was?.get(i) ?: 0 }
        return RemovePlan(kind, width, height, things, on, now)
    }

    /** What goes: the ticked things without what lies in front of them and stays, and what was painted. */
    fun area(): ObjectArea {
        val out = ByteArray(width * height)
        fun put(i: Int, v: Byte) {
            val t = things[i].thing
            val w = t.width.toInt()
            t.on.forEachIndexed { j, o -> if (o.toInt() != 0) out[(t.y.toInt() + j / w) * width + t.x.toInt() + j % w] = v }
        }
        on.forEach { put(it, -1) }
        things.indices.filter { it !in on }.forEach { put(it, 0) }
        // (where a wire in the sky meets its piece over a roof, both hold the seam: whichever goes takes it)
        on.filter { things[it].thing.sky }.forEach { put(it, -1) }
        brushed?.forEachIndexed { i, v -> if (v == PAINTED) out[i] = -1 else if (v == RUBBED) out[i] = 0 }
        return ObjectArea(width, height, out)
    }

    /** The thing lying at [p] (0–1), the smallest of several. */
    fun thingAt(p: Pair<Double, Double>): Int? {
        val (x, y) = (p.first * width).toInt() to (p.second * height).toInt()
        fun holds(t: FoundThing): Boolean {
            val (i, j) = x - t.x.toInt() to y - t.y.toInt()
            return i in 0 until t.width.toInt() && j in 0 until t.height.toInt() && t.on[j * t.width.toInt() + i].toInt() != 0
        }
        return things.indices.filter { holds(things[it].thing) }.minByOrNull { things[it].size }
    }

    /** The ticked things. */
    fun chosen(): List<FoundThing> = on.sorted().map { things[it].thing }

    /** Something painted, with nothing ticked: that goes too. */
    val onlyPainted: Boolean get() = on.isEmpty() && brushed?.any { it == PAINTED } == true

    /** One of the things that go is so large that it is drawn soft (many small ones are not). */
    val big: Boolean get() = on.any { i -> things[i].size > AreaShape.BIG * width * height }

    val hint: String
        get() {
            val stay = things.indices.filter { it !in on }.mapNotNull { things[it].stays }
            return when {
                FoundStays.SUBJECT in stay && on.isEmpty() -> "This looks like your subject, so nobody is ticked. Tap the ring to choose them anyway."
                FoundStays.SUBJECT in stay -> "Your subject starts without a tick. Red goes, with their shadow and bicycle."
                FoundStays.VEHICLE in stay -> "Someone in a car starts without a tick, or the car would drive by itself."
                FoundStays.COVERING in stay && on.isEmpty() -> "None of these is surely a power line. Tap a ring to take one along."
                FoundStays.COVERING in stay -> "Red goes. A line without a tick may be something else: tap its ring to take it along."
                kind == FindKind.LINES -> "Red goes. Tap a tick to keep a line."
                else -> "Red goes, with their shadow and bicycle. Tap a tick to keep someone."
            }
        }

    private companion object {
        const val PAINTED: Byte = 1
        const val RUBBED: Byte = 2
    }
}

/** What finding and removing left: the pixels of each, for "Put all back". */
class FoundDone(val kind: FindKind, val patches: Set<String>)

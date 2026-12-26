package ai.storyteller.lightcraft.search

import java.time.LocalDate
import java.time.format.TextStyle
import java.util.Locale

/** What was typed, taken apart: [words] to look for in the pictures, and what narrows them. */
data class SearchAsk(
    val words: String = "",
    /** A time in the words: first and last day, and its name ("December 2025"). */
    val from: LocalDate? = null,
    val until: LocalDate? = null,
    val time: String? = null,
    /** A trip named in the words. */
    val trip: String? = null,
    val tripName: String? = null,
) {
    companion object {
        private val months: Map<String, Int> = buildMap {
            for (l in setOf(Locale.ENGLISH, Locale.getDefault())) for (m in java.time.Month.entries) for (s in listOf(TextStyle.FULL, TextStyle.FULL_STANDALONE, TextStyle.SHORT, TextStyle.SHORT_STANDALONE)) {
                m.getDisplayName(s, l).lowercase(l).trimEnd('.').takeIf { it.any(Char::isLetter) }?.let { putIfAbsent(it, m.value) }
            }
            put("sept", 9)
        }

        /** Words that are more than a month: a month only beside a year or a day. */
        private val alsoWords = setOf("may", "march", "mar")
        private val before = setOf("in", "on", "from", "of", "during", "at", "since")

        private fun month(w: String): Int? = months[w]
        private fun year(w: String, today: LocalDate): Int? = w.toIntOrNull()?.takeIf { w.length == 4 && it in 1950..today.year }
        private fun day(w: String): Int? = Regex("(\\d{1,2})(st|nd|rd|th)?").matchEntire(w)?.groupValues?.get(1)?.toInt()?.takeIf { it in 1..31 }
        private fun date(y: Int, m: Int, d: Int): LocalDate? = runCatching { LocalDate.of(y, m, d) }.getOrNull()

        private class Time(val from: LocalDate, val until: LocalDate, val name: String, val first: Int, val last: Int)

        private fun monthName(d: LocalDate) = d.month.getDisplayName(TextStyle.FULL_STANDALONE, Locale.getDefault()) + " " + d.year
        private fun dayName(d: LocalDate) = "${d.dayOfMonth} " + monthName(d)

        /** The time at word [i] of [w], the longest way to read it. */
        private fun time(w: List<String>, i: Int, today: LocalDate): Time? {
            fun one(d: LocalDate, last: Int, name: String = dayName(d)) = Time(d, d, name, i, last)
            fun whole(y: Int, m: Int, last: Int) = LocalDate.of(y, m, 1).let { Time(it, it.plusMonths(1).minusDays(1), monthName(it), i, last) }
            val a = w[i]
            val b = w.getOrNull(i + 1).orEmpty()
            val c = w.getOrNull(i + 2).orEmpty()
            Regex("(\\d{4})-(\\d{1,2})(?:-(\\d{1,2}))?").matchEntire(a)?.destructured?.let { (y, m, d) ->
                if (year(y, today) == null || m.toInt() !in 1..12) return null
                return if (d.isEmpty()) whole(y.toInt(), m.toInt(), i) else date(y.toInt(), m.toInt(), d.toInt())?.let { one(it, i) }
            }
            val dayFirst = day(a)?.let { d -> month(b)?.let { m -> d to m } }
            val monthFirst = month(a)?.let { m -> day(b)?.let { d -> d to m } }
            (dayFirst ?: monthFirst)?.let { (d, m) ->
                year(c, today)?.let { y -> date(y, m, d)?.let { return one(it, i + 2) } }
                // without a year: the last time that day was
                (today.year downTo today.year - 4).firstNotNullOfOrNull { y -> date(y, m, d)?.takeIf { it <= today } }?.let { return one(it, i + 1) }
            }
            month(a)?.let { m ->
                year(b, today)?.let { return whole(it, m, i + 1) }
                if (a !in alsoWords && a.length > 2) return whole(if (m <= today.monthValue) today.year else today.year - 1, m, i)
            }
            year(a, today)?.let { return Time(LocalDate.of(it, 1, 1), LocalDate.of(it, 12, 31), "$it", i, i) }
            return when (a) {
                "today" -> one(today, i, "Today")
                "yesterday" -> one(today.minusDays(1), i, "Yesterday")
                else -> null
            }
        }

        /**
         * [text] read, on [today], with the library's [trips] (id and name). What is in [off] (a
         * time's or a trip's name) was taken away by the user: its words then narrow nothing and are looked for by nobody.
         */
        fun read(text: String, trips: List<Pair<String, String>>, today: LocalDate, off: Set<String> = emptySet()): SearchAsk {
            val typed = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            val plain = typed.map { it.lowercase().trim(',', '.', ';', '!', '?', '"', '“', '”') }
            val gone = BooleanArray(typed.size)
            var ask = SearchAsk()
            // a trip's whole name among other words; alone it is looked for like any word (and the trip is offered above)
            for ((id, name) in trips.sortedByDescending { it.second.length }) {
                val n = name.lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
                if (n.isEmpty() || n.joinToString("").length < 3 || n.size >= plain.size) continue
                val at = (0..plain.size - n.size).firstOrNull { i -> n.indices.all { plain[i + it] == n[it].trim(',', '.') } } ?: continue
                for (i in at until at + n.size) gone[i] = true
                if (at > 0 && plain[at - 1] in before) gone[at - 1] = true
                if (name !in off) ask = ask.copy(trip = id, tripName = name)
                break
            }
            for (i in plain.indices) {
                if (gone[i]) continue
                val t = time(plain, i, today) ?: continue
                if ((t.first..t.last).any { gone[it] }) continue
                for (k in t.first..t.last) gone[k] = true
                if (i > 0 && plain[i - 1] in before) gone[i - 1] = true
                if (t.name !in off) ask = ask.copy(from = t.from, until = t.until, time = t.name)
                break
            }
            return ask.copy(words = typed.filterIndexed { i, _ -> !gone[i] }.joinToString(" "))
        }

        /** A file's name or part of one ("DSC_1234"), which no picture shows. */
        fun isFileName(words: String): Boolean = ' ' !in words && (words.contains('_') || Regex("(?i)(dsc|img|dji|_?[a-z0-9]{2,3})[-_]?\\d{3,}.*").matches(words) || Regex("(?i).+\\.(nef|dng|jpe?g|heic|tiff?|png|mov|mp4)").matches(words))
    }
}

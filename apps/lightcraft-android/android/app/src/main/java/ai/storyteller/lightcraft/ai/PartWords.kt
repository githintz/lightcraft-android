package ai.storyteller.lightcraft.ai

/** The words for parts of a person, by the engine's names ("face skin"). */
object PartWords {
    const val WHOLE = "whole person"
    private const val MAIN = ", main person"

    private val face = listOf("face skin", "under the eyes", "eyebrows", "iris", "eye whites", "lips", "teeth", "beard")
    private val fine = setOf("eyebrows", "iris", "eye whites", "lips", "teeth")
    private val eyes = setOf("under the eyes", "eyebrows", "iris", "eye whites")

    /** Several parts under one name, with what they are made of. */
    private val together = mapOf(
        "body skin" to listOf("neck", "arms", "hands", "legs"),
        "clothes" to listOf("top", "trousers", "shoes"),
    )

    /** The parts as the page shows them, under their headings. */
    val groups: List<Pair<String, List<String>>> = listOf(
        "Face" to face,
        "Hair and skin" to listOf("hair", "neck", "arms", "hands", "legs", "body skin"),
        "Clothes and all" to listOf("top", "trousers", "shoes", "clothes", WHOLE),
    )

    fun title(name: String): String = name.replaceFirstChar { it.uppercase() }

    /** What a selection's text names: "hair, main person" is hair. */
    fun nameOf(kind: String): String = kind.trim().lowercase().removeSuffix(MAIN)

    /** Of [there], what is worth offering: a name for several parts only where there are several of them. */
    fun offered(there: Set<String>): List<Pair<String, List<String>>> = groups.map { (title, names) ->
        title to names.filter { n -> n in there && together[n].let { of -> of == null || of.count { it in there } > 1 } }
    }.filter { it.second.isNotEmpty() }

    /** What was looked for and isn't there, in words; empty when all of it is. */
    fun leftOut(there: Set<String>, several: Boolean): String {
        if (there == setOf(WHOLE)) return if (several) "They are too small here for single parts." else "Too small here for single parts."
        val single = groups.flatMap { it.second }.filter { it !in together && it != WHOLE }
        val small = there.none { it in fine }
        val gone = single.filter { it !in there && !(small && it in face) }
        val faces = when {
            !small -> null
            "face skin" !in there -> if (several) "Their faces are too small or turned away here." else "The face is too small or turned away here."
            several -> "Their faces are too small here for eyes, lips and teeth."
            else -> "The face is small here, so eyes, lips and teeth are left out."
        }
        return listOfNotNull(faces, gone.takeIf { it.isNotEmpty() }?.let { "Not in this photo: ${it.joinToString(", ")}." }).joinToString(" ")
    }

    /** [chosen] with [name] tapped: the whole person stands alone, and so does a name for several parts beside them. */
    fun tapped(chosen: List<String>, name: String): List<String> = when {
        name in chosen -> chosen - name
        name == WHOLE -> listOf(name)
        else -> (chosen - WHOLE - together[name].orEmpty().toSet() - together.filterValues { name in it }.keys) + name
    }

    /** A mask of [titles]: "Face skin", "Face skin and Neck", "Face skin and 2 more". */
    fun maskName(titles: List<String>): String = when {
        titles.size <= 2 -> titles.joinToString(" and ")
        else -> "${titles[0]} and ${titles.size - 1} more"
    }

    /** What a preset's selections find: "Face skin, neck". */
    fun finds(kinds: List<String>): String = kinds.map(::nameOf).distinct().joinToString(", ").replaceFirstChar { it.uppercase() }

    private fun thing(kind: String): String = when (val n = nameOf(kind)) {
        "subject", "sky", "hair", "lips", "teeth", "beard", "neck", "arms", "hands", "legs", "clothes", "top", "trousers", "shoes" -> n
        "face skin" -> "face"
        in eyes -> "eyes"
        "body skin" -> "skin"
        else -> "person"
    }

    /** "Finding the face": what is looked for, for a preset's [kinds]. */
    fun finding(kinds: List<String>): String = "Finding the " + kinds.map(::thing).distinct().let { it.singleOrNull() ?: if ("subject" in it) "subject" else if ("sky" in it) "sky" else "person" }

    /** Why nothing was changed: none of [names] is on the photo. */
    fun none(names: List<String>): String = when (val t = names.map(::thing).distinct().singleOrNull()) {
        null -> "None of this is to be seen in this photo."
        "person" -> "No person found in this photo."
        "face", "beard", "neck" -> "No $t in this photo."
        "eyes" -> "The eyes are too small or hidden in this photo."
        "skin" -> "No skin found in this photo."
        else -> "No $t to see in this photo."
    }

    /** After a paste: a mask of [names], which aren't on the photo, didn't go with it. */
    fun leftOut(names: List<String>): String =
        if (names.map(::thing).distinct().size == 1) "${none(names)} That mask was left out." else "Not everything the masks select is in this photo: those masks were left out."

    /** The same of [n] photos, for an edit whose masks select [kinds] (a subject or a sky is always found). */
    fun leftOutOn(n: Int, kinds: List<String>): String {
        val parts = kinds.filter { it != "subject" && it != "sky" }
        return if (parts.map(::thing).distinct().size == 1) "%,d without %s: that mask was left out.".format(n, without(parts))
        else "%,d without some of what the masks select: those masks were left out.".format(n)
    }

    /** What the photos left as they were are without: "a face". */
    fun without(kinds: List<String>): String = when (val t = kinds.map(::thing).distinct().singleOrNull()) {
        null -> "any of it"
        "face", "beard", "person", "subject", "neck" -> "a $t"
        "eyes", "lips", "teeth", "hair", "arms", "hands", "legs", "trousers", "shoes", "clothes", "skin", "sky" -> "$t to see"
        else -> "a $t to see"
    }

    /** A name for a mask of [titles] whose light was changed by [exposure]. */
    fun suggested(titles: List<String>, exposure: Double, now: String): String {
        val t = titles.map { thing(it) }.distinct().singleOrNull() ?: return now
        if (t == "person" && titles.any { nameOf(it) != "whole person" }) return now // a brush, a gradient
        return when {
            exposure > 0 && t == "teeth" -> "Whiter teeth"
            exposure > 0 -> "Brighten the $t"
            exposure < 0 -> "Darken the $t"
            else -> now
        }
    }
}

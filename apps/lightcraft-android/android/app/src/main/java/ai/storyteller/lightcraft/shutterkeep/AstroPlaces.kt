package ai.storyteller.lightcraft.shutterkeep

import com.githin.nikontransfer.cloud.Album
import com.githin.nikontransfer.cloud.MediaSource
import java.time.LocalDate

/** The photos of one folder of a session: "Lights", "Stacked". */
data class SkGroup(val name: String, val photos: List<Long>)

/** How far a session got, as Shutterkeep says it. */
enum class AstroState(val label: String) { TAKEN("Lights only"), PROCESSING("Processing"), STACKED("Stacked"), EDITED("Edited") }

/** One night of astrophotography: a folder below the library's `Astro` folder, as Shutterkeep's Astro tab lists it. */
data class SkSession(
    /** Its folders from the top, joined with "/". */
    val id: String,
    /** Its name without the date: "Orion". */
    val name: String,
    val day: LocalDate?,
    val state: AstroState,
    /** The stacked pictures first, then the lights, the calibration frames after them. */
    val groups: List<SkGroup>,
) {
    val photos: List<Long> get() = groups.flatMap { it.photos }
    /** A stacked picture, else a light. */
    val cover: Long? get() = groups.firstNotNullOfOrNull { it.photos.firstOrNull() }
}

/**
 * Where an album is below the library's Astro folder, read from its folders' names as Shutterkeep
 * reads them (its `AstroSessions`): `Astro/2024-03-04 Orion/Lights`, with or without a year between,
 * the Astro folder at the top or one level down (`Photos/Astro`).
 */
internal class AstroPlace(
    /** The session's folders, joined with "/"; the Astro folder's own when the photos are in no session. */
    val session: String,
    /** The session folder's name. */
    val name: String,
    val group: String,
    /** What a folder like this says about how far the session got (null: nothing). */
    val state: AstroState?,
) {
    companion object {
        private val ROOTS = setOf("astro", "astrophotography", "astronomy")
        private val YEAR = Regex("(19|20)\\d\\d")
        private val DATE = Regex("^(?:19|20)\\d\\d-\\d\\d-\\d\\d[\\s_.-]*")
        private val NUMBERED = Regex("^(.*?)[\\s_-]*\\(?\\d+\\)?$")

        const val LOOSE = "In the session folder"
        const val NO_SESSION = "In no session"

        private val STACKED = setOf("stack", "stacks", "stacked", "integration", "integrations", "master", "masters", "sequator")
        private val EDITED = setOf("edited", "processed", "final", "finals", "finished")
        private val WORK = setOf("processing", "process", "siril", "dss", "deepskystacker", "work", "working")
        private val FRAMES = listOf("dark", "flat", "bias", "offset")

        fun of(a: Album): AstroPlace? = if (a.source == MediaSource.DRIVE) of(a.path) else null

        fun of(path: String): AstroPlace? {
            val parts = path.split('/').map { it.trim() }.filter { it.isNotEmpty() }
            val root = (0..1).firstOrNull { parts.getOrNull(it)?.lowercase() in ROOTS } ?: return null
            val at = if (parts.getOrNull(root + 1)?.matches(YEAR) == true) root + 2 else root + 1
            val session = parts.getOrNull(at) ?: return AstroPlace(parts.take(root + 1).joinToString("/"), NO_SESSION, LOOSE, null)
            val group = parts.getOrNull(at + 1)
            // (subs Shutterkeep left out of the stack, inside their Lights folder)
            val rejected = parts.drop(at + 2).any { it.equals("Rejected", ignoreCase = true) }
            return AstroPlace(parts.take(at + 1).joinToString("/"), session, if (group == null) LOOSE else if (rejected) "$group, rejected" else group, group?.let(::stateOf))
        }

        /** The name of a session without its date; only a date: as it is. */
        fun title(name: String): String = DATE.replace(name, "").trim().ifEmpty { name }

        /** "Lights 2" is lights; "Stack 2" is the second of several stacks' lights, not a stacked picture. */
        private fun kind(name: String): String {
            val n = name.trim().lowercase()
            val plain = NUMBERED.matchEntire(n)?.groupValues?.get(1)?.takeIf { it.isNotEmpty() } ?: return n
            return if (plain == "stack" || plain == "stacks") "lights" else plain
        }

        private fun stateOf(group: String): AstroState? = when (kind(group)) {
            in EDITED -> AstroState.EDITED
            in STACKED -> AstroState.STACKED
            in WORK -> AstroState.PROCESSING
            else -> null
        }

        fun rank(group: String): Int {
            val k = kind(group.removeSuffix(", rejected"))
            return when {
                group.endsWith(", rejected") -> 6
                k in STACKED || k in EDITED -> 0
                group == LOOSE -> 1
                k.startsWith("light") || k.startsWith("sub") || k == "series" || k.startsWith("run") -> 2
                k in WORK -> 4
                FRAMES.any { it in k } -> 5
                else -> 3
            }
        }
    }
}

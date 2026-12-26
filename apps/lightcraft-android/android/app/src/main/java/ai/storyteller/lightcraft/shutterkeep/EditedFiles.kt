package ai.storyteller.lightcraft.shutterkeep

import com.githin.nikontransfer.cloud.DriveSync
import com.githin.nikontransfer.cloud.MediaItem

/**
 * Which photos have an edit saved as a file: a file in the `Edited` folder of the photo's album,
 * named after it as Shutterkeep names versions ("DSC_1234.jpg", "DSC_1234 (Warm).jpg", "DSC_1234 (1).jpg").
 */
object EditedFiles {
    /** The photo a version's name is of, without its ending: "DSC_1234 (Warm).jpg" → "dsc_1234". */
    internal fun stem(name: String): String = name.substringBeforeLast('.').lowercase().replace(Regex("(\\s*\\([^()]*\\))+$"), "").trim()

    /** The album a version belongs to: what its path has before the `Edited` folder. */
    internal fun albumOf(path: String): String? {
        val parts = path.split('/')
        val at = parts.dropLast(1).indexOfFirst { it.trim().equals(DriveSync.EDITED, ignoreCase = true) }
        return if (at < 0) null else parts.take(at).joinToString("/")
    }

    /** From the library's files: LightCraft's ids ([photoOf]) of the photos that have a version. */
    fun of(items: List<MediaItem>, photoOf: (String) -> Long?): Set<Long> {
        val versions = HashSet<Pair<String, String>>()
        for (m in items) if (CloudPlanner.isEditedVersion(m)) albumOf(m.path)?.let { versions += it to stem(m.name) }
        if (versions.isEmpty()) return emptySet()
        return items.mapNotNullTo(HashSet()) { m ->
            if (!CloudPlanner.shows(m) || (m.path.substringBeforeLast('/', "") to m.name.substringBeforeLast('.').lowercase()) !in versions) null else photoOf(m.id)
        }
    }
}

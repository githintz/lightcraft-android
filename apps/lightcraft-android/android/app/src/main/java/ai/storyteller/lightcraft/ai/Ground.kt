package ai.storyteller.lightcraft.ai

/** What a place of a photo shows, as the finder of power lines asks for it (`Ground` in the engine's `removal/lines.rs`). */
internal object Ground {
    const val BUILT: Byte = 0
    const val FAR: Byte = 1
    const val NEAR: Byte = 2
    const val NEVER: Byte = 3

    // ADE20K's classes, as Select Sky's model numbers them
    private val far = setOf(4, 16, 17, 34, 68, 72) // tree, mountain, plant, rock, hill, palm
    private val near = setOf(9, 13, 29, 46, 52, 94) // grass, earth, field, sand, path, land

    // person, car, water, sea, river, boat, bus, truck, plane, van, ship, fountain, pool, waterfall, animal, bicycle, lake
    private val never = setOf(12, 20, 21, 26, 60, 76, 80, 83, 90, 102, 103, 104, 109, 113, 116, 126, 127, 128)

    /** For class [c] (everything else has lines of its own, as houses do). */
    fun of(c: Int): Byte = when (c) {
        in far -> FAR
        in near -> NEAR
        in never -> NEVER
        else -> BUILT
    }
}

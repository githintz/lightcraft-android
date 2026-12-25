package ai.storyteller.lightcraft.shutterkeep

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * How LightCraft follows the Shutterkeep library on this phone (the Shutterkeep page): whether
 * it uses mobile data for the library's pictures and changes, fetches a small picture of every
 * photo at once, and checks for new photos in the background.
 */
object LibrarySettings {
    data class Values(
        /** Pictures and changes over mobile data too (off: only what is opened or on screen; the rest waits for Wi-Fi). */
        val mobileData: Boolean = false,
        /** A small picture of every photo fetched at once, so every grid tile has one. */
        val smallPictures: Boolean = true,
        /** New photos looked for every few hours while LightCraft is closed. */
        val background: Boolean = true,
        /** Full-size HDR and panorama merges wait for the charger (off: also on battery, see [MergeWorker.mayMerge]). */
        val mergeCharging: Boolean = true,
    )

    private var flow: MutableStateFlow<Values>? = null

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences("shutterkeep_library", Context.MODE_PRIVATE)

    fun values(context: Context): StateFlow<Values> = synchronized(this) {
        flow ?: MutableStateFlow(
            prefs(context).let { Values(it.getBoolean("mobileData", false), it.getBoolean("smallPictures", true), it.getBoolean("background", true), it.getBoolean("mergeCharging", true)) },
        ).also { flow = it }
    }.asStateFlow()

    fun get(context: Context): Values = values(context).value

    fun set(context: Context, v: Values) {
        prefs(context).edit().putBoolean("mobileData", v.mobileData).putBoolean("smallPictures", v.smallPictures).putBoolean("background", v.background).putBoolean("mergeCharging", v.mergeCharging).apply()
        values(context)
        flow?.value = v
    }

    /** Shutterkeep uses mobile data for its rolling client albums, so what they wait for (brackets to merge) may use it too, whatever [Values.mobileData] says. */
    fun rollingMobile(context: Context): Boolean = prefs(context).getBoolean("rollingMobile", false)

    fun setRollingMobile(context: Context, on: Boolean) {
        if (on != rollingMobile(context)) prefs(context).edit().putBoolean("rollingMobile", on).apply()
    }

    /** Whether the network now may be used for the library's pictures in bulk ([Values.mobileData] or not metered). */
    fun bulkAllowed(context: Context): Boolean =
        get(context).mobileData || !runCatching { context.getSystemService(android.net.ConnectivityManager::class.java).isActiveNetworkMetered }.getOrDefault(false)
}

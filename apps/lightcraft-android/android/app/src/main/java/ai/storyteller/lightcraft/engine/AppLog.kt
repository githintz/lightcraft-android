package ai.storyteller.lightcraft.engine

import ai.storyteller.lightcraft.shutterkeep.CloudLibrary
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.githin.nikontransfer.cloud.PictureLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * LightCraft's own log, shared by its user to find out what went wrong (file names and dates, never
 * passwords, keys or email addresses). Nothing leaves the phone unless they share it.
 */
object AppLog {
    @Volatile private var file: File? = null

    /** What happened to the pictures of the grid's tiles. */
    val pictures = PictureLog { file }

    fun start(context: Context) {
        file = File(context.noBackupFilesDir, "logs/pictures.txt")
        pictures.note("---- LightCraft ${version(context)} started, ${network(context)}")
        runCatching { ends(context) }
    }

    /** How LightCraft last ended, from Android: closed for its memory, a crash, swiped away… */
    private fun ends(context: Context) {
        if (android.os.Build.VERSION.SDK_INT < 30) return
        val prefs = context.getSharedPreferences("app-log", Context.MODE_PRIVATE)
        val seen = prefs.getLong("ends", 0)
        val all = context.getSystemService(android.app.ActivityManager::class.java).getHistoricalProcessExitReasons(null, 0, 8)
        for (e in all.filter { it.timestamp > seen }.sortedBy { it.timestamp }) {
            val at = java.text.SimpleDateFormat("d MMM HH:mm:ss", java.util.Locale.ROOT).format(java.util.Date(e.timestamp))
            pictures.note("ended $at: ${why(e.reason, e.status)}, holding ${e.rss / 1024} MB${e.description?.let { " ($it)" } ?: ""}")
        }
        all.maxOfOrNull { it.timestamp }?.let { prefs.edit().putLong("ends", maxOf(seen, it)).apply() }
    }

    internal fun why(reason: Int, status: Int): String = when (reason) {
        android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> "Android needed the memory"
        android.app.ApplicationExitInfo.REASON_CRASH -> "a crash"
        android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "a crash in the engine"
        android.app.ApplicationExitInfo.REASON_ANR -> "it didn't respond"
        android.app.ApplicationExitInfo.REASON_SIGNALED -> "killed by signal $status"
        android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "Android found it used too much"
        android.app.ApplicationExitInfo.REASON_USER_REQUESTED -> "closed by the user or an update"
        android.app.ApplicationExitInfo.REASON_USER_STOPPED -> "the user was switched off"
        android.app.ApplicationExitInfo.REASON_FREEZER -> "frozen in the background"
        else -> "reason $reason, status $status"
    }

    /** "mobile data, roaming", say. */
    fun network(context: Context): String = runCatching {
        val m = context.getSystemService(ConnectivityManager::class.java)
        val c = m.getNetworkCapabilities(m.activeNetwork) ?: return "no network"
        listOfNotNull(
            if (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) "Wi-Fi" else if (c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) "mobile data" else "another network",
            if (c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) "VPN" else null,
            if (c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING)) null else "roaming",
            "about ${c.linkDownstreamBandwidthKbps / 1000} Mbit/s",
        ).joinToString(", ")
    }.getOrDefault("network unknown")

    private fun version(context: Context) =
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull() ?: "?"

    /** Gather the log and offer it to another app. [busy] is told while it is being gathered. */
    fun share(context: Context, scope: CoroutineScope, busy: (Boolean) -> Unit) {
        scope.launch {
            busy(true)
            try {
                val uri = withContext(Dispatchers.IO) {
                    val report = runCatching { CloudLibrary.pictureReport(context) }.getOrElse { "No summary: ${it.message}" }
                    val app = runCatching {
                        // an app can read its own log only
                        ProcessBuilder("logcat", "-d", "-v", "time", "-t", "3000").redirectErrorStream(true).start().inputStream.bufferedReader().readText()
                    }.getOrElse { "Couldn't read it: ${it.message}" }
                    val text = "LightCraft ${version(context)}, Android ${android.os.Build.VERSION.RELEASE}, ${android.os.Build.MODEL}, ${network(context)}\n\n" +
                        "PICTURES ON THIS PHONE\n$report\nTILES\n${pictures.text()}\nAPP\n${PictureLog.withoutEmails(app)}"
                    PhotoFiles.shareable(context, "lightcraft-log.txt", text.toByteArray())
                }
                PhotoFiles.share(context, uri, "text/plain")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("LightCraft", "the log couldn't be shared: $e")
            } finally {
                busy(false)
            }
        }
    }
}

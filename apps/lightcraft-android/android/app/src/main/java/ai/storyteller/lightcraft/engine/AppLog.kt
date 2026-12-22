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

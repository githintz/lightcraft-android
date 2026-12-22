package ai.storyteller.lightcraft.engine

import android.content.Context
import kotlin.concurrent.thread

/** LightCraft's own log, shared by its user to find out what went wrong (file names, never passwords or keys). */
object AppLog {
    fun share(context: Context) = thread(name = "share-log") {
        val log = runCatching {
            // an app can read its own log only
            ProcessBuilder("logcat", "-d", "-v", "time", "-t", "4000").redirectErrorStream(true).start().inputStream.bufferedReader().readText()
        }.getOrElse { "Couldn't read the log: ${it.message}" }
        val version = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull()
        val text = "LightCraft $version, Android ${android.os.Build.VERSION.RELEASE}\n\n$log"
        runCatching { PhotoFiles.share(context, PhotoFiles.shareable(context, "lightcraft-log.txt", text.toByteArray()), "text/plain") }
    }
}

package ai.storyteller.lightcraft.shutterkeep

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.githin.nikontransfer.cloud.Account
import com.githin.nikontransfer.cloud.AccountSecret
import com.githin.nikontransfer.cloud.CloudException
import com.githin.nikontransfer.cloud.DriveSync
import com.githin.nikontransfer.cloud.Joined
import com.githin.nikontransfer.cloud.LinkCode
import com.githin.nikontransfer.cloud.LinkedLibrary
import com.githin.nikontransfer.cloud.OkHttpTransport
import com.githin.nikontransfer.cloud.UrlConnectionHttp
import ai.storyteller.lightcraft.engine.AppLog
import com.githin.nikontransfer.cloud.Links
import com.githin.nikontransfer.cloud.Provider
import com.githin.nikontransfer.cloud.UploadOptions
import com.githin.nikontransfer.cloud.Vault
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.withContext
import java.io.File
import java.security.KeyStore
import java.time.LocalDate
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** LightCraft's link to a library Shutterkeep manages, as Settings shows it. */
data class LinkState(
    val linked: Boolean = false,
    /** The storage accounts the library's files go to, and the ones this app can't use (with why). */
    val accounts: List<String> = emptyList(),
    val skipped: List<String> = emptyList(),
    /** A newer Shutterkeep changed the library: it can still be read, but nothing saved to it until LightCraft is updated. */
    val readOnly: Boolean = false,
    /** Waiting saves, and how many went so far. */
    val waiting: Int = 0,
    val saved: Int = 0,
)

/** The last background run's outcome. */
data class SaveStatus(val atMs: Long = 0, val message: String = "", val problem: Boolean = false)

/**
 * Save to Shutterkeep: LightCraft linked, as an app, to the encrypted library Shutterkeep manages
 * on the user's own storage accounts. Optional, and off until linked. There is no server: the
 * phone talks only to the storage accounts.
 *
 * Linking takes the code Shutterkeep shows (Settings › Library › Link an app). The code opens
 * the library's link file, which holds the storage accounts' sign-ins, so LightCraft needs no
 * passphrase and no sign-in of its own. The code is kept encrypted with a key in the phone's
 * Keystore (it can't leave the phone). Before each run the link file is read again, so accounts
 * Shutterkeep adds or removes are followed, and an unlinked LightCraft stops.
 *
 * A save renders the photo into the [Outbox]; [SaveWorker] sends it in the background (also with
 * the app closed) into `LightCraft/<year>/<day>` in the library, and deletes the phone's copy once
 * the library holds it.
 */
object Shutterkeep {
    /** The top folder of LightCraft's saves in the library. */
    const val FOLDER = CloudPlanner.EXPORTS
    private const val WORK = "shutterkeep-save"
    private const val KEY_ALIAS = "lightcraft-shutterkeep-link"
    private const val LINKING_KEY_ALIAS = "lightcraft-shutterkeep-linking"
    private const val UNLINKED_ID = 5110

    /** Held while the link is replaced or forgotten: a run that began with an older link must not touch a newer one. */
    private val linkLock = Any()

    private val state = MutableStateFlow(LinkState())
    private val status = MutableStateFlow(SaveStatus())
    @Volatile private var loaded = false

    val options = UploadOptions(folder = FOLDER, byDate = true)

    /** How a storage account is reached (Google Drive); tests reach folders instead. */
    @Volatile internal var providers: (AccountSecret) -> Provider? = AppLog.pictures.let { DriveSync.defaultProvider(it.watch(UrlConnectionHttp()), it.watch(OkHttpTransport())) }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences("shutterkeep", Context.MODE_PRIVATE)
    internal fun dir(context: Context) = File(context.applicationContext.filesDir, "shutterkeep").also { it.mkdirs() }
    private fun linkFile(context: Context) = File(dir(context), "link.enc")
    internal fun stateDir(context: Context) = File(dir(context), "state")

    /**
     * The library reader's own copy of the library's index ([CloudLibrary]), apart from the saves'
     * ([stateDir]) so the two never write the same files: a refresh reads only what changed.
     */
    internal fun libraryStateDir(context: Context) = File(dir(context), "library-state")

    /** The lists of Shutterkeep's packed pictures, kept (encrypted) so a restart knows them at once. */
    internal fun thumbListDir(context: Context) = File(dir(context), "picture-lists")

    /** The merge records read, kept (encrypted) for the same reason. Known once the app runs ([load]). */
    @Volatile private var mergeRecords: File? = null
    internal fun mergeRecordsDir(): File? = mergeRecords

    /** Sending edits' own copy of the library's index ([EditWorker]), for the same reason. */
    internal fun editsStateDir(context: Context) = File(dir(context), "edits-state")
    fun outbox(context: Context) = Outbox(File(dir(context), "outbox"))

    fun state(context: Context): StateFlow<LinkState> {
        load(context)
        return state.asStateFlow()
    }

    fun status(context: Context): StateFlow<SaveStatus> {
        load(context)
        return status.asStateFlow()
    }

    fun linked(context: Context): Boolean = state(context).value.linked

    private fun load(context: Context) {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            mergeRecords = File(dir(context), "merge-records")
            val p = prefs(context)
            state.value = LinkState(
                linked = linkFile(context).isFile && p.contains("linkCode"),
                accounts = p.getString("accounts", null)?.split('\n')?.filter { it.isNotEmpty() }.orEmpty(),
                skipped = p.getString("skipped", null)?.split('\n')?.filter { it.isNotEmpty() }.orEmpty(),
                readOnly = p.getBoolean("readOnly", false),
                waiting = outbox(context).count(),
                saved = p.getInt("saved", 0),
            )
            status.value = SaveStatus(p.getLong("statusAt", 0), p.getString("status", "").orEmpty(), p.getBoolean("statusProblem", false))
            loaded = true
        }
    }

    internal fun update(context: Context, change: (LinkState) -> LinkState) {
        load(context)
        val s = state.updateAndGet { change(it).copy(waiting = outbox(context).count()) }
        prefs(context).edit()
            .putString("accounts", s.accounts.joinToString("\n"))
            .putString("skipped", s.skipped.joinToString("\n"))
            .putBoolean("readOnly", s.readOnly)
            .putInt("saved", s.saved)
            .apply()
    }

    internal fun report(context: Context, message: String, problem: Boolean = false) {
        load(context)
        val s = SaveStatus(System.currentTimeMillis(), message, problem)
        status.value = s
        prefs(context).edit().putLong("statusAt", s.atMs).putString("status", s.message).putBoolean("statusProblem", problem).apply()
    }

    /** This phone's id in the library's change stamps (made once). */
    internal fun device(context: Context): String {
        val p = prefs(context)
        p.getString("device", null)?.let { return it }
        return DriveSync.newDeviceId().also { p.edit().putString("device", it).apply() }
    }

    // ---- being linked ([Linking])

    internal fun linkProvider(account: AccountSecret): Provider? = providers(account)

    /** The library LightCraft is linked to, or was last ([Vault.libraryId]). */
    internal fun libraryId(context: Context): String? =
        runCatching { openVault(context).first.libraryId }.getOrNull() ?: prefs(context).getString("lastLibrary", null)

    /** Saves that haven't gone. */
    internal fun waiting(context: Context): Int = outbox(context).count()

    /** The answer to a link code while Shutterkeep hasn't confirmed it, encrypted. */
    internal fun linkNote(context: Context): String? = prefs(context).getString("linking", null)?.let { open(it, LINKING_KEY_ALIAS) }

    internal fun linkNote(context: Context, text: String?) {
        val e = prefs(context).edit()
        if (text == null) e.remove("linking").apply() else e.putString("linking", seal(text, LINKING_KEY_ALIAS)).commit()
    }

    /** Shutterkeep let LightCraft in: keep the link, before anything else; the library is read afterwards. The accounts' names. */
    internal fun keepLink(context: Context, joined: Joined, keepWaiting: Boolean): List<String> {
        val vault = joined.vault
        val other = libraryId(context) != vault.libraryId
        WorkManager.getInstance(context).cancelUniqueWork(WORK)
        synchronized(linkLock) {
            replaceLink(context, joined.bytes)
            prefs(context).edit().putString("linkCode", seal(joined.code.encode())).putString("lastLibrary", vault.libraryId).commit()
        }
        if (other) {
            if (!keepWaiting) outbox(context).clear()
            // the phone's copy of another library's index must not mix in
            for (d in listOf(stateDir(context), libraryStateDir(context), thumbListDir(context), editsStateDir(context))) d.deleteRecursively()
        }
        val labels = vault.accounts.map { it.label }
        update(context) { it.copy(linked = true, accounts = labels, skipped = emptyList(), readOnly = false) }
        context.getSystemService(android.app.NotificationManager::class.java).cancel(UNLINKED_ID)
        report(context, "Linked.")
        schedule(context)
        LibraryWorker.schedule(context)
        return labels
    }

    /** Forget the link on this phone (the library doesn't change; unlink there too). Waiting saves stay. */
    fun unlink(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(WORK)
        forgetLink(context)
        report(context, "")
    }

    /** Throw away the saves that haven't gone. */
    fun discardWaiting(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(WORK)
        outbox(context).clear()
        update(context) { it }
    }

    /** Shutterkeep unlinked LightCraft (or the user did here): the link goes, saves stop. */
    internal fun forgetLink(context: Context) = synchronized(linkLock) {
        val was = libraryId(context)
        LibraryWorker.cancel(context)
        ImportWorker.cancel(context)
        MergeWorker.cancel(context)
        ClientEditsWorker.cancel(context)
        Looks.forget(context)
        linkFile(context).delete()
        stateDir(context).deleteRecursively()
        libraryStateDir(context).deleteRecursively()
        thumbListDir(context).deleteRecursively()
        File(dir(context), "merge-records").deleteRecursively()
        editsStateDir(context).deleteRecursively()
        CloudLibrary.forgetTrips(context)
        CullSync.clear(context)
        RawAgain.clear(context)
        prefs(context).edit().remove("linkCode").putString("lastLibrary", was).commit()
        runCatching { keyStore().deleteEntry(KEY_ALIAS) }
        update(context) { it.copy(linked = false, accounts = emptyList(), skipped = emptyList(), readOnly = false) }
    }

    /** The library as linked (from its link file) and the link code, for the worker. */
    internal fun openVault(context: Context): Pair<Vault, LinkCode> {
        val bytes = linkFile(context).takeIf { it.isFile }?.readBytes() ?: throw IllegalStateException("LightCraft isn't linked to Shutterkeep")
        val code = prefs(context).getString("linkCode", null)?.let { open(it) }?.let { runCatching { LinkCode.parse(it) }.getOrNull() }
            ?: throw CloudException.Denied("The saved link can't be read on this phone any more. Link LightCraft to Shutterkeep again.")
        return code.open(bytes) to code
    }

    /** Shutterkeep took the link [mine] away: forget it and say so, unless LightCraft was linked anew meanwhile. */
    private fun unlinkedThere(context: Context, mine: ByteArray): Nothing {
        synchronized(linkLock) {
            if (currentLink(context)?.contentEquals(mine) != true) throw relinked()
            forgetLink(context)
        }
        notifyUnlinked(context)
        throw Unlinked()
    }

    /** The library's link file as Shutterkeep last wrote it (after it changed the library), in place of [mine]. */
    private fun follow(context: Context, mine: ByteArray, bytes: ByteArray) = synchronized(linkLock) {
        if (currentLink(context)?.contentEquals(mine) != true) throw relinked()
        replaceLink(context, bytes)
    }

    private fun relinked() = CloudException.Transient("LightCraft was linked anew meanwhile")

    private fun notifyUnlinked(context: Context) {
        SaveWorker.createChannel(context)
        val text = "Your photos and edits here stay. Link again to go on saving."
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let { PendingIntent.getActivity(context, 13, it, flags) }
        val n = NotificationCompat.Builder(context, SaveWorker.CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle("No longer linked to Shutterkeep")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .addAction(0, "Link again", PendingIntent.getActivity(context, 14, Intent(context, LinkActivity::class.java), flags))
            .setAutoCancel(true)
            .build()
        runCatching { context.getSystemService(android.app.NotificationManager::class.java).notify(UNLINKED_ID, n) }
    }

    private fun replaceLink(context: Context, bytes: ByteArray) {
        val f = linkFile(context)
        val tmp = File(f.parentFile, "link.enc.tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(f)) {
            f.delete()
            tmp.renameTo(f)
        }
    }

    /** When the link file was last written. */
    internal fun linkChangedAt(context: Context): Long = linkFile(context).lastModified()

    internal fun currentLink(context: Context): ByteArray? = linkFile(context).takeIf { it.isFile }?.readBytes()

    /** Shutterkeep removed LightCraft's link (found when the link file was read again). */
    class Unlinked : Exception("Shutterkeep unlinked LightCraft from the library")

    /**
     * The library's drive, up to date with the link file as Shutterkeep last wrote it: a library
     * Shutterkeep changed is followed, an unlinked LightCraft throws [Unlinked]. [stateDir] keeps
     * the drive's state between runs (null: in memory, for reading only).
     */
    /**
     * Read the link file again for the library [sync] already open: throws [Unlinked] when
     * Shutterkeep unlinked LightCraft; false when Shutterkeep changed the library (the new link is
     * kept: open the library again); true when nothing changed.
     */
    internal fun linkStillHolds(context: Context, sync: DriveSync): Boolean {
        val app = context.applicationContext
        val (_, code) = openVault(app)
        val mine = currentLink(app) ?: throw IllegalStateException("LightCraft isn't linked to Shutterkeep")
        val accounts = sync.fleet.accounts.toMutableList()
        if (accounts.none { it.id == code.account.id }) {
            runCatching { providers(code.account) }.getOrNull()?.let { accounts += Account(code.account.id, it) }
        }
        return when (val r = LinkedLibrary.refresh(accounts, code, mine) { id, e -> Log.i("Shutterkeep", "link file on $id: $e") }) {
            is LinkedLibrary.Refresh.Same -> true
            is LinkedLibrary.Refresh.Unlinked -> unlinkedThere(app, mine)
            is LinkedLibrary.Refresh.Newer -> {
                follow(app, mine, r.bytes)
                false
            }
        }
    }

    /**
     * The library as this phone last read it, from its copy here: nothing goes over the network,
     * so pictures can be asked for at once. Its link is checked ([linkStillHolds]) and the newest
     * index read (`pull`) before anything is listed from it or written.
     */
    internal fun openKept(context: Context, stateDir: File): DriveSync {
        val app = context.applicationContext
        val sync = DriveSync.open(openVault(app).first, device(app), stateDir, providers)
        noteLibrary(app, sync)
        return sync
    }

    private fun noteLibrary(app: Context, sync: DriveSync) = update(app) { s ->
        s.copy(
            accounts = sync.fleet.accounts.map { it.provider.info.label },
            skipped = sync.skipped.map { (a, why) -> "${a.label}: $why" },
            readOnly = !sync.writable,
        )
    }

    internal fun openLibrary(
        context: Context,
        stateDir: File?,
        onStep: (what: String, done: Int, total: Int) -> Unit = { _, _, _ -> },
    ): DriveSync {
        val app = context.applicationContext
        val (vault, code) = openVault(app)
        val device = device(app)
        var sync = DriveSync.open(vault, device, stateDir, providers)
        val mine = currentLink(app) ?: throw IllegalStateException("LightCraft isn't linked to Shutterkeep")
        // its own accounts, and the account the code names in case none of those can be reached
        val accounts = sync.fleet.accounts.toMutableList()
        onStep("Checking the link", 0, 0)
        if (accounts.none { it.id == code.account.id }) {
            runCatching { providers(code.account) }.getOrNull()?.let { accounts += Account(code.account.id, it) }
        }
        when (val r = LinkedLibrary.refresh(accounts, code, mine) { id, e -> Log.i("Shutterkeep", "link file on $id: $e") }) {
            is LinkedLibrary.Refresh.Same -> {}
            is LinkedLibrary.Refresh.Unlinked -> unlinkedThere(app, mine)
            is LinkedLibrary.Refresh.Newer -> {
                follow(app, mine, r.bytes)
                sync = DriveSync.open(r.vault, device, stateDir, providers)
            }
        }
        noteLibrary(app, sync)
        onStep("Reading the library's index", 0, 0)
        sync.fleet.onManifestParts = { done, total -> onStep("Reading the library's index (first time: slow on mobile data)", done, total) }
        try {
            sync.pull()
        } finally {
            sync.fleet.onManifestParts = null
        }
        return sync
    }

    /**
     * Keep an export ([name], [bytes]) for the library and start sending it: into the `Edited`
     * folder of the album of library photo [forEntry], else into LightCraft/<year>/<day>. Throws when LightCraft
     * isn't linked or the library can't take saves from this version.
     */
    fun save(context: Context, name: String, bytes: ByteArray, forEntry: String? = null, replace: Boolean = false) {
        val s = state(context).value
        check(s.linked) { "LightCraft isn't linked to Shutterkeep" }
        if (s.readOnly) throw IllegalStateException("A newer Shutterkeep changed the library: update LightCraft to save to it.")
        outbox(context).add(name, bytes, LocalDate.now(), forEntry, replace)
        update(context) { it }
        schedule(context)
    }

    /** Send what's waiting (or queue behind the run in progress), when there's a network. */
    fun schedule(context: Context) {
        if (!state(context).value.linked) return
        val request = OneTimeWorkRequestBuilder<SaveWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(WORK, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
    }

    /** The run in progress, if any. */
    fun running(context: Context): Flow<WorkInfo?> =
        WorkManager.getInstance(context).getWorkInfosForUniqueWorkFlow(WORK).map { list ->
            list.firstOrNull { it.state == WorkInfo.State.RUNNING } ?: list.firstOrNull { it.state == WorkInfo.State.ENQUEUED }
        }

    // ---- the link code, encrypted with a Keystore key that never leaves the phone

    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun key(alias: String): SecretKey {
        (keyStore().getKey(alias, null) as? SecretKey)?.let { return it }
        val g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        g.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return g.generateKey()
    }

    private fun seal(text: String, alias: String = KEY_ALIAS): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key(alias))
        return Base64.encodeToString(c.iv + c.doFinal(text.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
    }

    private fun open(sealedText: String, alias: String = KEY_ALIAS): String? = runCatching {
        val sealed = Base64.decode(sealedText, Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(alias), GCMParameterSpec(128, sealed, 0, 12))
        String(c.doFinal(sealed, 12, sealed.size - 12), Charsets.UTF_8)
    }.getOrNull()
}

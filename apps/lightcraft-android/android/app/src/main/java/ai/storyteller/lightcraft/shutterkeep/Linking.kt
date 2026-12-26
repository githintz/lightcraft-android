package ai.storyteller.lightcraft.shutterkeep

import android.content.Context
import android.os.Build
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.githin.nikontransfer.cloud.CloudException
import com.githin.nikontransfer.cloud.LinkInvite
import com.githin.nikontransfer.cloud.LinkWait
import com.githin.nikontransfer.cloud.Provider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * LightCraft's side of being linked to a library Shutterkeep manages: it answers the code Shutterkeep
 * shows, shows the number the user has to tap there, and waits until they did (`Linking.kt` in the
 * shared library). Only then does it get anything of the library. The answer is kept, encrypted,
 * so the waiting goes on when LightCraft is closed meanwhile.
 */
object Linking {
    /** What to ask before a code is answered: whose library it is, and what is to happen to files still waiting. */
    class Question(
        val invite: LinkInvite,
        /** LightCraft is linked now: this replaces that link. */
        val replaces: Boolean,
        /** Files waiting that were meant for somewhere else (0: nothing to ask). */
        val waiting: Int,
        /** They were meant for a library it was linked to; false: it never was. */
        val linkedBefore: Boolean,
    )

    sealed class Stage {
        /** The code is being answered, or Shutterkeep hasn't seen it yet. [trouble]: why it takes long. */
        data class Answering(val trouble: String? = null) : Stage()

        /** The user taps this number in Shutterkeep. */
        data class Number(val number: String, val trouble: String? = null) : Stage()

        data class Linked(val accounts: List<String>) : Stage()

        data class Failed(val why: String) : Stage()
    }

    private const val TAG = "Linking"
    internal var every = 3_000L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _stage = MutableStateFlow<Stage?>(null)

    /** How the linking stands; null: none is going on. A [Stage.Linked] or [Stage.Failed] stays until [close]. */
    val stage: StateFlow<Stage?> = _stage.asStateFlow()

    private class Going(val wait: LinkWait, val keepWaiting: Boolean)

    @Volatile private var going: Going? = null
    private val watching = Mutex()

    /** Read the code [text]. Nothing goes over the network, and nothing changes. */
    fun question(context: Context, text: String): Result<Question> = runCatching {
        val invite = try {
            LinkInvite.parse(text)
        } catch (e: CloudException.NeedsUpdate) {
            throw IllegalArgumentException(e.message)
        } catch (e: CloudException) {
            throw IllegalArgumentException("That isn't a link code from Shutterkeep. In Shutterkeep, open Settings › Library › Link an app.")
        }
        if (invite.until in 1 until System.currentTimeMillis()) throw IllegalArgumentException("That code has run out. In Shutterkeep, make a new one.")
        val was = Shutterkeep.libraryId(context)
        val same = was == invite.library
        Question(invite, Shutterkeep.linked(context), if (same) 0 else Shutterkeep.waiting(context), was != null)
    }

    /** The user agreed: answer [invite]. [keepWaiting]: files still waiting go into this library. */
    fun begin(context: Context, invite: LinkInvite, keepWaiting: Boolean) {
        val app = context.applicationContext
        drop(app)
        _stage.value = Stage.Answering()
        scope.launch {
            try {
                val at = provider(invite)
                val wait = LinkWait.answer(invite, at, "LightCraft on ${Build.MODEL}".take(80))
                if (_stage.value !is Stage.Answering) { // closed meanwhile
                    runCatching { wait.withdraw(at) }
                    return@launch
                }
                going = Going(wait, keepWaiting)
                Shutterkeep.linkNote(app, (if (keepWaiting) "1" else "0") + wait.encode())
            } catch (e: CloudException.Transient) {
                _stage.value = Stage.Failed("${invite.account.label} couldn't be reached. Try again when you're online.")
                return@launch
            } catch (e: CloudException) {
                _stage.value = Stage.Failed(e.message ?: "That code couldn't be used")
                return@launch
            }
            LinkWaitWorker.schedule(app)
            watch(app)
        }
    }

    private fun provider(invite: LinkInvite): Provider =
        Shutterkeep.linkProvider(invite.account) ?: throw CloudException.Unsupported("${invite.account.provider} accounts can't be used here")

    /** Go on waiting for a linking that was going on when LightCraft was closed. */
    fun resume(context: Context) {
        if (going != null || _stage.value != null) return
        val app = context.applicationContext
        scope.launch { watch(app) }
    }

    /** Look until the linking ends: one at a time (another caller waits for the first). */
    internal suspend fun watch(app: Context) = watching.withLock {
        val now = going ?: Shutterkeep.linkNote(app)?.let { text -> LinkWait.decode(text.drop(1))?.let { Going(it, text.startsWith("1")) } }?.also { going = it } ?: return@withLock
        if (_stage.value == null) _stage.value = Stage.Answering()
        var troubles = 0
        while (going === now) {
            val step = try {
                now.wait.check(provider(now.wait.invite)).also { troubles = 0 }
            } catch (e: CloudException) {
                Log.i(TAG, "couldn't look", e)
                troubles++
                null
            }
            if (going !== now) return@withLock
            val trouble = if (troubles >= 3) "${now.wait.invite.account.label} can't be reached just now. Trying again." else null
            when (step) {
                is LinkWait.Step.Waiting -> _stage.value = Stage.Answering()
                is LinkWait.Step.Number -> _stage.value = Stage.Number(step.number)
                is LinkWait.Step.Linked -> {
                    // from here on it is linked, whatever happens to the screen
                    val labels = withContext(NonCancellable) { Shutterkeep.keepLink(app, step.joined, now.keepWaiting).also { forget(app) } }
                    _stage.value = Stage.Linked(labels)
                    return@withLock
                }
                is LinkWait.Step.Refused -> return@withLock fail(app, "Shutterkeep didn't accept this device: another number was tapped, or linking was stopped there. Make a new code in Shutterkeep to try again.")
                is LinkWait.Step.Expired -> return@withLock fail(app, "The code ran out before the number was tapped in Shutterkeep. Make a new one there to try again.")
                null -> {
                    if (now.wait.invite.until + LATE < System.currentTimeMillis()) return@withLock fail(app, "The code ran out before Shutterkeep could be reached again.")
                    when (val s = _stage.value) {
                        is Stage.Number -> _stage.value = s.copy(trouble = trouble)
                        else -> _stage.value = Stage.Answering(trouble)
                    }
                }
            }
            delay(every)
        }
    }

    private fun fail(app: Context, why: String) {
        forget(app)
        _stage.value = Stage.Failed(why)
    }

    private fun forget(app: Context) {
        going = null
        Shutterkeep.linkNote(app, null)
    }

    /** Stop a linking that is going on: Shutterkeep is told. */
    private fun drop(app: Context) {
        val g = going
        forget(app)
        if (g != null) scope.launch { runCatching { g.wait.withdraw(provider(g.wait.invite)) } }
    }

    /** The page is closed: a linking not finished yet ends. */
    fun close(context: Context) {
        drop(context.applicationContext)
        _stage.value = null
    }

    private const val LATE = 5 * 60_000L
}

/** Keeps LightCraft looking while Shutterkeep, or another app, is in front of it. */
class LinkWaitWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        Linking.watch(applicationContext)
        return Result.success()
    }

    companion object {
        fun schedule(context: Context) {
            val request = OneTimeWorkRequestBuilder<LinkWaitWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork("link-wait", ExistingWorkPolicy.REPLACE, request)
        }
    }
}

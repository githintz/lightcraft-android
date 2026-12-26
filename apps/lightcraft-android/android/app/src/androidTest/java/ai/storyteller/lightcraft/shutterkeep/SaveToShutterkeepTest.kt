package ai.storyteller.lightcraft.shutterkeep

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.githin.nikontransfer.cloud.AccountSecret
import com.githin.nikontransfer.cloud.AccountSettings
import com.githin.nikontransfer.cloud.DriveSync
import com.githin.nikontransfer.cloud.FolderProvider
import com.githin.nikontransfer.cloud.Key
import com.githin.nikontransfer.cloud.LinkAnswers
import com.githin.nikontransfer.cloud.LinkInvite
import com.githin.nikontransfer.cloud.Links
import com.githin.nikontransfer.cloud.Provider
import com.githin.nikontransfer.cloud.StorageManagerApi
import com.githin.nikontransfer.cloud.Vault
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.random.Random

/**
 * Save to Shutterkeep end to end, on a library of two folder "accounts" made here as Shutterkeep
 * makes one: LightCraft links with the code, a saved photo reaches the library (and leaves the
 * phone), and once Shutterkeep unlinks LightCraft, saving stops and the waiting photo is kept.
 */
@RunWith(AndroidJUnit4::class)
@OptIn(StorageManagerApi::class)
class SaveToShutterkeepTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(context.cacheDir, "shutterkeep-test")
    private val folders: (AccountSecret) -> Provider? = { s -> if (s.provider == "folder") FolderProvider(File(root, s.id), s.label) else null }

    private fun account(id: String) = AccountSecret(id, "folder", "Folder $id", buildJsonObject { put("token", JsonPrimitive("test-$id")) })

    private fun waitFor(what: String, seconds: Int = 90, ok: () -> Boolean) {
        val until = System.currentTimeMillis() + seconds * 1000L
        while (!ok()) {
            if (System.currentTimeMillis() > until) throw AssertionError("timed out: $what (status: ${Shutterkeep.status(context).value})")
            Thread.sleep(250)
        }
    }

    @Before
    fun setUp() {
        root.deleteRecursively()
        File(context.cacheDir, "shutterkeep-test-manager").deleteRecursively()
        Shutterkeep.unlink(context)
        Shutterkeep.discardWaiting(context)
        Shutterkeep.providers = folders
    }

    @After
    fun tearDown() {
        Shutterkeep.unlink(context)
        Shutterkeep.discardWaiting(context)
        Shutterkeep.providers = DriveSync.defaultProvider()
        root.deleteRecursively()
        File(context.cacheDir, "shutterkeep-test-manager").deleteRecursively()
    }

    @Test
    fun linkedLightCraftSavesIntoTheLibraryUntilUnlinked() {
        // the library, as Shutterkeep has it
        val ids = listOf("acct-a", "acct-b")
        ids.forEach { File(root, it).mkdirs() }
        val library = Vault(Key(Random.nextBytes(32)), ids.map(::account))
        // a limit on each account, as set in Shutterkeep: a folder has no quota of its own, and an
        // account with neither takes no files
        DriveSync.open(library, DriveSync.newDeviceId(), File(context.cacheDir, "shutterkeep-test-manager"), folders).apply {
            pull()
            ids.forEach { setAccountSettings(it, AccountSettings(cap = 50L shl 20)) }
            save()
        }

        // linking: from the code as text, as it is pasted, then the number
        val linked = TestShutterkeep.link(context, library, folders)
        val state = Shutterkeep.state(context).value
        assertTrue(state.linked)
        assertFalse(state.readOnly)
        assertEquals(listOf("Folder acct-a", "Folder acct-b"), state.accounts)

        // a save goes in the background, into LightCraft/<year>/<day>, and leaves the phone
        val photo = Random.nextBytes(200_000)
        Shutterkeep.save(context, "IMG_0042.jpg", photo)
        assertEquals(1, Shutterkeep.state(context).value.waiting)
        waitFor("the save sent") { Shutterkeep.outbox(context).count() == 0 }
        val drive = DriveSync.open(library, "dev-test", File(root, "check"), folders).also { it.pull() }
        val saved = drive.filesIn(Shutterkeep.FOLDER).single()
        assertEquals("IMG_0042.jpg", saved.path.last())
        assertEquals(photo.size.toLong(), saved.size)
        val back = File(root, "back.jpg")
        drive.download(saved.id, back)
        assertTrue("the library holds the same bytes", back.readBytes().contentEquals(photo))
        waitFor("the run reported") { Shutterkeep.status(context).value.message.contains("saved to Shutterkeep") }

        // Shutterkeep unlinks LightCraft: the next run stops, says so, and keeps the waiting save
        val unlinked = Links.sealAll(linked.withoutLink(linked.links.single().id))
        ids.forEach { Links.publish(FolderProvider(File(root, it)), unlinked) }
        Shutterkeep.save(context, "IMG_0043.jpg", Random.nextBytes(1000))
        waitFor("LightCraft told it's unlinked") { !Shutterkeep.state(context).value.linked }
        waitFor("the reason shown") { Shutterkeep.status(context).value.problem }
        assertTrue(Shutterkeep.status(context).value.message.contains("no longer linked", ignoreCase = true))
        assertEquals("the waiting save is kept", 1, Shutterkeep.outbox(context).count())

        // linked again: to the same library, nothing to ask; to another, first whether the save goes there
        fun waiting(v: Vault) = Linking.question(context, LinkInvite.issue(Links.create("", 0).id, v, v.accounts.first(), null, LinkAnswers.newKeyPair(), 0).encode()).getOrThrow().waiting
        assertEquals(0, waiting(library))
        val other = Vault(Key(Random.nextBytes(32)), ids.map(::account))
        assertEquals(1, waiting(other))
        TestShutterkeep.link(context, other, folders, keepWaiting = false)
        assertEquals("thrown away, as asked", 0, Shutterkeep.outbox(context).count())
    }
}

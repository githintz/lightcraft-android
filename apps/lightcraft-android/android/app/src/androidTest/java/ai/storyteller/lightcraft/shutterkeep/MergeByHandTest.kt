package ai.storyteller.lightcraft.shutterkeep

import ai.storyteller.lightcraft.LightcraftApplication
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.media.ExifInterface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.githin.nikontransfer.cloud.AccountSecret
import com.githin.nikontransfer.cloud.AccountSettings
import com.githin.nikontransfer.cloud.ByteArraySource
import com.githin.nikontransfer.cloud.DriveSync
import com.githin.nikontransfer.cloud.FolderProvider
import com.githin.nikontransfer.cloud.Key
import com.githin.nikontransfer.cloud.MergeBook
import com.githin.nikontransfer.cloud.MergeChoices
import com.githin.nikontransfer.cloud.MergeDecision
import com.githin.nikontransfer.cloud.MergeKind
import com.githin.nikontransfer.cloud.MergeSet
import com.githin.nikontransfer.cloud.MergeWork
import com.githin.nikontransfer.cloud.PhotoFile
import com.githin.nikontransfer.cloud.Provider
import com.githin.nikontransfer.cloud.StorageManagerApi
import com.githin.nikontransfer.cloud.UploadOptions
import com.githin.nikontransfer.cloud.Vault
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.LocalDate
import kotlin.math.pow
import kotlin.random.Random

/**
 * Photos merged by hand, end to end, on a library of folders made here as Shutterkeep makes one: a
 * bracket is recognised with the shot left out, previewed, merged by this phone, made again with
 * another choice in place of the first, and undone; and a merge stopped leaves nothing behind.
 */
@RunWith(AndroidJUnit4::class)
@OptIn(StorageManagerApi::class)
class MergeByHandTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(context.cacheDir, "shutterkeep-merge-test")
    private val managerDir = File(context.cacheDir, "shutterkeep-merge-test-manager")
    private val folders: (AccountSecret) -> Provider? = { s -> if (s.provider == "folder") FolderProvider(File(root, s.id), s.label) else null }

    private fun account(id: String) = AccountSecret(id, "folder", "Folder $id", buildJsonObject { put("token", JsonPrimitive("test-$id")) })

    /** The same view with something moving in it, [stops] brighter or darker, taken at second [s]. */
    private fun shot(stops: Int, s: Int): ByteArray {
        val b = Bitmap.createBitmap(1200, 800, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        val r = Random(7)
        val k = 2.0.pow(stops / 2.2)
        fun v(x: Int) = (x * k).toInt().coerceIn(0, 255)
        val p = Paint()
        repeat(900) {
            p.color = Color.rgb(v(20 + r.nextInt(150)), v(20 + r.nextInt(150)), v(20 + r.nextInt(150)))
            val x = r.nextInt(1200).toFloat()
            val y = r.nextInt(800).toFloat()
            c.drawRect(x, y, x + 8 + r.nextInt(70), y + 8 + r.nextInt(70), p)
        }
        // something that moves from shot to shot
        p.color = Color.rgb(v(120), v(30), v(30))
        c.drawRect(300f + 160 * s, 350f, 420f + 160 * s, 470f, p)
        val f = File(context.cacheDir, "merge-test-shot.jpg")
        f.outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        ExifInterface(f.absolutePath).apply {
            setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2026:12:20 10:00:%02d".format(s))
            setAttribute(ExifInterface.TAG_DATETIME, "2026:12:20 10:00:%02d".format(s))
            setAttribute(ExifInterface.TAG_EXPOSURE_TIME, "${0.01 * 2.0.pow(stops)}")
            setAttribute(ExifInterface.TAG_F_NUMBER, "8.0")
            setAttribute(ExifInterface.TAG_ISO_SPEED_RATINGS, "100")
            setAttribute(ExifInterface.TAG_FOCAL_LENGTH, "24/1")
            setAttribute(ExifInterface.TAG_MAKE, "NIKON CORPORATION")
            setAttribute(ExifInterface.TAG_MODEL, "NIKON Z 8")
            saveAttributes()
        }
        return f.readBytes().also { f.delete() }
    }

    private suspend fun waitFor(what: String, seconds: Int = 120, ok: () -> Boolean) {
        val until = System.currentTimeMillis() + seconds * 1000L
        while (!ok()) {
            if (System.currentTimeMillis() > until) fail("timed out: $what (${CloudLibrary.stacks().value?.pending?.map { "${it.state} ${it.error}" }})")
            delay(200)
        }
    }

    @Before
    fun setUp() {
        root.deleteRecursively()
        managerDir.deleteRecursively()
        Shutterkeep.unlink(context)
        CloudLibrary.records(context).clear()
        Shutterkeep.providers = folders
        LibrarySettings.set(context, LibrarySettings.Values(mobileData = true))
    }

    @After
    fun tearDown() {
        Shutterkeep.unlink(context)
        CloudLibrary.records(context).clear()
        Shutterkeep.providers = DriveSync.defaultProvider()
        LibrarySettings.set(context, LibrarySettings.Values())
        root.deleteRecursively()
        managerDir.deleteRecursively()
    }

    @Test
    fun aBracketIsMergedMadeAgainAndUndone() = runBlocking {
        val ids = listOf("acct-a", "acct-b")
        ids.forEach { File(root, it).mkdirs() }
        val vault = Vault(Key(Random.nextBytes(32)), ids.map(::account))
        val manager = DriveSync.open(vault, DriveSync.newDeviceId(), managerDir, folders).apply {
            pull()
            ids.forEach { setAccountSettings(it, AccountSettings(cap = 200L shl 20)) }
            save()
        }
        val day = LocalDate.of(2026, 12, 20)
        val entries = listOf(0, -2, 2).mapIndexed { i, s -> manager.upload(PhotoFile("DSC_000${i + 1}.JPG", ByteArraySource(shot(s, i)), day), UploadOptions()).entryId }
        val album = manager.manifest.get(entries[0])!!.parent!!
        // Shutterkeep found the bracket and waits for an answer
        val auto = MergeSet.keyOf(MergeKind.HDR, entries)
        MergeBook(manager, "Shutterkeep").writeSet(auto, MergeSet(MergeKind.HDR, album, entries, foundAt = 1, work = MergeWork.PREVIEWED, workAt = 2))
        manager.save()

        TestShutterkeep.link(context, vault, folders)
        val engine = (context.applicationContext as LightcraftApplication).engine.await().getOrThrow()
        CloudLibrary.refresh(context, engine, force = true)
        val photoOf = CloudLibrary.records(context).all().mapValues { it.value.photo }
        val photos = entries.map { photoOf.getValue(it) }
        suspend fun shown() = CloudLibrary.stacks().value!!.arrange(CloudLibrary.records(context).all().values.mapNotNull { r -> engine.command { photo(r.photo.toULong()) } }).items.map { it.id.toLong() }.toSet()
        fun set(key: String) = DriveSync.open(vault, DriveSync.newDeviceId(), File(root, "check"), folders).let { it.pull(); it to MergeBook(it, "check").state() }.let { (s, m) -> s to m.sets.getValue(key) }

        // what they would make, and that one shot of the bracket was forgotten
        assertEquals(MergeKind.HDR, HandMerge.offer(context, photos)!!.kind)
        val part = HandMerge.choose(context, photos.take(2), photos.drop(2))
        assertEquals(listOf(entries[2]), part.missing.map { it.entry })
        assertTrue("Shutterkeep's question is known of", part.asked)
        assertEquals(HandMerge.Server.NONE, part.server)

        // a preview of two, then the merge of two: Shutterkeep's question about the three is answered with it
        val how = MergeChoices(MergeKind.HDR)
        val look = HandMerge.Table(context).use { it.look(part.shots, how, removed = false) }
        assertTrue(look.jpeg.size > 1000)
        HandMerge.start(context, album, part.shots, how, onServer = false, look.jpeg, look.note)
        val key = MergeSet.keyOf(MergeKind.HDR, part.shots.map { it.entry })
        assertEquals("shown at once", listOf(key), CloudLibrary.stacks().value!!.pending.map { it.key })
        waitFor("the merge") { CloudLibrary.stacks().value!!.merges.any { it.key == key } }
        val (one, first) = set(key)
        assertEquals(MergeWork.DONE, first.work)
        assertTrue(one.manifest.get(first.result!!)!!.name.endsWith("-HDR.dng"))
        assertEquals(0, MergeBook(one, "check").state().asking(album).size)
        waitFor("its photo listed") { CloudLibrary.records(context).all().containsKey(first.result) }
        assertEquals(setOf(CloudLibrary.records(context).all().getValue(first.result!!).photo, photos[2]), shown())

        // made again with all that moved kept: in place of the first, which goes to the trash
        val merged = CloudLibrary.stacks().value!!.merges.single()
        val again = HandMerge.again(context, merged.key)
        assertEquals(part.shots.map { it.entry }, again.shots.map { it.entry })
        HandMerge.start(context, again.album, again.shots, how.copy(movement = "none"), onServer = false, null, null)
        waitFor("the merge again") { runCatching { set(key).second }.getOrNull()?.let { it.work == MergeWork.DONE && it.result != first.result } == true }
        val (two, second) = set(key)
        assertEquals("none", second.movement)
        assertTrue(two.manifest.get(first.result!!)?.trashed != false)
        assertFalse(two.manifest.get(second.result!!)!!.trashed)
        waitFor("the new one shown") { CloudLibrary.stacks().value!!.merges.singleOrNull()?.photo == CloudLibrary.records(context).all()[second.result]?.photo }

        // undone: the shots are back at once, the merge in the trash
        HandMerge.undo(context, CloudLibrary.stacks().value!!.merges.single())
        assertEquals(photos.toSet(), shown())
        waitFor("the undo saved") { set(key).second.decision == MergeDecision.SKIP }
        assertTrue(set(key).first.manifest.get(second.result!!)?.trashed != false)
        assertEquals(photos.toSet(), shown())

        // a merge of all three, stopped at once: nothing of it stays
        val all = HandMerge.choose(context, photos, emptyList())
        HandMerge.start(context, album, all.shots, how, onServer = false, null, null)
        HandMerge.stop(context, auto)
        assertTrue(CloudLibrary.stacks().value!!.pending.isEmpty())
        waitFor("the stop saved") { set(auto).second.let { it.work != MergeWork.MERGING && it.work != MergeWork.DONE } }
        delay(3000)
        assertTrue(CloudLibrary.stacks().value!!.let { it.pending.isEmpty() && it.merges.isEmpty() })
        assertEquals(photos.toSet(), shown())
        set(auto).first.manifest.let { m -> entries.forEach { assertFalse("the photos themselves are never touched", m.get(it)!!.trashed) } }

        // photos that aren't in the library, or are a merge
        try {
            HandMerge.choose(context, listOf(photos[0], 999_999L), emptyList())
            fail("merged a photo that isn't in the library")
        } catch (e: HandMerge.Refused) {
            assertTrue(e.message!!.contains("Shutterkeep library"))
        }
    }
}

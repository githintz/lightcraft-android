package ai.storyteller.lightcraft.shutterkeep

import ai.storyteller.lightcraft.LightcraftApplication
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.githin.nikontransfer.cloud.AccountSecret
import com.githin.nikontransfer.cloud.AccountSettings
import com.githin.nikontransfer.cloud.ByteArraySource
import com.githin.nikontransfer.cloud.DriveSync
import com.githin.nikontransfer.cloud.FolderProvider
import com.githin.nikontransfer.cloud.Key
import com.githin.nikontransfer.cloud.PhotoFile
import com.githin.nikontransfer.cloud.Provider
import com.githin.nikontransfer.cloud.StorageManagerApi
import com.githin.nikontransfer.cloud.UploadOptions
import com.githin.nikontransfer.cloud.Vault
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.LocalDate
import kotlin.random.Random

/**
 * An object removed on one device is gone on the others: its pixels go into the library before the
 * edit's record, are there for another device, and come from it before its edit is taken.
 * (What the model would draw is grey here: the model itself isn't downloaded for a test.)
 */
@RunWith(AndroidJUnit4::class)
@OptIn(StorageManagerApi::class)
class RemovedObjectsTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(context.cacheDir, "shutterkeep-removed-test")
    private val managerDir = File(context.cacheDir, "shutterkeep-removed-test-manager")
    private val folders: (AccountSecret) -> Provider? = { s -> if (s.provider == "folder") FolderProvider(File(root, s.id), s.label) else null }

    @Before
    fun setUp() {
        clean()
        Shutterkeep.providers = folders
        LibrarySettings.set(context, LibrarySettings.Values(mobileData = true))
    }

    @After
    fun tearDown() {
        clean()
        Shutterkeep.providers = DriveSync.defaultProvider()
        LibrarySettings.set(context, LibrarySettings.Values())
    }

    private fun clean() {
        Shutterkeep.unlink(context)
        CloudLibrary.records(context).clear()
        EditSync.states(context).clear()
        EditSync.outDir(context).deleteRecursively()
        root.deleteRecursively()
        managerDir.deleteRecursively()
    }

    /** What stands in the middle of photo [id] taken out, with grey drawn in its place. */
    private suspend fun remove(engine: ai.storyteller.lightcraft.engine.Engine, id: ULong): String {
        val (w, h) = 60 to 40
        val area = ByteArray(w * h) { if (it % w in 22..36 && it / w in 14..25) -1 else 0 }
        val job = engine.command { removalBegin(id, area, w.toUInt(), h.toUInt(), 0u, null) }
        while (true) {
            val step = job.next() ?: break
            val grey = java.nio.ByteBuffer.allocate(step.rgb.size).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            while (grey.hasRemaining()) grey.putFloat(0.5f)
            job.answer(grey.array())
        }
        assertEquals(1, engine.command { removalKeep(id, job, null) }.size)
        return engine.command { spots(id) }.single().patch!!
    }

    @Test
    fun aRemovedObjectIsGoneOnOtherDevicesToo() = runBlocking {
        File(root, "acct-a").mkdirs()
        val vault = Vault(Key(Random.nextBytes(32)), listOf(AccountSecret("acct-a", "folder", "Folder A", buildJsonObject { put("token", JsonPrimitive("test-a")) })))
        val tablet = DriveSync.open(vault, DriveSync.newDeviceId(), managerDir, folders).apply {
            pull()
            setAccountSettings("acct-a", AccountSettings(cap = 50L shl 20))
        }
        val shot = ByteArrayOutputStream().also { out ->
            Bitmap.createBitmap(600, 400, Bitmap.Config.ARGB_8888).apply {
                eraseColor(Color.rgb(40, 160, 60))
                for (y in 150..249) for (x in 230..359) setPixel(x, y, Color.RED)
            }.compress(Bitmap.CompressFormat.JPEG, 92, out)
        }.toByteArray()
        val sent = tablet.upload(PhotoFile("DSC_0500.JPG", ByteArraySource(shot), LocalDate.of(2026, 12, 7)), UploadOptions())
        tablet.save()
        TestShutterkeep.link(context, vault, folders)
        val engine = (context.applicationContext as LightcraftApplication).engine.await().getOrThrow()
        CloudLibrary.refresh(context, engine, force = true)
        val r = CloudLibrary.records(context).all().getValue(sent.entryId)
        val id = r.photo.toULong()
        CloudLibrary.fetch(context, engine, r.photo)
        CloudLibrary.install(context, engine, r.photo)
        val before = engine.command { editOf(id) }.develop

        // removed here: its pixels are in the library, and the edit that names them
        val name = remove(engine, id)
        val file = File(KeptPixels.folder(context), "$name.lcpatch")
        val pixels = file.readBytes()
        EditSync.collect(context, engine)
        EditSync.send(context, Shutterkeep.openLibrary(context, null))
        assertEquals(0, EditSync.waiting(context))
        tablet.pull()
        val mine = tablet.editRecords().map { EditRecord.decode(tablet.readEditRecord(it.id))!! }.single { it.photo == sent.entryId }
        assertEquals(setOf(name), KeptPixels.needed(mine.fields))
        assertEquals(setOf(name), tablet.keptPixels(sent.entryId).keys)
        assertTrue("the same pixels", tablet.readKeptPixels(sent.entryId, name)!!.contentEquals(pixels))

        // now as on another device: the photo without that edit or its pixels, and a later edit of it from the tablet
        engine.command { openPhoto(id); execute("spot.delete", """{"index": 0}""") }
        assertEquals(emptyList<Any>(), engine.command { spots(id) })
        EditSync.collect(context, engine)
        EditSync.send(context, Shutterkeep.openLibrary(context, null))
        assertTrue(file.delete())
        tablet.pull()
        val theirs = mine.copy(device = "dev-tablet", deviceName = "Tablet", modified = System.currentTimeMillis() + 5_000)
        tablet.writeEditRecord(DriveSync.editRecordId(sent.entryId, "dev-tablet"), theirs.encode())
        tablet.save()
        CloudLibrary.refresh(context, engine, force = true)
        assertEquals(name, engine.command { spots(id) }.single().patch)
        assertTrue("its pixels came along", file.readBytes().contentEquals(pixels))
        // and the photo is drawn with them: grey where the red thing stood
        val made = engine.command { renderThumbnail(id, 300u) }
        val at = ((made.height.toInt() / 2) * made.width.toInt() + made.width.toInt() / 2) * 4
        val (red, green) = (made.rgba[at].toInt() and 255) to (made.rgba[at + 1].toInt() and 255)
        assertTrue("red $red, green $green", kotlin.math.abs(red - green) < 40)

        assertTrue(before != engine.command { editOf(id) }.develop)
        engine.command { deletePermanently(listOf(id)) }
        Unit
    }
}

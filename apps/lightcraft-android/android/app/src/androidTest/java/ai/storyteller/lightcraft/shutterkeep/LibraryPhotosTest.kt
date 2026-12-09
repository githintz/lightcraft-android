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
import com.githin.nikontransfer.cloud.LinkCode
import com.githin.nikontransfer.cloud.Links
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.LocalDate
import kotlin.random.Random

/**
 * The library's photos in LightCraft, end to end: a photo Shutterlink put in the library (on two
 * folder "accounts" made here as Shutterkeep makes them) is listed in LightCraft with its preview
 * once linked; opening it downloads its original, the same bytes, which the engine then reads;
 * a photo LightCraft saved there itself isn't listed; and one taken out of the library leaves.
 */
@RunWith(AndroidJUnit4::class)
@OptIn(StorageManagerApi::class)
class LibraryPhotosTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(context.cacheDir, "shutterkeep-library-test")
    private val managerDir = File(context.cacheDir, "shutterkeep-library-test-manager")
    private val folders: (AccountSecret) -> Provider? = { s -> if (s.provider == "folder") FolderProvider(File(root, s.id), s.label) else null }

    private fun account(id: String) = AccountSecret(id, "folder", "Folder $id", buildJsonObject { put("token", JsonPrimitive("test-$id")) })

    private fun jpeg(w: Int, h: Int, color: Int): ByteArray {
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        return ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
    }

    @Before
    fun setUp() {
        root.deleteRecursively()
        managerDir.deleteRecursively()
        Shutterkeep.unlink(context)
        CloudLibrary.records(context).clear()
        Shutterkeep.providers = folders
    }

    @After
    fun tearDown() {
        Shutterkeep.unlink(context)
        CloudLibrary.records(context).clear()
        Shutterkeep.providers = DriveSync.defaultProvider()
        root.deleteRecursively()
        managerDir.deleteRecursively()
    }

    @Test
    fun libraryPhotosAreListedAndOpenWithTheirOriginals() = runBlocking {
        // the library as Shutterkeep has it, with a link for LightCraft and a limit on each account
        val ids = listOf("acct-a", "acct-b")
        ids.forEach { File(root, it).mkdirs() }
        val link = Links.create("LightCraft in a test", System.currentTimeMillis())
        val library = Vault(Key(Random.nextBytes(32)), ids.map(::account)).withLink(link)
        ids.forEach { Links.publish(FolderProvider(File(root, it)), Links.sealAll(library)) }
        val manager = DriveSync.open(library, DriveSync.newDeviceId(), managerDir, folders).apply {
            pull()
            ids.forEach { setAccountSettings(it, AccountSettings(cap = 50L shl 20)) }
            save()
        }
        // a photo from the camera, as Shutterlink saves one; and one LightCraft exported there
        val shot = jpeg(600, 400, Color.rgb(200, 80, 40))
        val sent = manager.upload(PhotoFile("DSC_0001.JPG", ByteArraySource(shot), LocalDate.of(2026, 12, 1)), UploadOptions())
        manager.upload(PhotoFile("IMG_0042.jpg", ByteArraySource(jpeg(64, 64, Color.BLUE)), LocalDate.of(2026, 12, 1)), UploadOptions(folder = Shutterkeep.FOLDER))
        manager.save()

        Shutterkeep.link(context, LinkCode(link.id, link.key, account("acct-a")).encode()).getOrThrow()
        val engine = (context.applicationContext as LightcraftApplication).engine.await().getOrThrow()
        CloudLibrary.refresh(context, engine, force = true)
        assertNull(CloudLibrary.status(context).value.problem)

        // listed: the camera's photo only, with its preview and shape, its original not here yet
        val records = CloudLibrary.records(context).all().values.toList()
        assertEquals(listOf("DSC_0001.JPG"), records.map { it.name })
        val r = records.single()
        assertEquals(sent.entryId, r.entry)
        assertTrue("a preview for the grid", CloudLibrary.previewFile(context, r.entry).isFile)
        assertTrue(CloudLibrary.cloudOnly(context, r.photo))
        val listed = engine.command { photo(r.photo.toULong()) }
        assertNotNull(listed)
        assertEquals(1.5, listed!!.aspect, 0.01)

        // opened: the original arrives, the same bytes, and the engine reads and renders it
        CloudLibrary.download(context, engine, r.photo)
        assertFalse(CloudLibrary.cloudOnly(context, r.photo))
        val original = CloudLibrary.originalFile(engine.libraryDir!!, r.entry, r.name)
        assertTrue("the same bytes", original.readBytes().contentEquals(shot))
        val read = engine.command { photo(r.photo.toULong()) }!!
        assertEquals(600u, read.width)
        assertEquals(400u, read.height)
        val thumb = engine.command { renderThumbnail(r.photo.toULong(), 128u) }
        assertTrue(thumb.width > 0u)

        // a photo taken out of the library and never opened here leaves LightCraft too
        val second = manager.upload(PhotoFile("DSC_0002.JPG", ByteArraySource(jpeg(400, 600, Color.GREEN)), LocalDate.of(2026, 12, 2)), UploadOptions())
        manager.save()
        CloudLibrary.refresh(context, engine, force = true)
        val r2 = CloudLibrary.records(context).all()[second.entryId]
        assertNotNull(r2)
        manager.deleteForever(listOf(second.entryId))
        manager.save()
        CloudLibrary.refresh(context, engine, force = true)
        assertNull(CloudLibrary.records(context).all()[second.entryId])
        assertNull(engine.command { photo(r2!!.photo.toULong()) })

        engine.command { deletePermanently(listOf(r.photo.toULong())) }
        Unit
    }
}

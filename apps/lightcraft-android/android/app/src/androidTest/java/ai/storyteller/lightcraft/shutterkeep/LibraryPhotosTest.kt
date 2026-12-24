package ai.storyteller.lightcraft.shutterkeep

import ai.storyteller.lightcraft.LightcraftApplication
import ai.storyteller.lightcraft.core.CloudPhoto
import ai.storyteller.lightcraft.core.PhotoFlag
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.githin.nikontransfer.cloud.AccountSecret
import com.githin.nikontransfer.cloud.AccountSettings
import com.githin.nikontransfer.cloud.ByteArraySource
import com.githin.nikontransfer.cloud.ClientAlbum
import com.githin.nikontransfer.cloud.ClientPhoto
import com.githin.nikontransfer.cloud.ClientSettings
import com.githin.nikontransfer.cloud.DriveSync
import com.githin.nikontransfer.cloud.FolderProvider
import com.githin.nikontransfer.cloud.Key
import com.githin.nikontransfer.cloud.LinkCode
import com.githin.nikontransfer.cloud.Links
import com.githin.nikontransfer.cloud.Listed
import com.githin.nikontransfer.cloud.PhotoFile
import com.githin.nikontransfer.cloud.Provider
import com.githin.nikontransfer.cloud.StorageManagerApi
import com.githin.nikontransfer.cloud.ThumbPacks
import com.githin.nikontransfer.cloud.UploadOptions
import com.githin.nikontransfer.cloud.Vault
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.json.JSONObject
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
 * Edits travel: another device's record is taken as a history step, and LightCraft's own reaches the library.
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
        EditSync.states(context).clear()
        EditSync.outDir(context).deleteRecursively()
        Shutterkeep.providers = folders
        // pictures are fetched whatever the emulator says of its network (none yet counts as metered)
        LibrarySettings.set(context, LibrarySettings.Values(mobileData = true))
    }

    @After
    fun tearDown() {
        Shutterkeep.unlink(context)
        CloudLibrary.records(context).clear()
        EditSync.states(context).clear()
        EditSync.outDir(context).deleteRecursively()
        Shutterkeep.providers = DriveSync.defaultProvider()
        LibrarySettings.set(context, LibrarySettings.Values())
        root.deleteRecursively()
        managerDir.deleteRecursively()
    }

    /** The library as Shutterkeep has it, with a link for LightCraft and a limit on each account: its manager's drive, and LightCraft's code. */
    private fun library(): Pair<DriveSync, LinkCode> {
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
        return manager to LinkCode(link.id, link.key, account("acct-a"))
    }

    @Test
    fun libraryPhotosAreListedAndOpenWithTheirOriginals() = runBlocking {
        val (manager, code) = library()
        // a photo from the camera, as Shutterlink saves one; and one LightCraft exported there
        val shot = jpeg(600, 400, Color.rgb(200, 80, 40))
        val sent = manager.upload(PhotoFile("DSC_0001.JPG", ByteArraySource(shot), LocalDate.of(2026, 12, 1)), UploadOptions())
        manager.upload(PhotoFile("IMG_0042.jpg", ByteArraySource(jpeg(64, 64, Color.BLUE)), LocalDate.of(2026, 12, 1)), UploadOptions(folder = Shutterkeep.FOLDER))
        manager.save()

        Shutterkeep.link(context, code.encode()).getOrThrow()
        val engine = (context.applicationContext as LightcraftApplication).engine.await().getOrThrow()
        CloudLibrary.refresh(context, engine, force = true)
        assertNull(CloudLibrary.status(context).value.problem)

        // listed: the camera's photo only, with its preview and shape, its original not here yet
        val records = CloudLibrary.records(context).all().values.toList()
        assertEquals(listOf("DSC_0001.JPG"), records.map { it.name })
        val r = records.single()
        assertEquals(sent.entryId, r.entry)
        assertTrue("a preview for the grid (${CloudLibrary.status(context).value}, bulk allowed: ${LibrarySettings.bulkAllowed(context)})", CloudLibrary.previewFile(context, r.entry).isFile)
        assertTrue(CloudLibrary.cloudOnly(context, r.photo))
        val listed = engine.command { photo(r.photo.toULong()) }
        assertNotNull(listed)
        assertEquals(1.5, listed!!.aspect, 0.01)

        // opened: at once from its preview, edited there while the original downloads
        assertTrue("edited from its preview", CloudLibrary.quickProxy(context, engine, r.photo))
        assertTrue(engine.command { renderThumbnail(r.photo.toULong(), 128u) }.width > 0u)
        engine.command { execute("photo.rate", """{"ids":[${r.photo}],"rating":4}""") }
        CloudLibrary.fetch(context, engine, r.photo)
        assertTrue("downloaded, not used yet", CloudLibrary.fetched(context, engine, r.photo))
        assertTrue(CloudLibrary.cloudOnly(context, r.photo))
        // full quality: the original arrives, the same bytes, and the engine reads and renders it
        CloudLibrary.install(context, engine, r.photo)
        assertFalse(CloudLibrary.cloudOnly(context, r.photo))
        assertEquals("the edit made on the preview stays", 4.toUByte(), engine.command { photo(r.photo.toULong()) }!!.rating)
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

    /**
     * After a restart the pictures of the tiles on screen come at once: they don't wait for the link
     * to be checked or the newest index to be read (which here never end, as on a bad connection),
     * and one small picture brings the ones packed beside it.
     */
    /** Shutterkeep's "Edit in LightCraft": that photo opens in the editor, also one LightCraft hasn't brought in yet. */
    @Test
    fun aPhotoShutterkeepAsksForOpensInTheEditor() = runBlocking {
        val (manager, code) = library()
        val sent = manager.upload(PhotoFile("DSC_0007.JPG", ByteArraySource(jpeg(600, 400, Color.rgb(20, 90, 60))), LocalDate.of(2026, 12, 5)), UploadOptions())
        manager.save()
        Shutterkeep.link(context, code.encode()).getOrThrow()
        (context.applicationContext as LightcraftApplication).engine.await().getOrThrow()

        val ask = android.content.Intent("ai.storyteller.lightcraft.EDIT_LIBRARY_PHOTO").setPackage(context.packageName)
            .addCategory(android.content.Intent.CATEGORY_DEFAULT).putExtra("entry", sent.entryId)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        val activity = InstrumentationRegistry.getInstrumentation().startActivitySync(ask) as ai.storyteller.lightcraft.MainActivity
        try {
            var opened: ULong? = null
            withTimeout(90_000) {
                while (opened == null) {
                    InstrumentationRegistry.getInstrumentation().runOnMainSync {
                        opened = androidx.lifecycle.ViewModelProvider(activity)[ai.storyteller.lightcraft.ui.AppViewModel::class.java].editor?.photoId
                    }
                    delay(250)
                }
            }
            assertEquals(CloudLibrary.records(context).all().getValue(sent.entryId).photo.toULong(), opened)
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync { activity.finish() }
        }
    }

    @Test
    fun tilesGetTheirPicturesBeforeTheLibraryIsBroughtUpToDate() = runBlocking {
        val (manager, code) = library()
        val sent = (1..3).map { n ->
            manager.upload(PhotoFile("DSC_020$n.JPG", ByteArraySource(jpeg(600, 400, Color.rgb(60 * n, 80, 40))), LocalDate.of(2026, 12, 4)), UploadOptions())
        }
        val small = sent.map { manager.manifest.get(it.entryId)!!.content!!.hex to jpeg(160, 107, Color.GRAY) }
        assertEquals(3, manager.storeThumbPack(small, tier = ThumbPacks.Tier.SMALL).size)
        manager.save()
        Shutterkeep.link(context, code.encode()).getOrThrow()
        val engine = (context.applicationContext as LightcraftApplication).engine.await().getOrThrow()
        CloudLibrary.refresh(context, engine, force = true)
        assertNull(CloudLibrary.status(context).value.problem)
        val records = sent.map { CloudLibrary.records(context).all().getValue(it.entryId) }
        // the pictures gone, and LightCraft started again with accounts that never answer a listing
        for (r in records) {
            CloudLibrary.previewFile(context, r.entry).delete()
            CloudLibrary.smallFile(context, r.entry).delete()
        }
        val never = java.util.concurrent.CountDownLatch(1)
        Shutterkeep.providers = { s ->
            folders(s)?.let { real ->
                object : Provider by real {
                    override fun list(prefix: String): List<Listed> {
                        never.await()
                        return real.list(prefix)
                    }
                }
            }
        }
        CloudLibrary.forgetOpen()
        val refresh = launch(Dispatchers.IO) { CloudLibrary.refresh(context, engine, force = true) }
        try {
            delay(300) // the refresh is under way, waiting for the accounts
            assertTrue(withTimeout(20_000) { CloudLibrary.smallNow(context, records[0].photo) })
            for (r in records) assertTrue("${r.name}'s small picture came along", CloudLibrary.smallFile(context, r.entry).isFile)
            assertTrue(withTimeout(20_000) { CloudLibrary.pictureNow(context, records[1].photo) })
            assertTrue(CloudLibrary.previewFile(context, records[1].entry).isFile)
            assertTrue("the refresh still waits", refresh.isActive)
            // the log its user can share says so
            val log = ai.storyteller.lightcraft.engine.AppLog.pictures.text()
            assertTrue(log.takeLast(3000), "DSC_0202.JPG: begun after" in log && "DSC_0202.JPG: picture from its file" in log)
            val report = CloudLibrary.pictureReport(context)
            assertTrue(report, "without a picture here; " in report)
        } finally {
            never.countDown()
            refresh.join()
        }
        engine.command { deletePermanently(records.map { it.photo.toULong() }) }
        Unit
    }

    /** Photos added without being noted (LightCraft stopped in between) are found again, not added twice. */
    @Test
    fun anImportCutShortLeavesNoSecondCopies() = runBlocking {
        val (manager, code) = library()
        val sent = (1..2).map { n ->
            manager.upload(PhotoFile("DSC_030$n.JPG", ByteArraySource(jpeg(600, 400, Color.rgb(40, 60 * n, 90))), LocalDate.of(2026, 12, 5)), UploadOptions())
        }
        manager.save()
        Shutterkeep.link(context, code.encode()).getOrThrow()
        val engine = (context.applicationContext as LightcraftApplication).engine.await().getOrThrow()
        CloudLibrary.refresh(context, engine, force = true)
        val records = CloudLibrary.records(context)
        val before = sent.map { records.all().getValue(it.entryId) }
        // the first photo's record lost; a second copy of the other
        records.remove(listOf(before[0].entry))
        val again = CloudPhoto(CloudLibrary.originalFile(engine.libraryDir!!, before[1].entry, before[1].name).path, before[1].name, false, 384u, 256u, null, 1000u)
        val copy = engine.command { addCloudPhotos(listOf(again)) }.single()
        CloudLibrary.refresh(context, engine, force = true)
        assertNull(CloudLibrary.status(context).value.problem)
        assertEquals("followed again, not added again", before[0].photo, records.all().getValue(before[0].entry).photo)
        assertEquals(before[1].photo, records.all().getValue(before[1].entry).photo)
        assertNull("the second copy left", engine.command { photo(copy) })
        assertNotNull(engine.command { photo(before[1].photo.toULong()) })
        engine.command { deletePermanently(before.map { it.photo.toULong() }) }
        Unit
    }

    @Test
    fun editsTravelBetweenDevices() = runBlocking {
        val (tablet, code) = library()
        val shot = jpeg(600, 400, Color.rgb(40, 80, 200))
        val sent = tablet.upload(PhotoFile("DSC_0100.JPG", ByteArraySource(shot), LocalDate.of(2026, 12, 3)), UploadOptions())
        tablet.save()
        Shutterkeep.link(context, code.encode()).getOrThrow()
        val engine = (context.applicationContext as LightcraftApplication).engine.await().getOrThrow()
        CloudLibrary.refresh(context, engine, force = true)
        val r = CloudLibrary.records(context).all().getValue(sent.entryId)
        val id = r.photo.toULong()

        // the "tablet" (another device on the library) edits it: brighter, three stars, a pick
        val ours = engine.command { editOf(id) }
        val develop = JSONObject(ours.develop).apply { getJSONObject("light").put("exposure", 0.8) }
        val theirs = EditRecord(
            sent.entryId, r.content, "dev-tablet", "Tablet", System.currentTimeMillis(),
            EditFields(develop.toString(), 3, "pick", null, true), "0.20.0",
        )
        tablet.pull()
        tablet.writeEditRecord(DriveSync.editRecordId(sent.entryId, "dev-tablet"), theirs.encode())
        tablet.save()

        // LightCraft takes it at its next refresh, as a step in the photo's history
        CloudLibrary.refresh(context, engine, force = true)
        val taken = engine.command { editOf(id) }
        assertEquals(0.8, JSONObject(taken.develop).getJSONObject("light").getDouble("exposure"), 1e-9)
        assertEquals(3, taken.rating.toInt())
        assertEquals(PhotoFlag.PICK, taken.flag)
        assertEquals("From Tablet", engine.command { history().undo })

        // carrying on here: five stars; the record reaches the library for the tablet
        engine.command { execute("photo.rate", JSONObject().put("ids", org.json.JSONArray().put(id.toLong())).put("rating", 5).toString()) }
        assertEquals(1, EditSync.collect(context, engine))
        // sent (by the worker the queueing started, or here)
        EditSync.send(context, Shutterkeep.openLibrary(context, null))
        assertEquals(0, EditSync.waiting(context))
        tablet.pull()
        val mine = tablet.editRecords().map { it.id }.single { it != DriveSync.editRecordId(sent.entryId, "dev-tablet") }
        val back = EditRecord.decode(tablet.readEditRecord(mine))!!
        assertEquals(sent.entryId, back.photo)
        assertEquals(5, back.fields.rating)
        assertEquals(0.8, JSONObject(back.fields.develop).getJSONObject("light").getDouble("exposure"), 1e-9)
        assertTrue(back.modified >= theirs.modified)

        // nothing more to send, and its own record isn't taken back
        assertEquals(0, EditSync.collect(context, engine))
        CloudLibrary.refresh(context, engine, force = true)
        assertEquals(5, engine.command { editOf(id) }.rating.toInt())

        engine.command { deletePermanently(listOf(id)) }
        Unit
    }

    /**
     * A client album waits for an edit that is only settings: asked, LightCraft saves it as a file
     * in the album's Edited folder and says which one; a photo without an edit is said to have none.
     */
    @Test
    fun editsAreSavedForAClientAlbum() = runBlocking {
        val (manager, code) = library()
        val sent = (1..2).map { n ->
            manager.upload(PhotoFile("DSC_040$n.JPG", ByteArraySource(jpeg(600, 400, Color.rgb(90, 80, 40 * n))), LocalDate.of(2026, 12, 6)), UploadOptions())
        }
        manager.save()
        Shutterkeep.link(context, code.encode()).getOrThrow()
        val engine = (context.applicationContext as LightcraftApplication).engine.await().getOrThrow()
        CloudLibrary.refresh(context, engine, force = true)
        val r = CloudLibrary.records(context).all().getValue(sent[0].entryId)
        val develop = JSONObject(engine.command { editOf(r.photo.toULong()) }.develop).apply { getJSONObject("light").put("exposure", 2.0) }
        manager.pull()
        val edit = EditRecord(r.entry, r.content, "dev-tablet", "Tablet", System.currentTimeMillis(), EditFields(develop.toString(), 0, "none", null, true), "0.20.0")
        manager.writeEditRecord(DriveSync.editRecordId(r.entry, "dev-tablet"), edit.encode())
        manager.writeClientRecord(
            ClientAlbum("00112233445566778899aabbccddeeff", 1, ClientSettings("For a client", at = 1), photos = sent.mapIndexed { i, x -> x.entryId to ClientPhoto(x.entryId, 5, null, order = i) }.toMap()),
        )
        manager.save()

        context.sendBroadcast(android.content.Intent(ClientEditsWorker.NUDGE).setPackage(context.packageName))
        val album = withTimeout(120_000) {
            var a: ClientAlbum
            do {
                delay(1_000)
                manager.pull()
                a = ClientAlbum.combine(manager.clientRecords().mapNotNull { ClientAlbum.decode(manager.readClientRecord(it.id)) }).values.single()
            } while (a.wanted.any(a::waiting))
            a
        }
        val file = manager.manifest.get(album.sourceOf(album.wanted[0])!!)!!
        assertEquals("DSC_0401.jpg", file.name)
        assertEquals("Edited", manager.manifest.get(file.parent!!)!!.name)
        val bytes = manager.fleet.restore(file)
        val made = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        assertEquals(600 to 400, made.width to made.height)
        assertTrue("two stops brighter", Color.red(made.getPixel(300, 200)) > 130)
        assertNull(album.sourceOf(album.wanted[1]))
        assertNotNull(album.problem(album.wanted[1]))
        engine.command { deletePermanently(CloudLibrary.records(context).all().values.map { it.photo.toULong() }) }
        Unit
    }
}

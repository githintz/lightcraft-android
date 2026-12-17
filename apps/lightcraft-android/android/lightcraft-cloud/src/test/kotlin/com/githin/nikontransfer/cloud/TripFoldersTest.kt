package com.githin.nikontransfer.cloud

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Trips as Shutterlink uses them: picked, started and grown, saved for Shutterkeep and other devices. */
class TripFoldersTest {
    @TempDir
    lateinit var temp: File

    private fun library(): File = File(temp, "library").also { dest ->
        File(javaClass.getResource("/lightcraft-library")!!.toURI()).copyRecursively(dest)
    }

    private fun open(dir: File, device: String): DriveSync {
        val vault = Vault.open(File(dir, "acct-a/vault.enc").readBytes(), "correct horse battery")
        return DriveSync.open(vault, device, File(temp, "phone-$device"), { s -> if (s.provider == "folder") FolderProvider(File(dir, s.id), s.label) else null })
            .also { it.pull() }
    }

    private val options = UploadOptions(folder = "Photos")

    private fun shoot(sync: DriveSync, name: String, day: String) {
        sync.upload(PhotoFile(name, ByteArraySource("$name $day".toByteArray()), LocalDate.parse(day)), options)
    }

    @Test
    fun `a trip started from Shutterlink takes its days and reaches another device`() {
        val dir = library()
        val phone = open(dir, "dev-shutterlinktrip01")
        shoot(phone, "a.jpg", "2026-03-01") // before the trip
        shoot(phone, "b.jpg", "2026-03-04")
        shoot(phone, "c.jpg", "2026-03-05")
        phone.save()

        val trips = TripFolders.sync(phone, TripFolders.Change.Start("Iceland 2026", LocalDate.parse("2026-03-04")), today = LocalDate.parse("2026-03-06"), now = 1000)
        val iceland = trips.single()
        assertEquals("Iceland 2026", iceland.name)
        assertTrue(iceland.growing)
        assertEquals(2, iceland.days)
        assertEquals(LocalDate.parse("2026-03-04"), iceland.first)
        assertEquals(3, iceland.dayNumber(LocalDate.parse("2026-03-06")))

        // Shutterkeep (another device) reads the same trip, with the two days in it
        val other = open(dir, "dev-shutterkeeptrip01")
        val folders = TripFolders.read(other)
        val f = folders.live().single()
        assertEquals("Iceland 2026", f.name)
        assertEquals(2, f.albums.size)
        assertEquals(f.id, folders.growing()?.id)

        // the next day's photos join it on the next pass
        shoot(phone, "d.jpg", "2026-03-06")
        phone.save()
        assertEquals(3, TripFolders.sync(phone, null, today = LocalDate.parse("2026-03-06"), now = 2000).single().days)
    }

    @Test
    fun `picking another trip or none moves the switch, and nothing else changes`() {
        val dir = library()
        val phone = open(dir, "dev-shutterlinktrip02")
        shoot(phone, "a.jpg", "2026-03-01")
        phone.save()
        TripFolders.sync(phone, TripFolders.Change.Start("Dolomites", LocalDate.parse("2026-03-01")), today = LocalDate.parse("2026-03-01"), now = 1000)
        val second = TripFolders.sync(phone, TripFolders.Change.Start("Venice", LocalDate.parse("2026-03-10")), today = LocalDate.parse("2026-03-10"), now = 2000)
        assertEquals(listOf("Venice", "Dolomites"), second.map { it.name }, "the trip going on now first")
        assertEquals(listOf(true, false), second.map { it.growing })

        // back to the Dolomites weeks later: a new stretch, counted from today
        val dolomites = second.first { it.name == "Dolomites" }
        val back = TripFolders.sync(phone, TripFolders.Change.Pick(dolomites.id), today = LocalDate.parse("2026-04-02"), now = 3000)
        assertEquals("Dolomites", back.first().name)
        assertEquals(1, back.first().dayNumber(LocalDate.parse("2026-04-02")))
        assertEquals(1, back.first().days, "its old day stays in it")

        val none = TripFolders.sync(phone, TripFolders.Change.NoTrip, today = LocalDate.parse("2026-04-02"), now = 4000)
        assertTrue(none.none { it.growing })
        assertNull(TripFolders.read(open(dir, "dev-shutterkeeptrip02")).growing())
        assertEquals(2, none.size, "no trip is deleted")
    }

    @Test
    fun `a trip of past days only takes them and leaves the trip going on now alone`() {
        val dir = library()
        val phone = open(dir, "dev-shutterlinktrip03")
        shoot(phone, "a.jpg", "2026-02-01")
        shoot(phone, "b.jpg", "2026-02-02")
        shoot(phone, "c.jpg", "2026-03-01")
        phone.save()
        TripFolders.sync(phone, TripFolders.Change.Start("Now", LocalDate.parse("2026-03-01")), today = LocalDate.parse("2026-03-01"), now = 1000)
        val trips = TripFolders.sync(phone, TripFolders.Change.Start("February", LocalDate.parse("2026-02-01"), addNewDays = false), today = LocalDate.parse("2026-03-01"), now = 2000)
        val feb = trips.first { it.name == "February" }
        assertEquals(LocalDate.parse("2026-02-02"), feb.last)
        assertEquals(2, feb.days)
        assertEquals("Now", trips.first { it.growing }.name)
    }
}

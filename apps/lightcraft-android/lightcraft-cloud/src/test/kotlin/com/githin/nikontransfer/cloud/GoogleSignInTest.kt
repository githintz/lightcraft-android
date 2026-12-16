package com.githin.nikontransfer.cloud

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.time.LocalDate
import java.util.Base64
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GoogleSignInTest {
    @TempDir
    lateinit var temp: File

    private val client = GoogleClient("123-abc.apps.googleusercontent.com", "GOCSPX-secret")

    @Test
    fun `the client file Google Cloud offers is read`() {
        val c = GoogleClient.fromJson("""{"installed":{"client_id":"123-abc.apps.googleusercontent.com","project_id":"p","client_secret":"GOCSPX-x","redirect_uris":["http://localhost"]}}""")
        assertEquals(GoogleClient("123-abc.apps.googleusercontent.com", "GOCSPX-x"), c)
        assertFailsWith<CloudException.Unsupported> { GoogleClient.fromJson("""{"web":{"client_id":"123-abc.apps.googleusercontent.com"}}""") }
        assertFailsWith<CloudException.InvalidName> { GoogleClient.fromJson("hello") }
    }

    private fun query(url: String) = URI(url).rawQuery.split('&').associate { val (k, v) = it.split('=', limit = 2); k to URLDecoder.decode(v, "UTF-8") }

    private fun browse(url: String): Pair<Int, String> {
        val c = URI(url).toURL().openConnection() as HttpURLConnection
        return c.responseCode to ((if (c.responseCode >= 400) c.errorStream else c.inputStream)?.readBytes()?.decodeToString() ?: "")
    }

    @Test
    fun `sign in, make a library on the Drive, and upload into it`() {
        FakeDrive().use { drive ->
            val signIn = GoogleSignIn(client, tokenUrl = "${drive.url}/token")
            val q = query(signIn.authorizeUrl)
            assertEquals(GoogleDriveProvider.SCOPE, q["scope"])
            assertEquals("offline", q["access_type"])
            assertEquals(signIn.redirectUri, q["redirect_uri"])
            assertTrue(signIn.redirectUri.startsWith("http://127.0.0.1:"))

            // the browser: first a favicon, then a stale page, then Google's redirect
            val pages = ArrayList<Pair<Int, String>>()
            val browser = thread {
                pages += browse("${signIn.redirectUri}/favicon.ico")
                pages += browse("${signIn.redirectUri}/?code=old&state=nope")
                pages += browse("${signIn.redirectUri}/?code=4%2Fabc&state=${q["state"]}&scope=x")
            }
            val code = signIn.waitForCode(10_000) { ok, msg -> "<p>$ok $msg</p>" }
            browser.join()
            signIn.close()
            assertEquals("4/abc", code)
            assertEquals(listOf(404, 400, 200), pages.map { it.first })
            assertEquals("<p>true Signed in.</p>", pages[2].second)

            val refresh = signIn.exchange(UrlConnectionHttp(), code)
            assertEquals("rt-from-4/abc", refresh)
            val sent = drive.tokenRequests.last()
            val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(sent.getValue("code_verifier").toByteArray()))
            assertEquals(q["code_challenge"], challenge, "PKCE")
            assertEquals("GOCSPX-secret", sent["client_secret"])

            val account = NewLibrary.googleAccount(client, refresh, "me@example.com", "${drive.url}/token", drive.url)
            val provider = GoogleDriveProvider(GoogleDriveConfig.fromJson(account.config), account.label, sleep = {})
            assertEquals("me@example.com", provider.userEmail())
            assertNull(NewLibrary.existingVault(provider))
            assertTrue(Regex("acc-[0-9a-f]{12}").matches(account.id))
            assertFailsWith<CloudException.Unsupported> { NewLibrary.create(provider, account, "short", VaultParams.TEST) }

            val sealed = NewLibrary.create(provider, account, "a long passphrase", VaultParams.TEST)
            val folder = drive.files.values.single { it.name == "LightCraft" && it.parents == listOf("root") }
            assertEquals(sealed.toList(), drive.files.values.single { it.name == "vault.enc" }.also { assertEquals(listOf(folder.id), it.parents) }.data.toList())
            val marker = Json.parseToJsonElement(drive.files.values.single { it.name == "account.json" }.data.decodeToString()).jsonObject
            assertEquals(account.id, marker["id"]!!.jsonPrimitive.content)
            assertNotNull(NewLibrary.existingVault(provider))
            assertFailsWith<CloudException.Unsupported> { NewLibrary.create(provider, account, "a long passphrase", VaultParams.TEST) }

            // a week later (Testing ends sign-ins): a new sign-in renews the one in the library
            val again = NewLibrary.renewSignIn(provider, sealed, "a long passphrase", client, "rt-new", Random.SECURE, VaultParams.TEST)
            val renewed = Vault.open(drive.files.values.single { it.name == "vault.enc" }.data, "a long passphrase")
            assertEquals(again.toList(), drive.files.values.single { it.name == "vault.enc" }.data.toList())
            assertEquals("rt-new", renewed.accounts.single().config["refresh_token"]!!.jsonPrimitive.content)
            assertEquals(account.id, renewed.accounts.single().id)
            assertEquals(Vault.open(sealed, "a long passphrase").dataKey, renewed.dataKey)
            assertFailsWith<CloudException.WrongPassphrase> { NewLibrary.renewSignIn(provider, again, "not it at all", client, "rt-x") }
            // another OAuth client than the library's: left as it is
            assertEquals(again.toList(), NewLibrary.renewSignIn(provider, again, "a long passphrase", GoogleClient("999-other.apps.googleusercontent.com", null), "rt-y").toList())

            // the phone then works with it as with LightCraft's own vault
            val vault = Vault.open(again, "a long passphrase")
            assertEquals(listOf(account.id), vault.accounts.map { it.id })
            val sync = DriveSync.open(vault, "dev-phone", File(temp, "state"), DriveSync.defaultProvider())
            sync.pull()
            val r = sync.upload(PhotoFile("DSC_0001.JPG", ByteArraySource(ByteArray(3000) { 7 }), LocalDate.of(2026, 12, 7)), UploadOptions())
            sync.save()
            assertEquals(listOf("Shutterlink", "2026", "2026-12-07", "DSC_0001.JPG"), r.path)
            assertTrue(drive.named("manifest/snapshot-").isNotEmpty())
        }
    }

    @Test
    fun `a renewed sign-in keeps the manager's accounts and goes to every account`() {
        FakeDrive().use { drive ->
            val pass = "a long passphrase"
            val account = NewLibrary.googleAccount(client, "rt-old", "me@example.com", "${drive.url}/token", drive.url)
            val provider = GoogleDriveProvider(GoogleDriveConfig.fromJson(account.config), account.label, sleep = {})
            val created = NewLibrary.create(provider, account, pass, VaultParams.TEST)
            val key = Vault.open(created, pass).dataKey
            fun folder(id: String) = AccountSecret(id, "folder", id, buildJsonObject {})
            val folders = listOf("acc-b", "acc-c", "acc-d", "acc-e").associateWith { FolderProvider(File(temp, it).also(File::mkdirs)) }
            // the Drive's copy (this sign-in expired, so the manager couldn't write there): b, c and d
            val old = Vault(key, listOf(account, folder("acc-b"), folder("acc-c"), folder("acc-d"))).seal(pass, VaultParams.TEST)
            provider.put(ObjectName.VAULT, ByteArraySource(old))
            // Shutterkeep since added e, and removed d (its library deleted)
            val manager = Vault(key, listOf(account, folder("acc-b"), folder("acc-c"), folder("acc-e")), listOf("acc-d")).seal(pass, VaultParams.TEST)
            for (id in listOf("acc-b", "acc-c", "acc-e")) folders.getValue(id).put(ObjectName.VAULT, ByteArraySource(manager))

            val sealed = NewLibrary.renewSignIn(provider, old, pass, client, "rt-new", Random.SECURE, VaultParams.TEST) { folders[it.id] }
            val v = Vault.open(sealed, pass)
            assertEquals(listOf(account.id, "acc-b", "acc-c", "acc-e"), v.accounts.map { it.id })
            assertEquals(listOf("acc-d"), v.removed)
            assertEquals("rt-new", v.accounts.first().config["refresh_token"]!!.jsonPrimitive.content)
            // written to the Drive and to the other accounts, not to the removed one
            assertEquals(sealed.toList(), drive.files.values.single { it.name == "vault.enc" }.data.toList())
            for (id in listOf("acc-b", "acc-c", "acc-e")) assertEquals(sealed.toList(), VaultCopies.read(folders.getValue(id))!!.toList())
            assertNull(VaultCopies.read(folders.getValue("acc-d")))

            // signed in again with the same sign-in: nothing to change
            assertEquals(sealed.toList(), NewLibrary.renewSignIn(provider, sealed, pass, client, "rt-new", Random.SECURE, VaultParams.TEST) { folders[it.id] }.toList())
        }
    }

    @Test
    fun `idle connections the browser opened ahead don't hold up the redirect`() {
        val signIn = GoogleSignIn(client)
        val state = query(signIn.authorizeUrl).getValue("state")
        val port = signIn.redirectUri.substringAfterLast(':').toInt()
        // preconnects: open, then send nothing (as Chrome does), more than the old backlog of 4
        val idle = List(6) { java.net.Socket("127.0.0.1", port) }
        var page: Pair<Int, String>? = null
        val browser = thread { page = browse("${signIn.redirectUri}/?code=c1&state=$state") }
        val started = System.currentTimeMillis()
        val code = signIn.waitForCode(10_000) { ok, msg -> "$ok $msg" }
        browser.join()
        idle.forEach { it.close() }
        assertEquals("c1", code)
        assertEquals(200, page!!.first)
        assertTrue(System.currentTimeMillis() - started < 5_000, "answered without waiting on the idle connections")
    }

    @Test
    fun `a refused sign-in says so`() {
        GoogleSignIn(client).use { signIn ->
            val state = query(signIn.authorizeUrl).getValue("state")
            val browser = thread { browse("${signIn.redirectUri}/?error=access_denied&state=$state") }
            assertFailsWith<CloudException.Denied> { signIn.waitForCode(10_000) { _, m -> m } }
            browser.join()
        }
    }
}

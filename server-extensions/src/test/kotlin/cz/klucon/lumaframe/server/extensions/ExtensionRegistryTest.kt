/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions

import cz.klucon.lumaframe.server.domain.Library
import cz.klucon.lumaframe.server.domain.LibraryType
import cz.klucon.lumaframe.server.platform.SecretBox
import cz.klucon.lumaframe.server.storage.Database
import cz.klucon.lumaframe.server.storage.EventText
import cz.klucon.lumaframe.server.storage.ExtensionStore
import cz.klucon.lumaframe.server.storage.TestDatabase
import java.net.URI
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A test image provider with a required API key. */
private class FakeCovers : ImageProvider {
    override val manifest =
        ExtensionManifest(
            id = "fake-covers",
            name = "Fake Covers",
            version = "1.0",
            author = "Test",
            homepage = null,
            description = mapOf("cs" to "Obaly", "en" to "Covers"),
            points = setOf(ExtensionPoint.IMAGES),
            libraryTypes = setOf(LibraryType.MUSIC),
            domains = listOf("example.org"),
            settings =
                listOf(
                    SettingSpec("apiKey", SettingType.SECRET, required = true),
                    SettingSpec("size", SettingType.CHOICE, default = "500", choices = listOf("250", "500", "1200")),
                ),
        )

    override fun images(
        request: ImageRequest,
        context: ExtensionContext,
    ): List<RemoteImage> {
        check(request.title != "chyba") { "crashed" }
        return listOf(RemoteImage("poster", "https://example.org/${context.setting("size")}?key=${context.setting("apiKey")}"))
    }

    override fun test(context: ExtensionContext): String? = if (context.setting("apiKey") == "dobry") null else "Invalid key"
}

class ExtensionRegistryTest {
    private val dir = createTempDirectory("lumaframe-ext")
    private lateinit var db: Database

    @AfterTest
    fun cleanUp() {
        if (::db.isInitialized) db.close()
        dir.toFile().deleteRecursively() // only the test's own temporary folder
    }

    private fun registry(): Pair<ExtensionRegistry, ExtensionStore> {
        db = TestDatabase.fresh()
        val store = ExtensionStore(db.dataSource)
        return ExtensionRegistry(listOf(FakeCovers()), store, SecretBox.openOrCreate(dir), "test") to store
    }

    private val music = Library(1, "Hudba", LibraryType.MUSIC, emptyList())
    private val movies = Library(2, "Filmy", LibraryType.MOVIES, emptyList())

    @Test
    fun disabledAfterInstallAndEnablingNeedsKey() {
        val (r, _) = registry()
        val view = r.list().single()
        assertFalse(view.enabled, "the add-on is disabled after installation")
        assertEquals("500", view.settings["size"], "default value")
        assertTrue(r.active(ImageProvider::class.java, music).isEmpty())
        val e = assertFailsWith<InvalidExtensionException> { r.update("fake-covers", ExtensionChange(enabled = true)) }
        assertEquals("setting-required", e.reason)
        assertFailsWith<InvalidExtensionException> { r.update("fake-covers", ExtensionChange(settings = mapOf("size" to "999"))) }
        assertFailsWith<InvalidExtensionException> { r.update("fake-covers", ExtensionChange(settings = mapOf("neznamy" to "x"))) }
    }

    @Test
    fun secretsEncryptedAndLibraries() {
        val (r, store) = registry()
        val view = r.update("fake-covers", ExtensionChange(enabled = true, settings = mapOf("apiKey" to "dobry", "size" to "1200")))!!
        assertEquals(setOf("apiKey"), view.secretsSet)
        assertFalse("apiKey" in view.settings, "secrets are not returned in the admin state")
        val sealed = store.get("fake-covers")!!.sealedSecrets.getValue("apiKey")
        assertTrue(sealed.startsWith("v1:") && "dobry" !in sealed, "encrypted in the database")
        val (ext, ctx) = r.active(ImageProvider::class.java, music).single()
        assertEquals(
            "https://example.org/1200?key=dobry",
            ext.images(ImageRequest("album", "Album", null, null, emptyMap()), ctx).single().url,
        )
        assertTrue(r.active(ImageProvider::class.java, movies).isEmpty(), "a music add-on does not serve movies")
        r.update("fake-covers", ExtensionChange(libraryIds = listOf(99)))
        assertTrue(r.active(ImageProvider::class.java, music).isEmpty(), "only selected libraries")
        assertFailsWith<InvalidExtensionException> { r.update("fake-covers", ExtensionChange(libraryIds = emptyList())) }
        assertFailsWith<InvalidExtensionException>("an enabled add-on must not lose a required key") {
            r.update("fake-covers", ExtensionChange(settings = mapOf("apiKey" to null)))
        }
        r.update("fake-covers", ExtensionChange(enabled = false, allLibraries = true, settings = mapOf("apiKey" to null)))
        assertEquals(emptySet(), r.get("fake-covers")!!.secretsSet, "a null secret deletes")
    }

    @Test
    fun addonErrorIsLoggedAndConnectionTest() {
        val (r, _) = registry()
        r.update("fake-covers", ExtensionChange(enabled = true, settings = mapOf("apiKey" to "spatny")))
        val (ext, ctx) = r.active(ImageProvider::class.java, music).single()
        val what = EventText.of("addon.op.images", "Images: {title}", "title" to "Album")
        assertNull(r.call(ext, what) { ext.images(ImageRequest("album", "chyba", null, null, emptyMap()), ctx) })
        val error = r.get("fake-covers")!!.lastError?.text
        assertEquals(EventText("addon.op.images", mapOf("title" to "Album", "error" to "crashed"), "Images: Album: crashed"), error)
        assertEquals("Invalid key", r.test("fake-covers"))
        assertEquals(
            listOf("addon.test-failed", "addon.op.images", "addon.enabled"),
            r.events("fake-covers", 10).map { it.text.code },
        )
        assertEquals(
            "Test: Invalid key",
            r
                .events("fake-covers", 10)
                .first()
                .text.message,
        )
    }

    @Test
    fun metadataLanguageFromLibraryOtherwiseServer() {
        db = TestDatabase.fresh()
        val r =
            ExtensionRegistry(listOf(FakeCovers()), ExtensionStore(db.dataSource), SecretBox.openOrCreate(dir), "test") { lib ->
                (lib?.metadataLanguage ?: "cs") to "CZ"
            }
        r.update("fake-covers", ExtensionChange(enabled = true, settings = mapOf("apiKey" to "k")))
        assertEquals(
            "cs",
            r
                .active(ImageProvider::class.java, music)
                .single()
                .second.language,
            "by the server",
        )
        val english = music.copy(metadataLanguage = "en")
        assertEquals(
            "en",
            r
                .active(ImageProvider::class.java, english)
                .single()
                .second.language,
            "library exception",
        )
    }

    @Test
    fun httpOnlyToDeclaredDomainsOverHttps() {
        val http = ExtensionHttp(listOf("example.org"), "test")
        assertTrue(http.allowed(URI("https://example.org/a")))
        assertTrue(http.allowed(URI("https://api.example.org/a")))
        assertFalse(http.allowed(URI("http://example.org/a")), "HTTPS only")
        assertFalse(http.allowed(URI("https://example.org.zlo.cz/a")))
        assertFalse(http.allowed(URI("https://notexample.org/a")))
        assertFailsWith<DomainNotAllowedException> { http.get("https://jinde.cz/") }
    }
}

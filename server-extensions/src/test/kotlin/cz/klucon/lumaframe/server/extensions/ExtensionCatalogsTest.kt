/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions

import cz.klucon.lumaframe.server.domain.LibraryType
import cz.klucon.lumaframe.server.storage.Database
import cz.klucon.lumaframe.server.storage.ExtensionSourceStore
import cz.klucon.lumaframe.server.storage.TestDatabase
import java.io.IOException
import java.net.URI
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class ExtensionCatalogsTest {
    private lateinit var db: Database

    @AfterTest
    fun cleanUp() {
        if (::db.isInitialized) db.close()
    }

    private val catalog =
        """
        {"format": 1, "name": "Testovací doplňky", "extensions": [
          {"id": "opensubtitles", "name": "OpenSubtitles", "version": "1.2.0", "author": "Někdo", "license": "MIT",
           "icon": "episodes", "description": {"cs": "Titulky", "en": "Subtitles"}, "points": ["subtitles", "neznamy"],
           "libraryTypes": ["movies", "shows"], "domains": ["opensubtitles.com"],
           "changelog": [{"version": "1.2.0", "date": "2026-11-20", "changes": {"cs": ["Novinka"]}}],
           "package": {"url": "https://example.org/os.zip", "sha256": "abc"}},
          {"id": "Špatné ID", "name": "Vynechá se"},
          {"id": "bez-nazvu"}
        ]}
        """.trimIndent()

    private fun catalogs(responses: Map<String, () -> String>): ExtensionCatalogs {
        db = TestDatabase.fresh()
        return ExtensionCatalogs(ExtensionSourceStore(db.dataSource), "test") { uri: URI ->
            responses[uri.toString()]?.invoke() ?: throw IOException("HTTP 404")
        }
    }

    @Test
    fun addingSourceAndCatalogParsing() {
        var current = catalog
        val c = catalogs(mapOf("https://example.org/katalog.json" to { current }))
        val source = c.add(" https://example.org/katalog.json ")
        assertEquals("Testovací doplňky", source.stored.name)
        val entry = source.entries.single()
        assertEquals("opensubtitles", entry.manifest.id)
        assertEquals(setOf(ExtensionPoint.SUBTITLES), entry.manifest.points, "an unknown point is skipped")
        assertEquals(setOf(LibraryType.MOVIES, LibraryType.SHOWS), entry.manifest.libraryTypes)
        assertEquals(
            listOf("Novinka"),
            entry.manifest.changelog
                .single()
                .changes["cs"],
        )
        assertEquals("https://example.org/os.zip", entry.packageUrl)
        val exists = assertFailsWith<InvalidExtensionException> { c.add("https://example.org/katalog.json") }
        assertEquals("catalog-exists", exists.reason)
        // source outage: the error is stored, the last valid content stays
        current = "rozbité"
        val refreshed = c.refresh(source.stored.id)!!
        assertEquals(1, refreshed.entries.size)
        assertEquals("The source is not an add-on catalog (JSON)", refreshed.stored.error)
        assertEquals(true, c.remove(source.stored.id))
        assertNull(c.refresh(source.stored.id))
    }

    @Test
    fun officialCatalogIsBuiltInAndCannotBeRemoved() {
        val c = catalogs(mapOf(ExtensionCatalogs.OFFICIAL_URL to { catalog }, "https://example.org/katalog.json" to { catalog }))
        c.add("https://example.org/katalog.json")
        val pending = c.ensureOfficial()!!
        assertEquals(ExtensionCatalogs.OFFICIAL_URL, pending.url)
        c.refresh(pending.id)
        assertNull(c.ensureOfficial(), "downloaded – nothing to fetch, no duplicate")
        val sources = c.sources()
        assertEquals(listOf(true, false), sources.map { it.builtIn }, "the official catalog is listed first")
        val official = sources.first()
        val refused = assertFailsWith<InvalidExtensionException> { c.remove(official.stored.id) }
        assertEquals("catalog-built-in", refused.reason)
        assertEquals(2, c.sources().size)
        // deleted directly in the database: it comes back on the next start
        ExtensionSourceStore(db.dataSource).remove(official.stored.id)
        assertEquals(ExtensionCatalogs.OFFICIAL_URL, c.ensureOfficial()?.url)
    }

    @Test
    fun invalidSources() {
        val c =
            catalogs(
                mapOf(
                    "https://example.org/stranka" to { "<html></html>" },
                    "https://example.org/jiny.json" to { """{"format": 2, "extensions": []}""" },
                ),
            )
        assertEquals("catalog-url", assertFailsWith<InvalidExtensionException> { c.add("http://example.org/k.json") }.reason)
        assertEquals("catalog-url", assertFailsWith<InvalidExtensionException> { c.add("nesmysl") }.reason)
        assertEquals("catalog-fetch", assertFailsWith<InvalidExtensionException> { c.add("https://example.org/neni") }.reason)
        assertEquals("catalog-invalid", assertFailsWith<InvalidExtensionException> { c.add("https://example.org/stranka") }.reason)
        assertEquals("catalog-invalid", assertFailsWith<InvalidExtensionException> { c.add("https://example.org/jiny.json") }.reason)
        assertEquals(0, c.sources().size, "an invalid source is not stored")
    }
}

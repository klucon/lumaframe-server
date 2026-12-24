/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions

import cz.klucon.lumaframe.server.domain.LibraryType
import cz.klucon.lumaframe.server.platform.SecretBox
import cz.klucon.lumaframe.server.storage.Database
import cz.klucon.lumaframe.server.storage.ExtensionStore
import cz.klucon.lumaframe.server.storage.PersonDetails
import cz.klucon.lumaframe.server.storage.PersonStore
import cz.klucon.lumaframe.server.storage.TestDatabase
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class Base : Extension {
    override val manifest =
        ExtensionManifest(
            "base",
            "Base",
            "1",
            "Test",
            null,
            emptyMap(),
            setOf(ExtensionPoint.METADATA),
            setOf(LibraryType.MOVIES),
            listOf("a.org"),
        )
}

/** Enrichment: Czech texts only for Q1, English for all; birthplace in Czech. */
private class Wiki(
    fail: Boolean = false,
) : EnrichmentProvider {
    val asked = mutableListOf<String>()
    private val broken = fail
    override val manifest =
        ExtensionManifest(
            "wiki",
            "Wiki",
            "1",
            "Test",
            null,
            emptyMap(),
            setOf(ExtensionPoint.ENRICHMENT),
            setOf(LibraryType.MOVIES),
            listOf("b.org"),
            extends = listOf("base"),
            inheritsStateFrom = "base",
        )

    override fun enrich(
        request: EnrichmentRequest,
        context: ExtensionContext,
    ): Enrichment? {
        asked += "${request.ids["wikidata"]}:${request.language}"
        if (broken) error("výpadek")
        val qid = request.ids.getValue("wikidata")
        return when {
            request.language == "en" -> Enrichment("Wiki EN", "en", "wiki", "https://en/$qid")
            qid == "Q1" -> Enrichment("Wiki CS", "cs", "wiki", "https://cs/$qid", birthplace = "Brno")
            else -> Enrichment(null, "cs", "wiki", null, birthplace = "Brno")
        }
    }
}

class EnrichmentTest {
    private val dir = createTempDirectory("lumaframe-enrich")
    private lateinit var db: Database
    private lateinit var store: ExtensionStore

    @BeforeTest
    fun setUp() {
        db = TestDatabase.fresh()
        store = ExtensionStore(db.dataSource)
    }

    @AfterTest
    fun cleanUp() {
        if (::db.isInitialized) db.close()
        dir.toFile().deleteRecursively() // only the test's own temporary folder
    }

    private fun registry(vararg ext: Extension) = ExtensionRegistry(ext.toList(), store, SecretBox.openOrCreate(dir), "test")

    private fun person(
        bio: String?,
        lang: String?,
        qid: String? = "Q1",
    ) = PersonDetails("Jan", null, null, "Prague", bio, null, null, null, lang, bio?.let { "base" }, null, qid)

    @Test
    fun biographyOrderAndBirthPlace() {
        val wiki = Wiki()
        val registry = registry(Base(), wiki)
        registry.update("base", ExtensionChange(enabled = true))
        registry.update("wiki", ExtensionChange(enabled = true))
        val people = PeopleDetails(registry, PersonStore(db.dataSource), dir)

        val own = people.enriched(person("Vlastní", "cs"), "base", "cs")!!
        assertEquals("Vlastní" to "base", own.biography to own.biographySource, "the base add-on's biography in the language wins")
        assertEquals("Brno", own.birthplace, "birthplace in the metadata language from the enrichment")

        val english = people.enriched(person("Own EN", "en"), "base", "cs")!!
        assertEquals("Wiki CS" to "https://cs/Q1", english.biography to english.biographyUrl, "language enrichment before English")

        val none = people.enriched(person(null, null, "Q2"), "base", "cs")!!
        assertEquals("Wiki EN" to "en", none.biography to none.biographyLanguage, "English enrichment last")

        val noId = people.enriched(person(null, null, null), "base", "cs")!!
        assertNull(noId.biography)
        assertEquals("Prague", noId.birthplace, "without a Wikidata ID the enrichment does not ask")
        assertEquals(listOf("Q1:cs", "Q1:cs", "Q2:cs", "Q2:en"), wiki.asked)
        assertNull(people.enriched(person(null, null), "jiny", "cs")!!.biography, "only the enrichment of its own base add-on")
    }

    @Test
    fun disabledExtensionAndOutage() {
        val registry = registry(Base(), Wiki(fail = true))
        registry.update("base", ExtensionChange(enabled = true))
        val people = PeopleDetails(registry, PersonStore(db.dataSource), dir)
        assertNull(people.enriched(person(null, null), "base", "cs")!!.biography, "a disabled enrichment does nothing")
        registry.update("wiki", ExtensionChange(enabled = true))
        assertNull(people.enriched(person(null, null), "base", "cs"), "outage = try next time")
    }

    @Test
    fun updateKeepsEnabledFreshInstallDisabled() {
        registry(Base()).update("base", ExtensionChange(enabled = true))
        assertTrue(registry(Base(), Wiki()).get("wiki")!!.enabled, "update: formerly part of the enabled base")

        store.save(store.get("base")!!.copy(enabled = false))
        sqlReset()
        registry(Base(), Wiki())
        registry(Base()).update("base", ExtensionChange(enabled = true))
        assertFalse(registry(Base(), Wiki()).get("wiki")!!.enabled, "new installation: the enrichment stays disabled")
    }

    private fun sqlReset() =
        db.dataSource.connection.use { c ->
            c.createStatement().use {
                it.execute("DELETE FROM extension WHERE id = 'wiki'")
            }
        }
}

class DescriptionTest {
    private val dir = createTempDirectory("lumaframe-describe")
    private lateinit var db: Database

    @AfterTest
    fun cleanUp() {
        if (::db.isInitialized) db.close()
        dir.toFile().deleteRecursively() // only the test's own temporary folder
    }

    @Test
    fun artistBiographyFromExtensionWithSource() {
        db = TestDatabase.fresh()
        val wiki = Wiki()
        val registry = ExtensionRegistry(listOf(Base(), wiki), ExtensionStore(db.dataSource), SecretBox.openOrCreate(dir), "test")
        registry.update("base", ExtensionChange(enabled = true))
        registry.update("wiki", ExtensionChange(enabled = true))
        val metadata =
            ProviderMetadata(
                registry,
                cz.klucon.lumaframe.server.storage
                    .ProviderMetadataStore(db.dataSource),
                { emptyList() },
            )
        val q1 = MetadataResult("mb1", mapOf("wikidata" to kotlinx.serialization.json.JsonPrimitive("Q1")))
        val cs = metadata.described(q1, "base", "artist", "cs")!!.fields
        assertEquals("Wiki CS", (cs["plot"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("https://cs/Q1", (cs["plotUrl"] as kotlinx.serialization.json.JsonPrimitive).content)
        val en =
            metadata.described(
                q1.copy(fields = mapOf("wikidata" to kotlinx.serialization.json.JsonPrimitive("Q2"))),
                "base",
                "album",
                "cs",
            )!!
        assertEquals("en", (en.fields["plotLanguage"] as kotlinx.serialization.json.JsonPrimitive).content, "otherwise English")
        val own = q1.copy(fields = q1.fields + ("plot" to kotlinx.serialization.json.JsonPrimitive("Vlastní")))
        assertEquals(own, metadata.described(own, "base", "artist", "cs"), "the provider's description wins")
        assertEquals(q1, metadata.described(q1, "base", "movie", "cs"), "not movies – people are handled by person details")
    }
}

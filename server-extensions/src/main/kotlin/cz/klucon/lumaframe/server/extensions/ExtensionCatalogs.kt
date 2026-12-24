/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions

import cz.klucon.lumaframe.server.extensions.external.SignedAddon
import cz.klucon.lumaframe.server.storage.ExtensionSourceStore
import cz.klucon.lumaframe.server.storage.StoredSource
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URI

/** An add-on offered by a source (catalog). */
data class CatalogEntry(
    val manifest: ExtensionManifest,
    /** The add-on package. */
    val packageUrl: String?,
    val sha256: String?,
    val signed: SignedAddon? = null,
)

/** An add-on source with a parsed catalog. */
data class CatalogSource(
    val stored: StoredSource,
    val entries: List<CatalogEntry>,
) {
    /** The official catalog built into the server: always present, cannot be removed. */
    val builtIn: Boolean get() = stored.url == ExtensionCatalogs.OFFICIAL_URL
}

/**
 * External add-on sources: the catalog is JSON at an HTTPS address (format in EXTENSIONS.md).
 * The server downloads it when it is added and refreshed (at most 2 MB, a time limit, redirects only to the same server),
 * checks and stores it; on an error the last valid content stays. Foreign add-ons never run inside
 * the server process.
 */
class ExtensionCatalogs(
    private val store: ExtensionSourceStore,
    private val userAgent: String,
    /** Downloads the catalog (response body); replaceable in tests. */
    private val fetch: (URI) -> String = { uri -> download(uri, userAgent) },
) {
    private val json = Json { ignoreUnknownKeys = true }

    /** All sources; the built-in official catalog first. */
    fun sources(): List<CatalogSource> =
        store
            .all()
            .map { CatalogSource(it, it.content?.let(::parseOrEmpty).orEmpty()) }
            .sortedByDescending { it.builtIn }

    /**
     * Makes sure the official catalog is among the sources (on every start – it comes back even when it was deleted
     * directly in the database). Returns the source when it has not been downloaded yet.
     */
    fun ensureOfficial(): StoredSource? {
        store.add(OFFICIAL_URL)
        return store.all().firstOrNull { it.url == OFFICIAL_URL && it.content == null }
    }

    /** Adds a source and downloads it right away; an invalid address or catalog throws [InvalidExtensionException]. */
    fun add(url: String): CatalogSource {
        val uri = checkedUri(url.trim())
        val (name, content) = load(uri)
        val stored =
            store.add(uri.toString())
                ?: throw InvalidExtensionException("The source is already added", "catalog-exists", mapOf("url" to uri.toString()))
        store.fetched(stored.id, name, content, null)
        return sources().first { it.stored.id == stored.id }
    }

    /** Downloads the catalog again; an error is stored with the source and the last valid content stays. */
    fun refresh(id: Long): CatalogSource? {
        val source = store.get(id) ?: return null
        val result = runCatching { load(URI(source.url)) }
        store.fetched(
            id,
            result.getOrNull()?.first,
            result.getOrNull()?.second,
            result.exceptionOrNull()?.let {
                it.message
                    ?: it.javaClass.simpleName
            },
        )
        return sources().firstOrNull { it.stored.id == id }
    }

    /** Removes a source; the built-in official catalog cannot be removed ([InvalidExtensionException] `catalog-built-in`). */
    fun remove(id: Long): Boolean {
        val source = store.get(id) ?: return false
        if (source.url == OFFICIAL_URL) {
            throw InvalidExtensionException("The official catalog is built into the server", "catalog-built-in", mapOf("url" to source.url))
        }
        return store.remove(id)
    }

    private fun checkedUri(url: String): URI {
        val uri = runCatching { URI(url) }.getOrNull()
        if (uri == null || uri.scheme != "https" || uri.host.isNullOrBlank()) {
            throw InvalidExtensionException("The source address must start with https://", "catalog-url", mapOf("url" to url))
        }
        return uri
    }

    /** (catalog name, content) – a downloaded and checked catalog. */
    private fun load(uri: URI): Pair<String?, String> {
        val params = mapOf("url" to uri.toString())
        val body =
            runCatching { fetch(uri) }.getOrElse {
                throw InvalidExtensionException("The source cannot be downloaded: ${it.message}", "catalog-fetch", params)
            }
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
        val error =
            when {
                root == null -> "The source is not an add-on catalog (JSON)"
                root["format"]?.jsonPrimitive?.intOrNull != FORMAT || root["extensions"] !is JsonArray -> "Unsupported catalog format"
                else -> null
            }
        if (error != null) throw InvalidExtensionException(error, "catalog-invalid", params)
        return root!!.str("name") to body
    }

    /** Catalog parsing; invalid entries are skipped. */
    fun parse(body: String): List<CatalogEntry> =
        json
            .parseToJsonElement(body)
            .jsonObject["extensions"]
            ?.jsonArray
            .orEmpty()
            .mapNotNull { (it as? JsonObject)?.let(::entry) }

    private fun parseOrEmpty(body: String) = runCatching { parse(body) }.getOrDefault(emptyList())

    private fun entry(o: JsonObject): CatalogEntry? {
        val id = o.str("id")?.takeIf { ID.matches(it) }
        val name = o.str("name")?.takeIf { it.isNotBlank() }
        if (id == null || name == null) return null
        val manifest =
            ExtensionManifest(
                id = id,
                name = name,
                version = o.str("version") ?: "?",
                author = o.str("author") ?: "?",
                homepage = o.str("homepage")?.takeIf { it.startsWith("https://") },
                description = o.map("description"),
                points = o.strings("points").mapNotNull { p -> ExtensionPoint.entries.firstOrNull { it.code == p } }.toSet(),
                libraryTypes =
                    o
                        .strings("libraryTypes")
                        .mapNotNull {
                            cz.klucon.lumaframe.server.domain.LibraryType
                                .of(it)
                        }.toSet(),
                domains = o.strings("domains"),
                license = o.str("license") ?: "?",
                icon = o.str("icon") ?: "plug",
                changelog = changelog(o),
                publicStreams = o["publicStreams"] == JsonPrimitive(true),
            )
        val pkg = o["package"] as? JsonObject
        return CatalogEntry(
            manifest,
            pkg?.str("url")?.takeIf { it.startsWith("https://") },
            pkg?.str("sha256"),
            pkg?.let(SignedAddon::from),
        )
    }

    private fun changelog(o: JsonObject): List<ChangelogEntry> =
        (o["changelog"] as? JsonArray).orEmpty().mapNotNull { e ->
            val c = e as? JsonObject ?: return@mapNotNull null
            val changes =
                (c["changes"] as? JsonObject)
                    ?.mapValues { (_, v) ->
                        (v as? JsonArray).orEmpty().mapNotNull { it.text() }
                    }.orEmpty()
            c.str("version")?.let { ChangelogEntry(it, c.str("date").orEmpty(), changes) }
        }

    private fun JsonObject.str(key: String) = this[key]?.text()

    private fun JsonObject.strings(key: String) = (this[key] as? JsonArray).orEmpty().mapNotNull { it.text() }

    private fun JsonObject.map(key: String) =
        (this[key] as? JsonObject)?.mapNotNull { (k, v) -> v.text()?.let { k to it } }?.toMap().orEmpty()

    private fun kotlinx.serialization.json.JsonElement.text() = (this as? JsonPrimitive)?.contentOrNull

    companion object {
        const val FORMAT = 1

        /** The official add-on catalog (GitHub Pages of klucon/lumaframe-addons), built into every server. */
        const val OFFICIAL_URL = "https://klucon.github.io/lumaframe-addons/v1/catalog.json"
        private val ID = Regex("^[a-z0-9][a-z0-9-]{1,40}$")

        /** HTTPS GET of the catalog: redirects only to the same server, at most 20 MB (ExtensionHttp), text in UTF-8. */
        fun download(
            uri: URI,
            userAgent: String,
        ): String {
            val r = ExtensionHttp(listOf(uri.host.lowercase()), userAgent).get(uri.toString(), mapOf("Accept" to "application/json"))
            check(r.status == HTTP_OK) { "HTTP ${r.status}" }
            check(r.body.size <= MAX_BYTES) { "the catalog is larger than 2 MB" }
            return r.text
        }

        private const val HTTP_OK = 200
        private const val MAX_BYTES = 2 * 1024 * 1024
    }
}

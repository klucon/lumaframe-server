/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.musicbrainz

import cz.klucon.lumaframe.server.domain.LibraryType
import cz.klucon.lumaframe.server.extensions.ChangelogEntry
import cz.klucon.lumaframe.server.extensions.ExtensionContext
import cz.klucon.lumaframe.server.extensions.ExtensionManifest
import cz.klucon.lumaframe.server.extensions.ExtensionPoint
import cz.klucon.lumaframe.server.extensions.ImageProvider
import cz.klucon.lumaframe.server.extensions.ImageRequest
import cz.klucon.lumaframe.server.extensions.MetadataProvider
import cz.klucon.lumaframe.server.extensions.MetadataRequest
import cz.klucon.lumaframe.server.extensions.MetadataResult
import cz.klucon.lumaframe.server.extensions.PageWidgets
import cz.klucon.lumaframe.server.extensions.RemoteImage
import cz.klucon.lumaframe.server.extensions.SettingsPage
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URLEncoder

/** A found release group (album) in MusicBrainz. */
data class ReleaseGroup(
    val id: String,
    val title: String,
    val score: Int,
    val year: Int?,
)

/**
 * MusicBrainz / Cover Art Archive: album cover by name and artist, and music metadata – the artist's country
 * and genres, the album's release date and genres, the Wikidata ID for the Wikipedia add-on. MusicBrainz allows at most
 * 1 request per second and asks for a User-Agent identifying the application; the add-on considerately sends 1 request per 5 s.
 * Covers come from the Cover Art Archive (redirect to archive.org).
 */
class CoverArtArchive :
    ImageProvider,
    MetadataProvider {
    override val manifest =
        ExtensionManifest(
            id = "musicbrainz",
            name = "MusicBrainz / Cover Art Archive",
            version = "1.2.0",
            author = "Ondřej Klučka",
            homepage = "https://musicbrainz.org/",
            description =
                mapOf(
                    "cs" to
                        "Obaly alb, která nemají obrázek ve složce ani v souborech, a metadata hudby: země a žánry interpreta, " +
                        "datum vydání a žánry alba. Údaje z NFO a štítků mají přednost.",
                    "en" to
                        "Covers for albums without an image in the folder or the files, and music metadata: artist country and " +
                        "genres, album release date and genres. NFO and tag data take precedence.",
                ),
            points = setOf(ExtensionPoint.IMAGES, ExtensionPoint.METADATA),
            libraryTypes = setOf(LibraryType.MUSIC),
            domains = listOf("musicbrainz.org", "coverartarchive.org", "archive.org"),
            settings =
                listOf(
                    MusicBrainzSettings.METADATA,
                    MusicBrainzSettings.SIZE,
                    MusicBrainzSettings.MIN_SCORE,
                ),
            icon = "music",
            pages =
                listOf(
                    SettingsPage(
                        "data",
                        mapOf("cs" to "Údaje a obaly", "en" to "Data and covers"),
                        "music",
                        mapOf(
                            "cs" to "Co MusicBrainz doplňuje a do kterých knihoven.",
                            "en" to "What MusicBrainz fills in and for which libraries.",
                        ),
                        listOf(PageWidgets.LIBRARIES),
                    ),
                    SettingsPage(
                        "rules",
                        mapOf("cs" to "Pravidla", "en" to "Rules"),
                        "shield",
                        mapOf("cs" to "Jak přísně se hledá shoda alba.", "en" to "How strictly albums are matched."),
                        emptyList(),
                    ),
                ),
            changelog =
                listOf(
                    ChangelogEntry(
                        "1.2.0",
                        "2026-12-01",
                        mapOf(
                            "cs" to
                                listOf(
                                    "Metadata hudby: země a žánry interpreta, datum prvního vydání a žánry alba.",
                                    "Wikidata ID interpreta a alba pro doplněk Wikipedie (popis interpreta a alba).",
                                    "Metadata jdou vypnout zvlášť (Nastavení → Metadata hudby).",
                                ),
                            "en" to
                                listOf(
                                    "Music metadata: artist country and genres, album first release date and genres.",
                                    "Wikidata IDs of artists and albums for the Wikipedia add-on (artist and album descriptions).",
                                    "Metadata can be turned off separately (Settings → Music metadata).",
                                ),
                        ),
                    ),
                    ChangelogEntry(
                        "1.1.0",
                        "2026-11-19",
                        mapOf(
                            "cs" to
                                listOf(
                                    "Ohleduplně 1 dotaz za 5 s (pravidla dovolují 1 za sekundu).",
                                    "Po odpovědi 503 (přetížení) čeká 30 s a dotaz jednou zopakuje.",
                                    "Výpadek MusicBrainz se nepamatuje jako „obal nenalezen“.",
                                    "Při výpadku jen jeden pokus za běh.",
                                ),
                            "en" to
                                listOf(
                                    "Considerate pace of 1 request per 5 s (the rules allow 1 per second).",
                                    "After a 503 response (overload) waits 30 s and retries once.",
                                    "A MusicBrainz outage is not remembered as “cover not found”.",
                                    "Only one attempt per run during an outage.",
                                ),
                        ),
                    ),
                    ChangelogEntry(
                        "1.0.0",
                        "2026-11-19",
                        mapOf(
                            "cs" to listOf("Obaly alb bez obrázku ve složce i v souborech podle názvu a interpreta (Cover Art Archive)."),
                            "en" to
                                listOf(
                                    "Covers for albums without an image in the folder or files, by title and artist (Cover Art Archive).",
                                ),
                        ),
                    ),
                ),
        )

    private val json = Json { ignoreUnknownKeys = true }
    private var lastCall = 0L

    override fun images(
        request: ImageRequest,
        context: ExtensionContext,
    ): List<RemoteImage> {
        if (request.kind != "album") return emptyList()
        val size = context.setting("size") ?: "500"
        val min = context.setting("minScore")?.toIntOrNull() ?: DEFAULT_SCORE
        return search(request, context)
            .let { choose(it, request.year, min) }
            .map { RemoteImage("poster", "https://coverartarchive.org/release-group/${it.id}/front-$size") }
    }

    override fun metadataEnabled(context: ExtensionContext) = context.setting("metadata") != "false"

    override fun metadata(
        request: MetadataRequest,
        context: ExtensionContext,
    ): MetadataResult? {
        val min = context.setting("minScore")?.toIntOrNull() ?: DEFAULT_SCORE
        return MusicBrainzMetadata({ url -> fetch(url, context) }, min, context.language).metadata(request)
    }

    /** A request at a considerate pace with one retry after 503; 404 = the record does not exist (null). */
    private fun fetch(
        url: String,
        context: ExtensionContext,
    ): String? {
        var r = throttled { context.http.get(url) }
        if (r.status == BUSY) {
            Thread.sleep(RETRY_MS)
            r = throttled { context.http.get(url) }
        }
        if (r.status == NOT_FOUND) return null
        check(r.status == OK) { "MusicBrainz HTTP ${r.status}" }
        return r.text
    }

    override fun test(context: ExtensionContext): String? {
        val r = throttled { context.http.get("$API?query=releasegroup:test&limit=1&fmt=json") }
        return if (r.status == OK) null else "MusicBrainz HTTP ${r.status}"
    }

    private fun search(
        request: ImageRequest,
        context: ExtensionContext,
    ): List<ReleaseGroup> {
        val query =
            listOfNotNull("releasegroup:\"${escape(request.title)}\"", request.creator?.let { "artist:\"${escape(it)}\"" })
                .joinToString(" AND ")
        val url = "$API?query=${URLEncoder.encode(query, Charsets.UTF_8)}&limit=$LIMIT&fmt=json"
        var r = throttled { context.http.get(url) }
        // 503 = MusicBrainz is overloaded or rate limiting: wait 30 s and retry once.
        if (r.status == BUSY) {
            Thread.sleep(RETRY_MS)
            r = throttled { context.http.get(url) }
        }
        check(r.status == OK) { "MusicBrainz HTTP ${r.status}" }
        return parse(r.text)
    }

    /** A MusicBrainz search result → release groups with scores. */
    fun parse(body: String): List<ReleaseGroup> =
        json
            .parseToJsonElement(body)
            .jsonObject["release-groups"]
            ?.jsonArray
            .orEmpty()
            .map { it.jsonObject }
            .map { g ->
                ReleaseGroup(
                    g.str("id").orEmpty(),
                    g.str("title").orEmpty(),
                    g["score"]?.jsonPrimitive?.intOrNull ?: 0,
                    g.str("first-release-date")?.take(YEAR_DIGITS)?.toIntOrNull(),
                )
            }.filter { it.id.isNotEmpty() }

    /** Matches above the minimum score; with a known year, albums from the same year first. At most 3 candidates. */
    fun choose(
        groups: List<ReleaseGroup>,
        year: Int?,
        minScore: Int,
    ): List<ReleaseGroup> =
        groups
            .filter { it.score >= minScore }
            .sortedWith(compareByDescending<ReleaseGroup> { year != null && it.year == year }.thenByDescending { it.score })
            .take(CANDIDATES)

    /** MusicBrainz: 1 request per 5 s (the API rules allow 1 per second; covers are not urgent). */
    @Synchronized
    private fun <T> throttled(block: () -> T): T {
        val wait = lastCall + INTERVAL_MS - System.currentTimeMillis()
        if (wait > 0) Thread.sleep(wait)
        try {
            return block()
        } finally {
            lastCall = System.currentTimeMillis()
        }
    }

    private fun escape(text: String) = text.replace(LUCENE, "\\\\$1")

    private fun JsonObject.str(key: String) = this[key]?.jsonPrimitive?.contentOrNull

    private companion object {
        const val API = "https://musicbrainz.org/ws/2/release-group/"
        const val OK = 200
        const val BUSY = 503
        const val NOT_FOUND = 404
        const val RETRY_MS = 30_000L
        const val LIMIT = 5
        const val CANDIDATES = 3
        const val DEFAULT_SCORE = 90
        const val YEAR_DIGITS = 4
        const val INTERVAL_MS = 5000L
        val LUCENE = Regex("""([+\-&|!(){}\[\]^"~*?:\\/])""")
    }
}

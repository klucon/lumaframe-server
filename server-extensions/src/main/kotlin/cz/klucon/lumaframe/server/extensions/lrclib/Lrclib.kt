/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.lrclib

import cz.klucon.lumaframe.server.domain.LibraryType
import cz.klucon.lumaframe.server.extensions.ChangelogEntry
import cz.klucon.lumaframe.server.extensions.ExtensionContext
import cz.klucon.lumaframe.server.extensions.ExtensionManifest
import cz.klucon.lumaframe.server.extensions.ExtensionPoint
import cz.klucon.lumaframe.server.extensions.LyricsProvider
import cz.klucon.lumaframe.server.extensions.LyricsRequest
import cz.klucon.lumaframe.server.extensions.LyricsResult
import cz.klucon.lumaframe.server.extensions.PageWidgets
import cz.klucon.lumaframe.server.extensions.SettingsPage
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URLEncoder
import kotlin.math.abs

/**
 * LRCLIB: an open lyrics database (lrclib.net, no key), synchronised and plain lyrics. Searches by
 * artist, title, album and track length; when an exact match is missing, it searches by artist and title with the same length.
 */
class Lrclib : LyricsProvider {
    override val manifest =
        ExtensionManifest(
            id = "lrclib",
            name = "LRCLIB",
            version = "1.0.0",
            author = "Ondřej Klučka",
            homepage = "https://lrclib.net/",
            description =
                mapOf(
                    "cs" to
                        "Texty písní z otevřené databáze LRCLIB – synchronizované (řádek po řádku s hudbou) i prosté. " +
                        "Místní soubory .lrc a .txt a text ve štítcích mají přednost.",
                    "en" to
                        "Song lyrics from the open LRCLIB database – synced (line by line with the music) and plain. " +
                        "Local .lrc and .txt files and lyrics in tags take precedence.",
                ),
            points = setOf(ExtensionPoint.LYRICS),
            libraryTypes = setOf(LibraryType.MUSIC),
            domains = listOf("lrclib.net"),
            icon = "music",
            pages =
                listOf(
                    SettingsPage(
                        "libraries",
                        mapOf("cs" to "Knihovny", "en" to "Libraries"),
                        "music",
                        mapOf(
                            "cs" to "Pro které hudební knihovny LRCLIB texty hledá.",
                            "en" to "Which music libraries LRCLIB finds lyrics for.",
                        ),
                        listOf(PageWidgets.LIBRARIES),
                    ),
                ),
            changelog =
                listOf(
                    ChangelogEntry(
                        "1.0.0",
                        "2026-12-01",
                        mapOf(
                            "cs" to listOf("Synchronizované a prosté texty písní podle interpreta, názvu, alba a délky skladby."),
                            "en" to listOf("Synced and plain song lyrics by artist, title, album and track length."),
                        ),
                    ),
                ),
        )

    private val json = Json { ignoreUnknownKeys = true }

    override fun lyrics(
        request: LyricsRequest,
        context: ExtensionContext,
    ): LyricsResult? {
        val exact =
            if (request.artist != null && request.album != null && request.durationSeconds != null) {
                get(
                    context,
                    "get?artist_name=${enc(request.artist)}&track_name=${enc(request.title)}" +
                        "&album_name=${enc(request.album)}&duration=${request.durationSeconds}",
                )?.let { json.parseToJsonElement(it).jsonObject }
            } else {
                null
            }
        val match = exact ?: search(request, context)
        return match?.let(::toResult)
    }

    private fun search(
        request: LyricsRequest,
        context: ExtensionContext,
    ): JsonObject? {
        val query = "search?track_name=${enc(request.title)}" + (request.artist?.let { "&artist_name=${enc(it)}" } ?: "")
        val results = get(context, query)?.let { json.parseToJsonElement(it) as? JsonArray }.orEmpty().mapNotNull { it as? JsonObject }
        return results.firstOrNull { o ->
            val duration = o["duration"]?.jsonPrimitive?.doubleOrNull
            request.durationSeconds == null || duration == null || abs(duration - request.durationSeconds) <= TOLERANCE_SECONDS
        }
    }

    private fun toResult(o: JsonObject): LyricsResult? {
        if (o["instrumental"] == JsonPrimitive(true)) return null
        val synced = o.text("syncedLyrics")
        val plain = o.text("plainLyrics")
        return when {
            synced != null -> LyricsResult(synced, true)
            plain != null -> LyricsResult(plain, false)
            else -> null
        }
    }

    /** The response body; 404 = not found (null), another error = an exception (retried next time). */
    private fun get(
        context: ExtensionContext,
        path: String,
    ): String? {
        val r = context.http.get("$API$path")
        check(r.status == OK || r.status == NOT_FOUND) { "LRCLIB HTTP ${r.status}" }
        return if (r.status == OK) r.text else null
    }

    override fun test(context: ExtensionContext): String? =
        runCatching { get(context, "search?q=test") }.fold({ null }, { it.message ?: "LRCLIB is not responding" })

    private fun JsonObject.text(key: String) = this[key]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun enc(text: String) = URLEncoder.encode(text, Charsets.UTF_8)

    private companion object {
        const val API = "https://lrclib.net/api/"
        const val OK = 200
        const val NOT_FOUND = 404
        const val TOLERANCE_SECONDS = 3.0
    }
}

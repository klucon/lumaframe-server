/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.opensubtitles

import cz.klucon.lumaframe.server.domain.LibraryType
import cz.klucon.lumaframe.server.extensions.ChangelogEntry
import cz.klucon.lumaframe.server.extensions.ExtensionContext
import cz.klucon.lumaframe.server.extensions.ExtensionManifest
import cz.klucon.lumaframe.server.extensions.ExtensionPoint
import cz.klucon.lumaframe.server.extensions.HttpResult
import cz.klucon.lumaframe.server.extensions.PageWidgets
import cz.klucon.lumaframe.server.extensions.SettingsPage
import cz.klucon.lumaframe.server.extensions.SubtitleFile
import cz.klucon.lumaframe.server.extensions.SubtitleHit
import cz.klucon.lumaframe.server.extensions.SubtitleProvider
import cz.klucon.lumaframe.server.extensions.SubtitleRequest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap

/**
 * OpenSubtitles.com: subtitle search by file hash, TMDB/IMDb ID (for a series episode, season and episode) and languages,
 * download in SRT format (UTF-8). Downloading requires an account; the sign-in (token) is kept in memory.
 */
class OpenSubtitles : SubtitleProvider {
    override val manifest =
        ExtensionManifest(
            id = "opensubtitles",
            name = "OpenSubtitles",
            version = "1.0.0",
            author = "Ondřej Klučka",
            homepage = "https://www.opensubtitles.com/",
            description =
                mapOf(
                    "cs" to
                        "Titulky k filmům a dílům seriálů z OpenSubtitles.com – podle hashe souboru (časování přesně " +
                        "k vašemu souboru), ID a jazyků. Uloží se vedle videa s kódem jazyka.",
                    "en" to
                        "Subtitles for movies and episodes from OpenSubtitles.com – by file hash (timed exactly to " +
                        "your file), IDs and languages. Saved next to the video with the language code.",
                ),
            points = setOf(ExtensionPoint.SUBTITLES),
            libraryTypes = setOf(LibraryType.MOVIES, LibraryType.SHOWS, LibraryType.MIXED, LibraryType.VIDEOS),
            domains = listOf("opensubtitles.com"),
            settings = OpenSubtitlesSettings.ALL,
            icon = "subtitles",
            pages =
                listOf(
                    SettingsPage(
                        "account",
                        mapOf("cs" to "Účet", "en" to "Account"),
                        "key",
                        mapOf(
                            "cs" to "Klíč API a účet na opensubtitles.com (zdarma; stahování vyžaduje přihlášení).",
                            "en" to "API key and account on opensubtitles.com (free; downloads require signing in).",
                        ),
                        emptyList(),
                    ),
                    SettingsPage(
                        "subtitles",
                        mapOf("cs" to "Titulky", "en" to "Subtitles"),
                        "subtitles",
                        mapOf(
                            "cs" to "Jazyky, titulky pro neslyšící a vynucené; pro které knihovny se titulky hledají.",
                            "en" to "Languages, hearing impaired and forced subtitles; which libraries subtitles are searched for.",
                        ),
                        listOf(PageWidgets.LIBRARIES),
                    ),
                ),
            changelog =
                listOf(
                    ChangelogEntry(
                        "1.0.0",
                        "2026-12-07",
                        mapOf(
                            "cs" to listOf("Hledání podle hashe souboru, ID a jazyků; stažení SRT vedle videa."),
                            "en" to listOf("Search by file hash, IDs and languages; SRT download next to the video."),
                        ),
                    ),
                ),
        )

    /** Sign-ins per account: token, API address and validity. */
    private val sessions = ConcurrentHashMap<String, Triple<String, String, Long>>()

    override fun subtitles(
        request: SubtitleRequest,
        context: ExtensionContext,
    ): List<SubtitleHit> {
        val languages = request.languages.ifEmpty { languages(context) }
        val query =
            OpenSubtitlesApi.searchQuery(
                request,
                languages,
                context.setting("sdh") ?: "include",
                context.setting("forced") ?: "include",
            )
        val r = context.http.get("https://$API_HOST/api/v1/$query", headers(context))
        check(r.status == OK) { OpenSubtitlesApi.problem(r.status, r.text) }
        return OpenSubtitlesApi.hits(r.text, languages)
    }

    override fun download(
        id: String,
        context: ExtensionContext,
    ): SubtitleFile {
        val (token, host) = session(context)
        val body =
            buildJsonObject {
                put("file_id", id.toLong())
                put("sub_format", "srt")
            }.toString()
        val r = context.http.post("https://$host/api/v1/download", body, headers(context) + ("Authorization" to "Bearer $token"))
        if (r.status == UNAUTHORIZED) sessions.remove(account(context))
        check(r.status == OK) { OpenSubtitlesApi.problem(r.status, r.text) }
        val link = OpenSubtitlesApi.downloadLink(r.text)
        link.remaining?.let { context.log("Downloaded subtitles $id, $it downloads left today") }
        val file = context.http.get(link.link)
        check(file.status == OK) { "Subtitle download: HTTP ${file.status}" }
        return SubtitleFile(file.body, "srt")
    }

    override fun test(context: ExtensionContext): String? =
        runCatching {
            sessions.remove(account(context))
            session(context)
        }.fold({ null }, { it.message ?: "OpenSubtitles is not responding" })

    private fun session(context: ExtensionContext): Pair<String, String> {
        val key = account(context)
        sessions[key]?.takeIf { it.third > System.currentTimeMillis() }?.let { return it.first to it.second }
        val body =
            buildJsonObject {
                put("username", context.setting("username") ?: error("Missing user name"))
                put("password", context.setting("password") ?: error("Missing password"))
            }.toString()
        val r: HttpResult = context.http.post("https://$API_HOST/api/v1/login", body, headers(context))
        check(r.status == OK) { OpenSubtitlesApi.problem(r.status, r.text) }
        val (token, base) = OpenSubtitlesApi.login(r.text)
        val host = base?.takeIf { it.endsWith("opensubtitles.com") } ?: API_HOST
        sessions[key] = Triple(token, host, System.currentTimeMillis() + SESSION_MS)
        return token to host
    }

    private fun account(context: ExtensionContext) = "${context.setting("apiKey")}|${context.setting("username")}"

    private fun headers(context: ExtensionContext) =
        mapOf("Api-Key" to (context.setting("apiKey") ?: error("Missing API key")), "Accept" to "application/json")

    private fun languages(context: ExtensionContext) =
        (context.setting("languages") ?: "cs,sk,en")
            .split(',', ' ', ';')
            .map { it.trim().lowercase() }
            .filter { it.length in 2..5 }
            .distinct()

    private companion object {
        const val API_HOST = "api.opensubtitles.com"
        const val OK = 200
        const val UNAUTHORIZED = 401
        const val SESSION_MS = 12L * 60 * 60 * 1000
    }
}

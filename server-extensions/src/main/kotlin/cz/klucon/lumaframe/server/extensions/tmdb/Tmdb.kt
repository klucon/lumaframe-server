/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.tmdb

import cz.klucon.lumaframe.server.domain.LibraryType
import cz.klucon.lumaframe.server.extensions.EpisodeInfo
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
import cz.klucon.lumaframe.server.extensions.SearchHit
import cz.klucon.lumaframe.server.extensions.SeasonInfo
import cz.klucon.lumaframe.server.extensions.SettingsPage
import cz.klucon.lumaframe.server.storage.CreditRow
import cz.klucon.lumaframe.server.storage.FilmographyEntry
import cz.klucon.lumaframe.server.storage.PersonDetails
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** An image from TMDB: path, language (null = no text) and rating. */
data class TmdbImage(
    val path: String,
    val language: String?,
    val votes: Double,
)

/**
 * TMDB – one add-on, capabilities by settings: images (poster, background, logo) and metadata (description,
 * genres, rating, age rating, episode titles and descriptions). The library's metadata language sets the language. A title is found
 * by the TMDB or IMDb ID from the NFO, otherwise by name and year. The administrator's own API key, stored encrypted.
 */
class Tmdb :
    ImageProvider,
    MetadataProvider {
    override val manifest =
        ExtensionManifest(
            id = "tmdb",
            name = "TMDB",
            version = "1.6.0",
            author = "Ondřej Klučka",
            homepage = "https://www.themoviedb.org/",
            description =
                mapOf(
                    "cs" to
                        "Metadata (popis, žánry, hodnocení, věková hranice, názvy dílů) a obrázky filmů a seriálů " +
                        "v jazyce metadat knihovny. Údaje z NFO mají přednost.",
                    "en" to
                        "Metadata (plot, genres, rating, certification, episode titles) and images for movies and series " +
                        "in the library metadata language. NFO data takes precedence.",
                ),
            points = setOf(ExtensionPoint.METADATA, ExtensionPoint.IMAGES),
            libraryTypes = setOf(LibraryType.MOVIES, LibraryType.SHOWS, LibraryType.MIXED),
            // Wikipedia is a separate enrichment add-on.
            domains = listOf("themoviedb.org", "tmdb.org"),
            settings =
                listOf(
                    TmdbSettings.API_KEY,
                    TmdbSettings.METADATA,
                    TmdbSettings.IMAGES,
                    TmdbSettings.PEOPLE,
                    TmdbSettings.OVERWRITE,
                ),
            icon = "film",
            changelog = TmdbChangelog.ENTRIES,
            pages =
                listOf(
                    SettingsPage(
                        "account",
                        mapOf("cs" to "Klíč API", "en" to "API key"),
                        "key",
                        mapOf(
                            "cs" to "Přístup k TMDB – klíč získáte zdarma v účtu na themoviedb.org.",
                            "en" to "Access to TMDB – get a free key in your themoviedb.org account.",
                        ),
                        emptyList(),
                    ),
                    SettingsPage(
                        "data",
                        mapOf("cs" to "Údaje a obrázky", "en" to "Data and images"),
                        "image",
                        mapOf("cs" to "Co TMDB doplňuje a do kterých knihoven.", "en" to "What TMDB fills in and for which libraries."),
                        listOf(PageWidgets.LIBRARIES),
                    ),
                    SettingsPage(
                        "rules",
                        mapOf("cs" to "Pravidla", "en" to "Rules"),
                        "shield",
                        mapOf("cs" to "Kdy mají údaje z TMDB přednost před vašimi.", "en" to "When TMDB data takes precedence over yours."),
                        emptyList(),
                    ),
                ),
        )

    override fun metadataEnabled(context: ExtensionContext) = context.setting("metadata") != "false"

    override fun overrideNfo(context: ExtensionContext) = context.setting("overwrite") == "nfo"

    override fun peopleEnabled(context: ExtensionContext) = context.setting("people") != "false"

    override fun person(
        providerId: String,
        context: ExtensionContext,
    ): PersonDetails? = TmdbPeople.person(providerId, context)

    override fun search(
        kind: String,
        query: String,
        year: Int?,
        context: ExtensionContext,
    ): List<SearchHit> = TYPES[kind]?.let { TmdbSearch.search(TmdbClient(context), it, query, year, context.language) }.orEmpty()

    override fun seasons(
        providerId: String,
        context: ExtensionContext,
    ): List<SeasonInfo> = TmdbSearch.seasons(TmdbClient(context), providerId, context.language)

    override fun seasonEpisodes(
        providerId: String,
        season: Int,
        context: ExtensionContext,
    ): List<EpisodeInfo> = TmdbSearch.episodes(TmdbClient(context), providerId, season, context.language)

    /** The complete filmography from /person/{id}/combined_credits in the metadata language (title names). */
    override fun filmography(
        providerId: String,
        context: ExtensionContext,
    ): List<FilmographyEntry>? {
        val id = providerId.takeIf { it.isNotEmpty() && it.all(Char::isDigit) } ?: return null
        return TmdbCredits.filmography(TmdbClient(context).obj("/3/person/$id/combined_credits?language=${context.language}"))
    }

    override fun metadata(
        request: MetadataRequest,
        context: ExtensionContext,
    ): MetadataResult? {
        val type = TYPES[request.kind]
        val client = TmdbClient(context)
        val id = type?.let { client.resolve(it, request.title, request.year, request.ids) }
        return if (type == null || id == null) null else load(client, type, id, request.seasons, context)
    }

    private fun load(
        client: TmdbClient,
        type: String,
        id: String,
        seasonNumbers: List<Int>,
        context: ExtensionContext,
    ): MetadataResult {
        val language = context.language
        val people = peopleEnabled(context)
        val append =
            listOfNotNull(
                if (type == "movie") "release_dates" else "content_ratings",
                if (!people) {
                    null
                } else if (type == "movie") {
                    "credits"
                } else {
                    "aggregate_credits"
                },
            ).joinToString(",")
        val own = client.obj("/3/$type/$id?language=$language&append_to_response=$append")
        val fallback =
            if (language != "en" &&
                listOf("overview", "tagline").any { (own[it]?.jsonPrimitive?.contentOrNull).isNullOrBlank() }
            ) {
                client.obj("/3/$type/$id?language=en")
            } else {
                null
            }
        val fields = TmdbMetadata.title(own, fallback, type, context.country, language)
        val credits =
            if (!people) {
                emptyList()
            } else if (type == "movie") {
                TmdbCredits.movie(own)
            } else {
                TmdbCredits.series(own)
            }
        return if (type == "movie") {
            MetadataResult(id, fields, credits = credits)
        } else {
            seasons(client, id, fields, seasonNumbers, language).let { r ->
                r.copy(credits = credits, episodeCredits = if (people) r.episodeCredits else emptyMap())
            }
        }
    }

    /** Series seasons and episodes; a season TMDB does not know is skipped. */
    private fun seasons(
        client: TmdbClient,
        id: String,
        fields: Map<String, JsonElement>,
        numbers: List<Int>,
        language: String,
    ): MetadataResult {
        val seasons = mutableMapOf<Int, Map<String, JsonElement>>()
        val episodes = mutableMapOf<Pair<Int, Int>, Map<String, JsonElement>>()
        val credits = mutableMapOf<Pair<Int, Int>, List<CreditRow>>()
        for (number in numbers) {
            val season = runCatching { client.obj("/3/tv/$id/season/$number?language=$language") }.getOrNull() ?: continue
            val needsEn = language != "en" && TmdbMetadata.needsFallback(season)
            val en = if (needsEn) client.obj("/3/tv/$id/season/$number?language=en") else null
            val (seasonFields, eps) = TmdbMetadata.season(season, en)
            seasons[number] = seasonFields
            eps.forEach { (episode, f) -> episodes[number to episode] = f }
            season["episodes"]?.jsonArray.orEmpty().map { it.jsonObject }.forEach { e ->
                e["episode_number"]?.jsonPrimitive?.intOrNull?.let { credits[number to it] = TmdbCredits.episode(e) }
            }
        }
        return MetadataResult(id, fields, seasons, episodes, episodeCredits = credits)
    }

    override fun images(
        request: ImageRequest,
        context: ExtensionContext,
    ): List<RemoteImage> {
        val type = TYPES[request.kind]?.takeIf { context.setting("images") != "false" }
        val client = TmdbClient(context)
        val id = type?.let { client.resolve(it, request.title, request.year, request.ids) }
        return if (type == null || id == null) emptyList() else TmdbImages.fetch(client, type, id, context.language)
    }

    override fun test(context: ExtensionContext): String? {
        val key = context.setting("apiKey") ?: return "Missing API key"
        val r = context.http.get("${TmdbClient.API}/3/configuration?api_key=${TmdbClient.encode(key)}")
        return when (r.status) {
            TmdbClient.OK -> null
            TmdbClient.UNAUTHORIZED -> "Invalid API key"
            else -> "TMDB HTTP ${r.status}"
        }
    }

    private companion object {
        val TYPES = mapOf("movie" to "movie", "series" to "tv")
    }
}

/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.tmdb

import cz.klucon.lumaframe.server.storage.CreditRow
import cz.klucon.lumaframe.server.storage.FilmographyEntry
import cz.klucon.lumaframe.server.storage.PersonDetails
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.LocalDate

/** Cast, crew and people from TMDB responses. */
internal object TmdbCredits {
    private const val PROFILE = "https://image.tmdb.org/t/p/w185"

    private fun text(
        o: JsonObject,
        key: String,
    ) = TmdbJson.text(o, key)

    private fun objects(
        o: JsonObject?,
        key: String,
    ): List<JsonObject> =
        o
            ?.get(key)
            ?.let { runCatching { it.jsonArray }.getOrNull() }
            .orEmpty()
            .map { it.jsonObject }

    /** Film: `credits` (cast, crew). */
    fun movie(o: JsonObject): List<CreditRow> {
        val credits = o["credits"]?.jsonObject
        return objects(credits, "cast").sortedBy { order(it) }.mapNotNull { row(it, "actor", character = text(it, "character")) } +
            objects(credits, "crew").mapNotNull { row(it, "crew", department = text(it, "department"), job = text(it, "job")) }
    }

    /** Series: `aggregate_credits` – all regular actors and crew across all seasons (roles and jobs are lists). */
    fun series(o: JsonObject): List<CreditRow> {
        val credits = o["aggregate_credits"]?.jsonObject
        val cast =
            objects(credits, "cast").sortedBy { order(it) }.mapNotNull { a ->
                val roles =
                    objects(a, "roles")
                        .mapNotNull { text(it, "character") }
                        .distinct()
                        .joinToString(" / ")
                        .ifEmpty { null }
                row(a, "actor", character = roles)
            }
        val crew =
            objects(credits, "crew").flatMap { m ->
                objects(m, "jobs").mapNotNull { j -> row(m, "crew", department = text(m, "department"), job = text(j, "job")) }
            }
        return cast + crew
    }

    /** An episode from the season response: the episode's guests and crew. */
    fun episode(e: JsonObject): List<CreditRow> =
        objects(e, "guest_stars").sortedBy { order(it) }.mapNotNull { row(it, "guest", character = text(it, "character")) } +
            objects(e, "crew").mapNotNull { row(it, "crew", department = text(it, "department"), job = text(it, "job")) }

    /** Person details from /person/{id}; [fallback] (English) for a missing biography. */
    fun person(
        o: JsonObject,
        fallback: JsonObject?,
    ): PersonDetails =
        PersonDetails(
            name = text(o, "name") ?: "",
            birthday = date(text(o, "birthday")),
            deathday = date(text(o, "deathday")),
            birthplace = text(o, "place_of_birth"),
            biography = text(o, "biography") ?: fallback?.let { text(it, "biography") },
            knownFor = text(o, "known_for_department"),
            gender = o["gender"]?.jsonPrimitive?.intOrNull,
            profileUrl = text(o, "profile_path")?.let { PROFILE + it },
        )

    /** The complete filmography from combined_credits: roles and jobs, movies and series. */
    fun filmography(o: JsonObject): List<FilmographyEntry> =
        objects(o, "cast").mapNotNull { entry(it, "cast", character = text(it, "character"), job = null) } +
            objects(o, "crew").mapNotNull { entry(it, "crew", character = null, job = text(it, "job")) }

    private fun entry(
        o: JsonObject,
        kind: String,
        character: String?,
        job: String?,
    ): FilmographyEntry? {
        val type = text(o, "media_type")?.takeIf { it == "movie" || it == "tv" }
        val id = o["id"]?.jsonPrimitive?.intOrNull
        val title = text(o, "title") ?: text(o, "name")
        val date = text(o, "release_date") ?: text(o, "first_air_date")
        return if (type == null || id == null || title == null) {
            null
        } else {
            FilmographyEntry(
                type,
                id.toString(),
                title,
                date?.take(4)?.toIntOrNull(),
                kind,
                character,
                job,
                o["episode_count"]?.jsonPrimitive?.intOrNull,
            )
        }
    }

    private fun row(
        o: JsonObject,
        kind: String,
        character: String? = null,
        department: String? = null,
        job: String? = null,
    ): CreditRow? {
        val id = o["id"]?.jsonPrimitive?.intOrNull
        val name = text(o, "name")
        return if (id == null ||
            name == null
        ) {
            null
        } else {
            CreditRow(
                id.toString(),
                name,
                kind,
                character,
                department,
                job,
                text(o, "profile_path")?.let {
                    PROFILE +
                        it
                },
            )
        }
    }

    private fun order(o: JsonObject) = o["order"]?.jsonPrimitive?.intOrNull ?: Int.MAX_VALUE

    private fun date(text: String?): LocalDate? = text?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
}

/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library.writer

import cz.klucon.lumaframe.server.library.Genres
import cz.klucon.lumaframe.server.storage.ItemDetail
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull

/** NFO values from the item detail – the resulting metadata (manual edits, NFO, add-on) as the server displays them. */
internal object NfoValuesOf {
    private val TITLE_IDS = setOf("tmdb", "imdb", "tvdb")
    private val NFO_IDS = TITLE_IDS + "tmdbset"

    fun of(d: ItemDetail): NfoValues {
        fun el(name: String) = d.fields[name]?.json?.let { runCatching { Json.parseToJsonElement(it) }.getOrNull() }

        fun text(name: String) = (el(name) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

        fun list(name: String) = (el(name) as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
        val episode = d.summary.kind == "episode"
        val crew = d.people.filter { it.kind == "crew" }
        val ids = ids(d, text("collectionId"), episode)
        return NfoValues(
            title = d.summary.title,
            originalTitle = d.originalTitle,
            year = d.summary.year,
            plot = d.plot,
            tagline = text("tagline"),
            runtime = (el("runtime") as? JsonPrimitive)?.intOrNull ?: (el("runtime") as? JsonPrimitive)?.doubleOrNull?.toInt(),
            certification = text("certification"),
            premiered = text("premiered"),
            genres = d.genres.map { (key, label) -> if (label == key) Genres.CANONICAL[key]?.first ?: key else label },
            studios = list("studios"),
            countries = list("countries"),
            collection = text("collection"),
            collectionId = ids["tmdbset"],
            rating = (el("rating") as? JsonPrimitive)?.doubleOrNull,
            ids = ids,
            actors = d.people.filter { it.kind == if (episode) "guest" else "actor" }.map { NfoActor(it.name, it.role) },
            directors = d.people.filter { it.kind == "director" || it.job == "Director" }.map { it.name },
            writers = d.people.filter { it.kind == "writer" }.map { it.name } + crew.filter { it.department == "Writing" }.map { it.name },
            season = d.summary.season.takeIf { episode },
            episode = d.summary.episode.takeIf { episode },
        )
    }

    /** Title and collection IDs (tmdbset) – the NFO should carry as much information as possible. */
    private fun ids(
        d: ItemDetail,
        collectionId: String?,
        episode: Boolean,
    ): Map<String, String> {
        val ids = d.ids.filterKeys { it in NFO_IDS }.toMutableMap()
        collectionId?.let { ids.putIfAbsent("tmdbset", it) }
        val match = d.identification?.takeIf { !episode && it.provider in TITLE_IDS }
        match?.providerId?.let { ids.putIfAbsent(match.provider, it) }
        return ids
    }

    /** Is it worth creating a new NFO? Only when the server knows more than the title from the file (an add-on or a manual edit). */
    fun worthCreating(d: ItemDetail): Boolean = d.fields.values.any { it.source == "provider" || it.source == "user" } || d.plot != null
}

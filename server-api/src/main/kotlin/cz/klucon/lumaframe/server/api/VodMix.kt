/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import java.text.Normalizer

/**
 * Merging video on demand: shuffling platform catalogs, search relevance and joining platform titles
 * with library titles. Previously only the web did this (`vod.js`); now the server does, so the TV app gets the same.
 */
internal data class VodEntry(
    val kind: String,
    val title: String,
    val originalTitle: String?,
    val year: Int?,
    val ids: Map<String, String>,
    /** The add-on ID; null = a library title. */
    val addon: String?,
    val providerId: String?,
    val key: String,
) {
    internal companion object {
        /** A title from a platform ([title] has already passed the add-on check). */
        fun of(
            addon: String,
            title: JsonObject,
        ): VodEntry =
            VodEntry(
                vodKind(title.vodText("kind").orEmpty()),
                title.vodText("title").orEmpty(),
                title.vodText("originalTitle"),
                (title["year"] as? kotlinx.serialization.json.JsonPrimitive)?.intOrNull,
                // a non-primitive value or an empty ID must neither fail nor join titles
                (title["ids"] as? JsonObject)
                    .orEmpty()
                    .mapNotNull { (k, v) ->
                        (v as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }?.let { k to it }
                    }.toMap(),
                addon,
                title.vodText("providerId"),
                vodKey(addon, title),
            )

        fun of(item: ItemSummaryResponse): VodEntry =
            VodEntry(item.kind, item.title, item.originalTitle, item.year, item.ids, null, null, "local:${item.id}")
    }
}

internal fun vodKey(
    addon: String,
    title: JsonObject,
) = addon + ":" + title.vodText("id").orEmpty()

/** Platform `show` = library `series`. */
internal fun vodKind(kind: String) = if (kind == "show") "series" else kind

private val MARKS = Regex("\\p{M}+")
private val SEPARATORS = Regex("[^\\p{L}\\p{N}]+")

/** The title without diacritics, capitals and punctuation. */
internal fun foldTitle(text: String?): String? =
    text
        ?.let { Normalizer.normalize(it, Normalizer.Form.NFKD) }
        ?.replace(MARKS, "")
        ?.lowercase()
        ?.replace(SEPARATORS, " ")
        ?.trim()
        ?.ifEmpty { null }

/** The same title (or original title) regardless of diacritics and punctuation. */
private fun matchesTitle(
    a: VodEntry,
    b: VodEntry,
): Boolean {
    val other = listOfNotNull(foldTitle(b.title), foldTitle(b.originalTitle))
    return listOfNotNull(foldTitle(a.title), foldTitle(a.originalTitle)).any { it in other }
}

/**
 * A platform result matches the search: every searched word starts some word of the title (or the original
 * title). Platforms also return loose matches (by description, similar words) – "Anděl Páně" must not find "Pád anděla".
 */
internal fun relevantVod(
    title: VodEntry,
    query: String,
): Boolean {
    fun words(text: String?) = foldTitle(text)?.split(' ').orEmpty()
    val wanted = words(query)
    val names = listOf(words(title.title), words(title.originalTitle))
    return wanted.isNotEmpty() && names.any { name -> wanted.all { w -> name.any { it.startsWith(w) } } }
}

/** An item of the shuffled catalog: the title and the same titles from other platforms. */
internal data class VodMixed<T>(
    val title: T,
    val others: List<T>,
)

/**
 * Shuffling platform catalogs into one offer: alternately from each platform (each in its popularity
 * order); the same title (kind, title, year) from several platforms only once – the other sources in `others`.
 */
internal fun <T> mixVod(
    lists: List<List<T>>,
    entry: (T) -> VodEntry,
): List<VodMixed<T>> {
    val order = mutableListOf<String>()
    val byKey = LinkedHashMap<String, Pair<T, MutableList<T>>>()
    val longest = lists.maxOfOrNull { it.size } ?: 0
    for (i in 0 until longest) {
        for (list in lists) {
            val title = list.getOrNull(i) ?: continue
            val e = entry(title)
            val key = listOf(e.kind, foldTitle(e.title).orEmpty(), e.year?.toString().orEmpty()).joinToString("|")
            val found = byKey[key]
            if (found != null) {
                found.second += title
            } else {
                byKey[key] = title to mutableListOf()
                order += key
            }
        }
    }
    return order.map { key -> byKey.getValue(key).let { (title, others) -> VodMixed(title, others) } }
}

private val SHARED_IDS = listOf("imdb", "tmdb", "tvdb")
private const val SAME = 3
private const val LIKELY = 1

/** A match of two titles: 3 = the same ID (or the same at the provider), 1 = the same title and year, 0 = another title. */
internal fun vodMatch(
    a: VodEntry,
    b: VodEntry,
): Int {
    if (a.kind != b.kind || a.kind !in setOf("movie", "series")) return 0
    val common = SHARED_IDS.filter { a.ids[it] != null && b.ids[it] != null }
    return when {
        sameProvider(a, b) -> if (a.providerId == b.providerId) SAME else 0
        common.isNotEmpty() -> if (common.all { a.ids[it] == b.ids[it] }) SAME else 0
        a.year != null && a.year == b.year && matchesTitle(a, b) -> LIKELY
        else -> 0
    }
}

/** Both titles from the same platform with its own work ID – that ID decides. */
private fun sameProvider(
    a: VodEntry,
    b: VodEntry,
) = a.addon != null && a.addon == b.addon && a.providerId != null && b.providerId != null

/** A platform title that would fit the group as well as another title of the same platform – ambiguous. */
private fun ambiguous(
    item: VodEntry,
    group: List<VodEntry>,
    vod: List<VodEntry>,
) = vod.any { other -> other.addon == item.addon && other.key != item.key && group.all { vodMatch(other, it) > 0 } }

/** A group of merged titles: library titles and platform sources (each group = one title). */
internal data class VodGroup(
    val local: List<VodEntry>,
    val sources: List<VodEntry>,
)

/**
 * Joining library titles [local] and platform titles [vod]: the same ID (or the same title and year, when the match
 * is unambiguous) = one title. Order: the library first, then the platforms as they came.
 */
internal fun combineVod(
    local: List<VodEntry>,
    vod: List<VodEntry>,
): List<VodGroup> {
    val unique = vod.distinctBy { it.key }
    val groups = mutableListOf<MutableList<VodEntry>>()
    for (item in local + unique) {
        if (item.addon == null && item.kind !in setOf("movie", "series")) {
            groups += mutableListOf(item)
            continue
        }
        val candidates =
            groups
                .map { group -> group to group.minOf { vodMatch(item, it) } }
                .filter { (group, score) -> score >= SAME || (item.addon != null && score == LIKELY && !ambiguous(item, group, unique)) }
        val strongest = candidates.maxOfOrNull { it.second } ?: 0
        val best = candidates.filter { it.second == strongest }
        if (best.size == 1) best[0].first += item else groups += mutableListOf(item)
    }
    return groups.map { group -> VodGroup(group.filter { it.addon == null }, group.filter { it.addon != null }) }
}

/**
 * Platform sources without a year that could join a library title (the same kind and title, the library has a year):
 * for them it pays off to load the detail with the year. At most [limit].
 */
internal fun vodNeedingDetail(
    local: List<VodEntry>,
    vod: List<VodEntry>,
    limit: Int = 6,
): List<VodEntry> =
    vod
        .filter { source -> source.year == null && local.any { it.year != null && it.kind == source.kind && matchesTitle(it, source) } }
        .take(limit)

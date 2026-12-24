/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VodMixTest {
    private fun vod(
        addon: String,
        id: String,
        title: String,
        year: Int? = null,
        kind: String = "movie",
        ids: Map<String, String> = emptyMap(),
        original: String? = null,
    ) = VodEntry(kind, title, original, year, ids, addon, null, "$addon:$id")

    private fun local(
        id: Long,
        title: String,
        year: Int? = null,
        kind: String = "movie",
        ids: Map<String, String> = emptyMap(),
    ) = VodEntry(kind, title, null, year, ids, null, null, "local:$id")

    @Test
    fun relevanceRequiresEveryWordAsPrefix() {
        assertTrue(relevantVod(vod("a", "1", "Anděl Páně 2"), "andel pa"))
        assertFalse(relevantVod(vod("a", "1", "Pád anděla"), "anděl páně"))
        assertTrue(relevantVod(vod("a", "1", "Le Fabuleux", original = "Amélie"), "amelie"))
        assertFalse(relevantVod(vod("a", "1", "Cokoli"), "  "))
    }

    @Test
    fun mixAlternatesProvidersAndMergesSameTitle() {
        val a = listOf(vod("a", "1", "Pelíšky", 1999), vod("a", "2", "Kolja", 1996))
        val b = listOf(vod("b", "9", "PELÍŠKY", 1999), vod("b", "8", "Vratné lahve", 2007), vod("b", "7", "Obecná škola", 1991))
        val mixed = mixVod(listOf(a, b)) { it }
        assertEquals(listOf("a:1", "a:2", "b:8", "b:7"), mixed.map { it.title.key })
        assertEquals(listOf("b:9"), mixed[0].others.map { it.key })
    }

    @Test
    fun combineJoinsByIdsAndUniqueTitleYear() {
        val groups =
            combineVod(
                listOf(local(1, "Pelíšky", 1999, ids = mapOf("tmdb" to "10")), local(2, "Kolja", 1996)),
                listOf(
                    vod("a", "x", "Pelisky", ids = mapOf("tmdb" to "10")),
                    vod("b", "y", "Kolja", 1996),
                    vod("b", "z", "Jiný film", 2001),
                ),
            )
        assertEquals(3, groups.size)
        assertEquals(listOf("a:x"), groups[0].sources.map { it.key })
        assertEquals(listOf("b:y"), groups[1].sources.map { it.key })
        assertEquals(emptyList(), groups[2].local)
    }

    @Test
    fun ambiguousTitleYearStaysSeparate() {
        val groups = combineVod(listOf(local(1, "Kolja", 1996)), listOf(vod("b", "y", "Kolja", 1996), vod("b", "w", "Kolja", 1996)))
        assertEquals(listOf(emptyList()), groups.take(1).map { it.sources.map { s -> s.key } })
        assertEquals(3, groups.size)
    }

    @Test
    fun differentIdsNeverJoin() {
        val groups =
            combineVod(
                listOf(local(1, "Dracula", 1992, ids = mapOf("imdb" to "tt0103874"))),
                listOf(vod("a", "x", "Dracula", 1992, ids = mapOf("imdb" to "tt0000001"))),
            )
        assertEquals(2, groups.size)
    }

    @Test
    fun showEqualsSeriesAndDetailOnlyForYearless() {
        val show = vod("a", "s", "Okresní přebor", kind = vodKind("show"))
        assertEquals("series", show.kind)
        val library = listOf(local(1, "Okresní přebor", 2010, kind = "series"))
        val need = vodNeedingDetail(library, listOf(show, vod("a", "t", "Okresní přebor", 2010)))
        assertEquals(listOf("a:s"), need.map { it.key })
    }

    // Cases taken over from earlier web tests (vod.test.js) so the server merges the same way.
    private val extraktori = local(1, "Extraktoři", 2023, kind = "series")
    private val remote = VodEntry("series", "Extraktori", null, 2023, emptyMap(), "oneplay", "show.9486", "oneplay:remote")

    @Test
    fun webCasesJoinUniqueMatchAndTranslatedTitlesById() {
        assertEquals(1, combineVod(listOf(extraktori), listOf(remote)).size)
        val ids = mapOf("imdb" to "tt6385074")
        val groups =
            combineVod(
                listOf(extraktori.copy(ids = ids), extraktori.copy(key = "local:2", ids = ids)),
                listOf(remote.copy(title = "Extractors", ids = ids)),
            )
        assertEquals(1, groups.size)
        assertEquals(2, groups[0].local.size)
    }

    @Test
    fun webCasesKeepRemakesConflictsAndAmbiguousApart() {
        assertEquals(2, combineVod(listOf(extraktori), listOf(remote.copy(year = 1990))).size)
        assertEquals(
            2,
            combineVod(listOf(extraktori.copy(ids = mapOf("tmdb" to "22"))), listOf(remote.copy(ids = mapOf("tmdb" to "24")))).size,
        )
        assertEquals(3, combineVod(listOf(extraktori, extraktori.copy(key = "local:2")), listOf(remote)).size)
        assertEquals(3, combineVod(listOf(extraktori), listOf(remote, remote.copy(key = "oneplay:other", providerId = "show.102"))).size)
        assertEquals(2, combineVod(listOf(extraktori), listOf(remote.copy(kind = "movie"))).size)
        assertEquals(1, combineVod(listOf(extraktori), listOf(remote, remote.copy())).size)
    }
}

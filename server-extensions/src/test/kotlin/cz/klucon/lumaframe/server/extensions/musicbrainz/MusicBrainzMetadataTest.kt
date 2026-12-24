/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.musicbrainz

import cz.klucon.lumaframe.server.extensions.MetadataRequest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MusicBrainzMetadataTest {
    private val asked = mutableListOf<String>()

    private fun mb(responses: Map<String, String?>) =
        MusicBrainzMetadata({ url ->
            asked += url
            responses.entries.firstOrNull { url.contains(it.key) }?.value
        }, 90, "cs")

    @Test
    fun artistExactMatchCountryGenresAndWikidata() {
        val meta =
            mb(
                mapOf(
                    "artist?query" to
                        """{"artists":[{"id":"a1","name":"Kabát Revival","score":100},{"id":"a2","name":"Kabát","score":95}]}""",
                    "artist/a2" to
                        """{"id":"a2","country":"CZ","genres":[{"name":"rock","count":2},{"name":"hard rock","count":5}],
                        "relations":[{"type":"wikidata","url":{"resource":"https://www.wikidata.org/wiki/Q1137561"}}]}""",
                ),
            ).metadata(MetadataRequest("artist", "Kabát", null, emptyMap()))!!
        assertEquals("a2", meta.providerId, "exact name before a higher score")
        assertEquals(JsonArray(listOf(JsonPrimitive("Česko"))), meta.fields["countries"])
        assertEquals(JsonArray(listOf(JsonPrimitive("hard rock"), JsonPrimitive("rock"))), meta.fields["genres"])
        assertEquals(JsonPrimitive("hard rock"), (meta.fields["genreKeys"] as JsonObject)["hard-rock"])
        assertEquals(JsonPrimitive("Q1137561"), meta.fields["wikidata"])
    }

    @Test
    fun albumByArtistAndYearWithReleaseDate() {
        val meta =
            mb(
                mapOf(
                    "release-group?query" to
                        """{"release-groups":[{"id":"g1","title":"Jaro","score":100,"first-release-date":"2019"},
                        {"id":"g2","title":"Jaro","score":96,"first-release-date":"2023-04-01"}]}""",
                    "release-group/g2" to """{"id":"g2","first-release-date":"2023-04-01","genres":[]}""",
                ),
            ).metadata(MetadataRequest("album", "Jaro", 2023, emptyMap(), creator = "Jana Malá"))!!
        assertEquals("g2", meta.providerId, "a matching year wins")
        assertEquals(JsonPrimitive("2023-04-01"), meta.fields["premiered"])
        assertEquals(JsonPrimitive(2023), meta.fields["year"])
        assertNull(meta.fields["genres"])
        assertEquals(true, asked.first().contains("artist%3A%22Jana+Mal%C3%A1%22"), "also searches by artist")
    }

    @Test
    fun lowScoreOrMovieGivesNothing() {
        val m = mb(mapOf("artist?query" to """{"artists":[{"id":"a1","name":"Někdo","score":70}]}"""))
        assertNull(m.metadata(MetadataRequest("artist", "Kabát", null, emptyMap())))
        assertNull(m.metadata(MetadataRequest("movie", "Film", 2020, emptyMap())))
        assertEquals(1, asked.size, "a movie is not searched at all")
    }
}

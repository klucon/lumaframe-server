/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.tmdb

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TmdbMetadataTest {
    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    @Test
    fun movieFieldsGenresAgeRatingAndFallback() {
        val cs =
            obj(
                """{"title":"Ostře sledované vlaky","original_title":"Ostře sledované vlaky","overview":"","tagline":"",
                "release_date":"1966-11-18","runtime":93,"vote_average":7.86,"vote_count":420,
                "genres":[{"id":35,"name":"Komedie"},{"id":18,"name":"Drama"},{"id":10752,"name":"Válečný"}],
                "production_companies":[{"name":"Filmové studio Barrandov"}],"production_countries":[{"iso_3166_1":"US","name":"United States of America"},{"name":"Czechoslovakia"}],
                "release_dates":{"results":[{"iso_3166_1":"US","release_dates":[{"certification":"NR"}]}]}}""",
            )
        val en = obj("""{"overview":"A young railway worker…","tagline":""}""")
        val f = TmdbMetadata.title(cs, en, "movie", "CZ")
        assertEquals(JsonPrimitive("Ostře sledované vlaky"), f["title"])
        assertEquals(JsonPrimitive("A young railway worker…"), f["plot"], "English fills in a missing Czech plot")
        assertNull(f["tagline"], "an empty field is not stored")
        assertEquals(JsonPrimitive(1966), f["year"])
        assertEquals(JsonPrimitive(93), f["runtime"])
        assertEquals(JsonPrimitive(7.9), f["rating"])
        assertEquals(JsonPrimitive("NR"), f["certification"], "without a Czech certification the US one")
        assertEquals(setOf("comedy", "drama", "war"), (f["genreKeys"] as JsonObject).keys)
        assertEquals("[\"Spojené státy\",\"Czechoslovakia\"]", f["countries"].toString(), "countries by code, else the TMDB name")
    }

    @Test
    fun untranslatedEpisodesGetEnglishTitle() {
        val cs =
            obj(
                """{"name":"Řada 1","overview":"","air_date":"2008-01-20",
                "episodes":[{"episode_number":1,"name":"Epizoda 1","overview":""}]}""",
            )
        val en =
            obj(
                """{"overview":"","episodes":[{"episode_number":1,"name":"Pilot","overview":"Walter…",
                "vote_average":8.2,"vote_count":10}]}""",
            )
        val (season, episodes) = TmdbMetadata.season(cs, en)
        assertEquals(JsonPrimitive("Řada 1"), season["title"])
        assertEquals(JsonPrimitive("Pilot"), episodes[1]?.get("title"))
        assertEquals(JsonPrimitive("Walter…"), episodes[1]?.get("plot"))
    }

    @Test
    fun searchOnlyWithMatchingYear() {
        val results = listOf(obj("""{"id":1,"release_date":"2019-05-01"}"""), obj("""{"id":2,"release_date":"1967-01-01"}"""))
        assertEquals("2", TmdbClient.pick(results, 1966, "release_date")?.get("id").toString(), "rok ±1")
        assertNull(TmdbClient.pick(results, 1980, "release_date"), "another year = not found")
        assertEquals("1", TmdbClient.pick(results, null, "release_date")?.get("id").toString())
    }
}

class TmdbCreditsTest {
    private fun obj(text: String) =
        kotlinx.serialization.json.Json
            .parseToJsonElement(text)
            .jsonObject

    @Test
    fun movieSeriesEpisodeAndPerson() {
        val movie =
            obj(
                """{"credits":{"cast":[{"id":2,"name":"B","character":"Druhý","order":1},{"id":1,"name":"A","character":"První","order":0,
                "profile_path":"/a.jpg"}],"crew":[{"id":3,"name":"R","department":"Directing","job":"Director"}]}}""",
            )
        val m = TmdbCredits.movie(movie)
        assertEquals(
            listOf("actor:A:První", "actor:B:Druhý", "crew:R:Director"),
            m.map { "${it.kind}:${it.name}:${it.character ?: it.job}" },
        )
        assertEquals("https://image.tmdb.org/t/p/w185/a.jpg", m.first().profileUrl)

        val series =
            obj(
                """{"aggregate_credits":{"cast":[{"id":1,"name":"A","order":0,"roles":[{"character":"X"},{"character":"Y"}]}],
                "crew":[{"id":3,"name":"R","department":"Writing","jobs":[{"job":"Writer"},{"job":"Creator"}]}]}}""",
            )
        assertEquals(listOf("A:X / Y", "R:Writer", "R:Creator"), TmdbCredits.series(series).map { "${it.name}:${it.character ?: it.job}" })

        val ep = obj("""{"guest_stars":[{"id":5,"name":"Host","character":"Soused","order":0}],"crew":[]}""")
        assertEquals("guest", TmdbCredits.episode(ep).single().kind)

        val p =
            TmdbCredits.person(
                obj("""{"name":"A","birthday":"1939-08-14","deathday":null,"biography":""}"""),
                obj("""{"biography":"Actor."}"""),
            )
        assertEquals(java.time.LocalDate.of(1939, 8, 14), p.birthday)
        assertNull(p.deathday)
        assertEquals("Actor.", p.biography, "a missing Czech biography from English")

        val films =
            TmdbCredits.filmography(
                obj(
                    """{"cast":[{"media_type":"movie","id":1,"title":"Film","release_date":"1966-01-01","character":"Role"},
                    {"media_type":"tv","id":2,"name":"Seriál","first_air_date":"","episode_count":4}],
                    "crew":[{"media_type":"movie","id":3,"title":"Dokument","job":"Writer"}]}""",
                ),
            )
        assertEquals(
            listOf("movie:1:1966:Role", "tv:2:null:null", "movie:3:null:Writer"),
            films.map {
                "${it.mediaType}:${it.providerId}:${it.year}:${it.character ?: it.job}"
            },
        )
        assertEquals(4, films[1].episodes)
    }
}

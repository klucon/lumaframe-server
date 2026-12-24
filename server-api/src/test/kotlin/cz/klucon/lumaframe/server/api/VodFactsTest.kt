/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Title and duration of a video-on-demand title from TMDB. */
class VodFactsTest {
    private fun title(tmdb: String?) =
        JsonObject(
            buildMap {
                put("title", JsonPrimitive("English Name"))
                put("kind", JsonPrimitive("movie"))
                put("runtimeMinutes", JsonPrimitive(365))
                tmdb?.let { put("ids", JsonObject(mapOf("tmdb" to JsonPrimitive(it)))) }
            },
        )

    @Test
    fun titleAndRuntimeFromTmdbInOneRequest() {
        var asked = 0
        val facts =
            VodFacts<Unit> { _, request ->
                asked++
                assertEquals("7", request.ids["tmdb"])
                mapOf(
                    "title" to JsonPrimitive("Český název"),
                    "originalTitle" to JsonPrimitive("English Name"),
                    "runtime" to JsonPrimitive(98),
                )
            }
        repeat(2) {
            val detail = facts.fill(Unit, title("7"))
            assertEquals("Český název", detail.vodText("title"))
            assertEquals("English Name", detail.vodText("originalTitle"))
            assertEquals(98, detail["runtimeMinutes"]!!.jsonPrimitive.int)
        }
        assertEquals(1, asked)
    }

    @Test
    fun withoutIdOrOnErrorProviderTitleStays() {
        val failing = VodFacts<Unit> { _, _ -> error("TMDB does not respond") }
        assertEquals(title(null), failing.fill(Unit, title(null)))
        assertEquals(title("7"), failing.fill(Unit, title("7")))
        val same = VodFacts<Unit> { _, _ -> mapOf("title" to JsonPrimitive("English Name")) }
        assertNull(same.fill(Unit, title("7")).vodText("originalTitle"))
    }
}

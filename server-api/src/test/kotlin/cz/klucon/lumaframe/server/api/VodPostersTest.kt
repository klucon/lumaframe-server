/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Video-on-demand posters from TMDB by ID. */
class VodPostersTest {
    private fun title(
        kind: String,
        tmdb: String?,
        image: String? = null,
    ) = JsonObject(
        buildMap {
            put("title", JsonPrimitive("Film"))
            put("kind", JsonPrimitive(kind))
            tmdb?.let { put("ids", JsonObject(mapOf("tmdb" to JsonPrimitive(it)))) }
            image?.let { put("image", JsonPrimitive(it)) }
        },
    )

    @Test
    fun detailLooksUpImmediatelyCatalogFromMemory() {
        val asked = mutableListOf<String>()
        val posters =
            VodPosters<Unit> { _, request ->
                asked += "${request.kind}:${request.ids["tmdb"]}"
                "https://image.tmdb.org/p.jpg" to "https://image.tmdb.org/b.jpg"
            }
        val registry = Unit
        val detail = posters.fill(registry, title("show", "5"), wait = true)
        assertEquals("https://image.tmdb.org/p.jpg", detail.vodText("image"))
        assertEquals("https://image.tmdb.org/b.jpg", detail.vodText("backdrop"))
        assertEquals(listOf("series:5"), asked)
        // Catalog: from memory without another request.
        assertEquals("https://image.tmdb.org/p.jpg", posters.fill(registry, title("show", "5")).vodText("image"))
        assertEquals(1, asked.size)
    }

    @Test
    fun withoutIdOrWithImageSearchesNothing() {
        val posters = VodPosters<Unit> { _, _ -> error("must not be called") }
        val registry = Unit
        assertNull(posters.fill(registry, title("movie", null), wait = true).vodText("image"))
        val own = JsonObject(title("movie", "1", "https://a/p.jpg") + ("backdrop" to JsonPrimitive("https://a/b.jpg")))
        assertEquals("https://a/p.jpg", posters.fill(registry, own, wait = true).vodText("image"))
        assertNull(posters.fill(registry, title("episode", "1"), wait = true).vodText("image"))
    }
}

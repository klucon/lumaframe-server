/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class VodEpisodeOrderTest {
    private fun page(
        titles: List<Int>,
        next: Int?,
    ) = Json
        .parseToJsonElement(
            """{"items":[${titles.joinToString(",") { """{"title":"$it"}""" }}]${next?.let { ""","nextPosition":$it""" }.orEmpty()}}""",
        ).jsonObject

    private fun titles(value: Any?) =
        ((value as JsonObject)["items"] as JsonArray).map {
            it.jsonObject["title"]!!
                .jsonPrimitive.content
                .toInt()
        }

    @Test
    fun serverLoadsFirstToLastPageAndReverses() {
        val pages = mapOf(3 to page(listOf(3, 4), 5), 5 to page(listOf(5), null))
        val requested = mutableListOf<Int>()
        val result =
            newestEpisodes(page(listOf(1, 2), 3)) {
                requested += it
                pages[it]
            }
        assertEquals(listOf(5, 4, 3, 2, 1), titles(result))
        assertEquals(listOf(3, 5), requested)
        assertEquals(NEWEST, (result as JsonObject).vodText("order"))
        assertEquals(null, result["nextPosition"])
    }

    @Test
    fun addonThatSortsItselfStaysUnchanged() {
        val sorted = Json.parseToJsonElement("""{"items":[{"title":"9"}],"nextPosition":2,"order":"newest"}""").jsonObject
        assertSame(sorted, newestEpisodes(sorted) { error("must not be loaded") })
    }

    @Test
    fun arrayWithoutPaging() {
        val array = Json.parseToJsonElement("""[{"title":"1"},{"title":"2"}]""")
        assertEquals(listOf(2, 1), titles(newestEpisodes(array) { null }))
    }
}

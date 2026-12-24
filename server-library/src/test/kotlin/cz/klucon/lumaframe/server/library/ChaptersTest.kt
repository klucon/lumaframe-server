/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library

import kotlin.test.Test
import kotlin.test.assertEquals

class ChaptersTest {
    @Test
    fun chaptersFromFfprobe() {
        val out =
            """{"chapters":[
              {"id":1,"start_time":"300.500000","tags":{"title":" Druhá "}},
              {"id":0,"start_time":"0.000000","tags":{"title":"Úvod"}},
              {"id":2,"start_time":"300.500000"},
              {"id":3,"start_time":"900.000000","tags":{}}
            ]}"""
        assertEquals(
            listOf(Chapter("Úvod", 0), Chapter("Druhá", 300_500), Chapter(null, 900_000)),
            Chapters.parse(out),
        )
        assertEquals(emptyList(), Chapters.parse("""{}"""))
    }
}

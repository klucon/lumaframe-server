/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library

import cz.klucon.lumaframe.server.platform.ProcessOutput
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

/** A file chapter: title (may be missing) and start in ms. */
data class Chapter(
    val title: String?,
    val startMs: Long,
)

/**
 * File chapters for the player. They are read on demand through ffprobe (fast, only the file
 * header), so there is no need to re-analyse the whole library.
 */
object Chapters {
    private val json = Json { ignoreUnknownKeys = true }

    fun read(
        ffprobe: String,
        path: String,
    ): List<Chapter> {
        val p =
            ProcessBuilder(ffprobe, "-v", "error", "-print_format", "json", "-show_chapters", path)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
        val r = ProcessOutput.read(p, TIMEOUT_SECONDS)
        check(r.ok) { "ffprobe could not read the chapters" }
        return parse(r.text())
    }

    /** Output of `ffprobe -show_chapters` → sorted chapters without duplicates; titles trimmed to a reasonable length. */
    fun parse(ffprobeJson: String): List<Chapter> {
        val root = json.parseToJsonElement(ffprobeJson).jsonObject
        val list = root["chapters"] as? JsonArray ?: return emptyList()
        return list
            .mapNotNull { element ->
                val c = element as? JsonObject ?: return@mapNotNull null
                val start = (c["start_time"] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull() ?: return@mapNotNull null
                val title =
                    ((c["tags"] as? JsonObject)?.get("title") as? JsonPrimitive)
                        ?.contentOrNull
                        ?.trim()
                        ?.take(MAX_TITLE)
                        ?.takeIf { it.isNotEmpty() }
                Chapter(title, (start * MILLIS).toLong().coerceAtLeast(0))
            }.distinctBy { it.startMs }
            .sortedBy { it.startMs }
            .take(MAX_CHAPTERS)
    }

    private const val TIMEOUT_SECONDS = 15L
    private const val MILLIS = 1000.0
    private const val MAX_TITLE = 120
    private const val MAX_CHAPTERS = 500
}

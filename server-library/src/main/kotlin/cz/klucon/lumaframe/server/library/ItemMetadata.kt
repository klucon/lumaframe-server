/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library

import java.nio.file.Files
import java.nio.file.Path

/** A field value as JSON with its origin (nfo | filename …). */
data class FieldValue(
    val json: String,
    val source: String,
)

data class ScannedPerson(
    val kind: String,
    val name: String,
    val role: String?,
    val imagePath: String?,
)

data class ScannedSubtitle(
    val path: String,
    val language: String?,
    val forced: Boolean,
    val sdh: Boolean,
    val format: String,
)

/** Fields, people, subtitles and inconsistencies of an item – built from NFO files and file names. */
internal object ItemMetadata {
    private val SUBTITLE_EXTENSIONS = setOf("srt", "ass", "ssa", "vtt", "sub")
    private val SDH = setOf("sdh", "cc", "hi")

    fun fields(
        nfo: NfoData?,
        title: String,
        year: Int?,
    ): Map<String, FieldValue> {
        val out = linkedMapOf<String, FieldValue>()

        fun put(
            name: String,
            json: String?,
            source: String = "nfo",
        ) {
            if (json != null) out[name] = FieldValue(json, source)
        }
        put("title", str(nfo?.title ?: title), if (nfo?.title != null) "nfo" else "filename")
        put("year", (nfo?.year ?: year)?.toString(), if (nfo?.year != null) "nfo" else "filename")
        val x = nfo?.extra ?: return out
        put("originalTitle", nfo.originalTitle?.let(::str))
        put("plot", nfo.plot?.let(::str))
        put("genres", x.genres.takeIf { it.isNotEmpty() }?.let(::array))
        put("tags", x.tags.takeIf { it.isNotEmpty() }?.let(::array))
        put("studios", x.studios.takeIf { it.isNotEmpty() }?.let(::array))
        put("countries", x.countries.takeIf { it.isNotEmpty() }?.let(::array))
        put("tagline", x.tagline?.let(::str))
        put("runtime", x.runtimeMinutes?.toString())
        put("certification", x.certification?.let(::str))
        put("premiered", x.premiered?.let(::str))
        put("collection", x.collection?.let(::str))
        put("rating", x.rating?.let { "%.1f".format(java.util.Locale.ROOT, it) })
        put(
            "ratings",
            x.ratings
                .takeIf {
                    it.isNotEmpty()
                }?.entries
                ?.joinToString(",", "{", "}") { (k, v) -> "${str(k)}:${"%.1f".format(java.util.Locale.ROOT, v)}" },
        )
        return out
    }

    /** People from the NFO; actor photos from the local `.actors/First_Last.jpg` folder (Kodi/tinyMediaManager). */
    fun people(
        nfo: NfoData?,
        dir: Path,
    ): List<ScannedPerson> {
        val people = nfo?.extra?.people.orEmpty()
        if (people.isEmpty()) return emptyList()
        val actorsDir = dir.resolve(".actors")
        val photos =
            if (Files.isDirectory(actorsDir)) {
                runCatching {
                    Files.list(actorsDir).use { s ->
                        s.toList().associateBy { MediaNames.baseName(it.fileName.toString()).lowercase() }
                    }
                }.getOrDefault(emptyMap())
            } else {
                emptyMap()
            }
        return people.map { p ->
            ScannedPerson(p.kind, p.name, p.role, photos[p.name.replace(' ', '_').lowercase()]?.toString())
        }
    }

    /** External subtitles for videos with the base names [bases] in the folder listing. */
    fun subtitles(
        files: List<Path>,
        bases: List<String>,
    ): List<ScannedSubtitle> =
        files.mapNotNull { file ->
            val name = file.fileName.toString()
            val ext = MediaNames.extension(name)
            val base = bases.firstOrNull { name.startsWith("$it.") || name.equals("$it.$ext", ignoreCase = true) }
            if (ext !in SUBTITLE_EXTENSIONS || base == null) return@mapNotNull null
            val tokens =
                name
                    .removePrefix(base)
                    .removeSuffix(".$ext")
                    .split('.')
                    .map { it.lowercase() }
                    .filter { it.isNotEmpty() }
            ScannedSubtitle(
                path = file.toString(),
                language = tokens.filter { it !in SDH && it != "forced" }.firstNotNullOfOrNull { Languages.normalize(it) },
                forced = "forced" in tokens,
                sdh = tokens.any { it in SDH },
                format = ext,
            )
        }

    /** Canonical genres from the NFO: key → original text (first occurrence). */
    fun genres(nfo: NfoData?): Map<String, String> =
        nfo
            ?.extra
            ?.genres
            .orEmpty()
            .mapNotNull { raw -> Genres.key(raw)?.let { it to raw } }
            .distinctBy { it.first }
            .toMap()

    /** Subtitles in a movie folder that belong to no video (leftovers after a rename). */
    fun orphanSubtitles(
        files: List<Path>,
        bases: List<String>,
        ownsFolder: Boolean,
    ): Map<String, String> {
        if (!ownsFolder) return emptyMap()
        val orphans =
            files
                .map { it.fileName.toString() }
                .filter { MediaNames.extension(it) in SUBTITLE_EXTENSIONS && bases.none { b -> it.startsWith("$b.") } }
        return if (orphans.isEmpty()) emptyMap() else mapOf("orphan-subtitle" to orphans.sorted().joinToString(", "))
    }

    fun issues(
        nfo: NfoData?,
        nameYear: Int?,
    ): Map<String, String> =
        buildMap {
            if (nfo?.extra?.mojibake == true) put("mojibake-nfo", "The NFO has characters in a wrong encoding (\"Å¡\" instead of \"š\")")
            if (nfo?.year != null &&
                nameYear != null &&
                nfo.year != nameYear
            ) {
                put("year-mismatch", "Year in the NFO ${nfo.year}, in the name $nameYear")
            }
        }

    fun str(s: String): String =
        buildString {
            append('"')
            for (ch in s) {
                when {
                    ch == '"' -> append("\\\"")
                    ch == '\\' -> append("\\\\")
                    ch == '\n' -> append("\\n")
                    ch == '\r' -> append("\\r")
                    ch == '\t' -> append("\\t")
                    ch < ' ' -> append("\\u%04x".format(ch.code))
                    else -> append(ch)
                }
            }
            append('"')
        }

    private fun array(values: List<String>) = values.joinToString(",", "[", "]") { str(it) }
}

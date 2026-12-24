/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.subtitles

import cz.klucon.lumaframe.server.extensions.SubtitleRequest
import cz.klucon.lumaframe.server.extensions.opensubtitles.OpenSubtitlesApi
import java.math.BigInteger
import java.nio.file.Files
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** OpenSubtitles on recorded API responses (shortened) and the file hash. */
class OpenSubtitlesTest {
    private fun fixture(name: String) = javaClass.getResource("/opensubtitles/$name")!!.readText()

    @Test
    fun movieEpisodeAndTitleQuery() {
        val movie = SubtitleRequest("movie", "Pelíšky", 1999, mapOf("tmdb" to "15387", "imdb" to "tt0167116"), hash = "0C189FCA9F5E6200")
        assertEquals(
            "subtitles?foreign_parts_only=include&hearing_impaired=exclude&languages=cs,en&moviehash=0c189fca9f5e6200&tmdb_id=15387",
            OpenSubtitlesApi.searchQuery(movie, listOf("en", "cs"), "exclude", "include"),
        )
        val episode = SubtitleRequest("episode", "Perníkový táta", 2008, mapOf("imdb" to "tt0903747"), 1, 2)
        assertEquals(
            "subtitles?episode_number=2&foreign_parts_only=include&hearing_impaired=include&languages=cs" +
                "&parent_imdb_id=903747&season_number=1",
            OpenSubtitlesApi.searchQuery(episode, listOf("cs"), "x", "include"),
        )
        val unknown = SubtitleRequest("movie", "Kopytem Sem", 2022, emptyMap())
        assertEquals(
            "subtitles?foreign_parts_only=only&hearing_impaired=include&languages=cs&query=kopytem+sem&year=2022",
            OpenSubtitlesApi.searchQuery(unknown, listOf("cs"), "include", "only"),
        )
    }

    @Test
    fun resultsByHashLanguageAndDownload() {
        val hits = OpenSubtitlesApi.hits(fixture("search-hash.json"), listOf("cs", "en"))
        assertEquals(listOf("547186", "8478392", "547200", "547249"), hits.map { it.id }, "languages by order, then download count")
        assertEquals("cs", hits.first().language)
        // A hash match wins over the language and the download count.
        val matched = fixture("search-hash.json").replaceFirst("\"moviehash_match\": false", "\"moviehash_match\": true")
        val first = OpenSubtitlesApi.hits(matched, listOf("en", "cs")).first()
        assertTrue(first.hashMatch && first.id == "8478392", first.toString())
        val episode = OpenSubtitlesApi.hits(fixture("search-episode.json"), listOf("cs"))
        assertEquals(4, episode.size)
        assertTrue(episode.all { it.language == "cs" && it.name.isNotBlank() })
    }

    @Test
    fun downloadSignInAndErrors() {
        val link = OpenSubtitlesApi.downloadLink(fixture("download.json"))
        assertEquals(19, link.remaining)
        assertTrue(link.link.startsWith("https://www.opensubtitles.com/"))
        assertEquals(
            "tok" to "api.opensubtitles.com",
            OpenSubtitlesApi.login("""{"token":"tok","base_url":"api.opensubtitles.com","status":200}"""),
        )
        assertEquals(
            "Download limit reached",
            OpenSubtitlesApi.problem(406, """{"message":"Download limit reached","remaining":0}"""),
        )
        assertEquals("Invalid API key or credentials", OpenSubtitlesApi.problem(401, "<html>"))
    }

    @Test
    fun fileHash() {
        val dir = createTempDirectory("lumaframe-hash")
        try {
            val small = dir.resolve("maly.mkv").also { Files.write(it, ByteArray(1000)) }
            assertNull(MovieHash.of(small), "a file smaller than 128 kB has no hash")
            val bytes = ByteArray(200_000) { (it * 31 + 7).toByte() }
            val video = dir.resolve("video.mkv").also { Files.write(it, bytes) }
            assertEquals(reference(bytes), MovieHash.of(video))
        } finally {
            dir.toFile().deleteRecursively() // only the test's own temporary folder
        }
    }

    /** Independent computation: size + 64-bit numbers (little-endian) from the first and last 64 kB, modulo 2^64. */
    private fun reference(bytes: ByteArray): String {
        val chunk = 65_536
        var sum = BigInteger.valueOf(bytes.size.toLong())
        for (start in listOf(0, bytes.size - chunk)) {
            for (i in start until start + chunk step 8) {
                val le =
                    (7 downTo 0).fold(BigInteger.ZERO) { acc, b ->
                        acc.shiftLeft(8).or(
                            BigInteger.valueOf(
                                (
                                    bytes[i + b].toLong() and
                                        0xFF
                                ),
                            ),
                        )
                    }
                sum = sum.add(le)
            }
        }
        return "%016x".format(sum.mod(BigInteger.ONE.shiftLeft(64)))
    }
}

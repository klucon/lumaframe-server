/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library

/** Names of audio files and folders (spoken word, music). */
object AudioNames {
    val AUDIO_EXTENSIONS = setOf("mp3", "m4a", "m4b", "aac", "ogg", "oga", "opus", "flac", "wma", "wav")

    /** A subfolder with another disc of the same title (CD 1, Disc 2, Část 3). */
    private val DISC_FOLDER = Regex("^(cd|disc|disk|část|cast)\\s*[-_.]?\\s*\\d+$", RegexOption.IGNORE_CASE)

    /** Natural sorting of names ("2 …" before "10 …"), ignoring letter case. */
    val NATURAL: Comparator<String> =
        Comparator { a, b ->
            val x = CHUNK.findAll(a).map { it.value }.toList()
            val y = CHUNK.findAll(b).map { it.value }.toList()
            x.zip(y).map { (p, q) -> chunkCompare(p, q) }.firstOrNull { it != 0 } ?: x.size.compareTo(y.size)
        }

    /** Disc number from a "CD 2" folder. */
    fun discNumber(name: String): Int? =
        DISC_FOLDER
            .find(name.trim())
            ?.let {
                Regex("\\d+")
                    .findAll(it.value)
                    .lastOrNull()
                    ?.value
                    ?.toIntOrNull()
            }

    /** „Interpret - Album“ → (interpret, album); jinak null. */
    fun splitArtist(name: String): Pair<String, String>? =
        name
            .split(ARTIST_SEPARATOR, limit = 2)
            .takeIf { it.size == 2 && it.all { part -> part.isNotBlank() } }
            ?.let { it[0].trim() to it[1].trim() }

    /** A track from the file name: "01 - Title", "01. Title", "1-03 Title" (disc-track); without a number, the whole name. */
    fun parseTrack(base: String): ParsedTrack {
        val m = TRACK.find(base.trim()) ?: return ParsedTrack(MediaNames.readable(base), null, null)
        val title = m.groupValues[3].trim().ifEmpty { base.trim() }
        return ParsedTrack(title, m.groupValues[2].toInt(), m.groupValues[1].takeIf { it.isNotEmpty() }?.toInt())
    }

    private val ARTIST_SEPARATOR = Regex("\\s+[-–]\\s+")
    private val TRACK = Regex("^(?:(\\d{1,2})[-.](?=\\d))?(\\d{1,3})(?:\\s*[-._)]\\s*|\\s+)(.*)$")

    private val CHUNK = Regex("\\d+|\\D+")

    private fun chunkCompare(
        p: String,
        q: String,
    ): Int {
        val numeric = p[0].isDigit() && q[0].isDigit()
        if (!numeric) return p.compareTo(q, ignoreCase = true)
        val a = p.trimStart('0')
        val b = q.trimStart('0')
        return if (a.length != b.length) a.length.compareTo(b.length) else a.compareTo(b)
    }

    fun isAudio(name: String): Boolean = MediaNames.extension(name) in AUDIO_EXTENSIONS

    fun isDiscFolder(name: String): Boolean = DISC_FOLDER.matches(name.trim())
}

/** A track from the file name. */
data class ParsedTrack(
    val title: String,
    val number: Int?,
    val disc: Int?,
)

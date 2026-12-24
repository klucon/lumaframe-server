/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.live

import java.text.Normalizer

/**
 * Channel keys and names for merging sources. Key = region + cleaned name: `CZ: PRIMA [720p]`,
 * `SKY: PRIMA  [1080p]` and `Prima` with `tvg-id` `Prima.cz` all give `czsk:prima`. Only an exact match – "NOVA" and
 * "NOVA SPORT" stay different channels.
 */
object StationKeys {
    /** Country/provider prefix: "CZ:", "SKY:", "CZ|", "|CZ|". */
    private val PREFIX = Regex("""^\s*\|?\s*([A-Za-z]{2,4})\s*[:|]\s*""")

    /** A name starting with a symbol (not a letter or digit). */
    private val SYMBOL = Regex("""^[^\p{L}\p{N}\s]""")

    /** Quality and codec tags in brackets and loose at the end: [720p], (HEVC), HD, FHD, 4K, H265 … */
    private val TAGS = Regex("""\s*[\[(][^\])]*[\])]\s*""")
    private val QUALITY = Regex("""(?i)(\s+|^)(UHD|FHD|HD|SD|4K|8K|HEVC|H\.?26[45]|\d{3,4}P)(?=\s|$)""")
    private val EPG_COUNTRY = Regex("""\.([a-z]{2})$""")
    private val SPACES = Regex("""\s+""")
    private val DIACRITICS = Regex("""\p{Mn}+""")
    private val NON_KEY = Regex("""[^a-z0-9+]""")

    /** Regions merged together (Czechia and Slovakia share channels, Skylink is both Czech and Slovak). */
    private val REGIONS = mapOf("cz" to "czsk", "sk" to "czsk", "sky" to "czsk", "cs" to "czsk")

    /** A separator in the provider's list ("✶⋆✶ PLAY ✶⋆✶"); the bar of the "|CZ|" prefix is not one. */
    fun separator(name: String): Boolean = SYMBOL.containsMatchIn(name.replace(PREFIX, ""))

    /** The channel key; null = a name without content (merges with nothing). */
    fun key(
        name: String,
        epgId: String?,
    ): String? {
        val core = fold(clean(name)).replace(NON_KEY, "").ifEmpty { return null }
        return "${region(name, epgId)}:$core"
    }

    /** The display name: without prefix and quality tags, all-caps words (from 4 letters) with a capital initial. */
    fun displayName(name: String): String =
        clean(name)
            .split(' ')
            .joinToString(" ") { word ->
                if (word.all { !it.isLetter() || it.isUpperCase() } && word.count(Char::isLetter) >= MIN_TITLE) {
                    word.lowercase().replaceFirstChar { it.uppercase() }
                } else {
                    word
                }
            }.ifEmpty { name.trim() }

    /** Source quality for the default order (smaller = earlier): 1080p, unmarked/720p, 4K, H.265 (browsers often transcode it). */
    fun rank(name: String): Int {
        val n = name.uppercase()
        return when {
            "H265" in n || "H.265" in n || "HEVC" in n -> RANK_HEVC
            "4K" in n || "UHD" in n || "2160" in n -> RANK_UHD
            "1080" in n || "FHD" in n -> RANK_FULL_HD
            else -> RANK_OTHER
        }
    }

    /** `epg_id` for comparison between providers: `Prima.Cool.cz`, `PrimaCool.cz` and `cz.Prima Cool HD` → `primacool`. */
    fun epgKey(epgId: String?): String? =
        epgId
            ?.let { fold(it) }
            ?.split(Regex("[^a-z0-9+]+"))
            ?.filter { it.isNotEmpty() && it !in setOf("cz", "sk", "hd", "fhd", "uhd", "sd", "tv") }
            ?.joinToString("")
            ?.ifEmpty { null }

    private fun region(
        name: String,
        epgId: String?,
    ): String {
        val code =
            PREFIX
                .find(name)
                ?.groupValues
                ?.get(1)
                ?.lowercase()
                ?: epgId?.trim()?.lowercase()?.let { EPG_COUNTRY.find(it)?.groupValues?.get(1) }
                ?: ""
        return REGIONS[code] ?: code
    }

    private fun clean(name: String): String {
        var n = name.replace(PREFIX, "").replace(TAGS, " ")
        while (true) {
            val stripped = n.replace(QUALITY, " ").replace(SPACES, " ").trim()
            if (stripped == n) break
            n = stripped
        }
        return n.replace(SPACES, " ").trim()
    }

    private fun fold(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFD).replace(DIACRITICS, "").lowercase()

    private const val MIN_TITLE = 4
    private const val RANK_FULL_HD = 0
    private const val RANK_OTHER = 1
    private const val RANK_UHD = 2
    private const val RANK_HEVC = 3
}

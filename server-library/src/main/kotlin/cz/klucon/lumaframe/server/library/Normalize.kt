/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library

import java.text.Normalizer

/** Text only for **matching**: lower case without diacritics and punctuation. Never used for display (MEDIA-PIPELINE). */
internal fun matchKey(text: String): String =
    Normalizer
        .normalize(text.lowercase(), Normalizer.Form.NFD)
        .replace(Regex("\\p{Mn}+"), "")
        .replace(Regex("[^a-z0-9]+"), "")

/**
 * Canonical genres: Czech and English names from NFO files (TMDB, ČSFD, Kodi) are mapped to one key.
 * An unknown genre gets a key derived from the text, so it can be filtered, it just has no translation.
 */
object Genres {
    /** key → (Czech, English, other variants) */
    val CANONICAL: Map<String, Triple<String, String, List<String>>> =
        linkedMapOf(
            "action" to Triple("Akční", "Action", emptyList()),
            "adventure" to Triple("Dobrodružný", "Adventure", emptyList()),
            "action-adventure" to Triple("Akční a dobrodružný", "Action & Adventure", listOf("Action and Adventure")),
            "animation" to Triple("Animovaný", "Animation", listOf("Animated")),
            "anime" to Triple("Anime", "Anime", emptyList()),
            "biography" to Triple("Životopisný", "Biography", listOf("Biographical", "Biografie")),
            "comedy" to Triple("Komedie", "Comedy", emptyList()),
            "crime" to Triple("Kriminální", "Crime", listOf("Krimi")),
            "disaster" to Triple("Katastrofický", "Disaster", emptyList()),
            "documentary" to Triple("Dokumentární", "Documentary", listOf("Dokument")),
            "drama" to Triple("Drama", "Drama", emptyList()),
            "erotic" to Triple("Erotický", "Erotic", emptyList()),
            "fairy-tale" to Triple("Pohádka", "Fairy Tale", listOf("Pohádkový")),
            "family" to Triple("Rodinný", "Family", emptyList()),
            "fantasy" to Triple("Fantasy", "Fantasy", listOf("Fantazy", "Fantastický")),
            "history" to Triple("Historický", "History", listOf("Historical")),
            "horror" to Triple("Horor", "Horror", emptyList()),
            "kids" to Triple("Pro děti", "Kids", listOf("Dětský", "Children")),
            "music" to Triple("Hudební", "Music", emptyList()),
            "musical" to Triple("Muzikál", "Musical", emptyList()),
            "mystery" to Triple("Mysteriózní", "Mystery", emptyList()),
            "news" to Triple("Zprávy", "News", emptyList()),
            "psychological" to Triple("Psychologický", "Psychological", emptyList()),
            "puppet" to Triple("Loutkový", "Puppet", emptyList()),
            "reality" to Triple("Reality show", "Reality", listOf("Reality TV")),
            "romance" to Triple("Romantický", "Romance", listOf("Romantic")),
            "science-fiction" to Triple("Sci-fi", "Science Fiction", listOf("Vědeckofantastický", "SciFi", "Science-Fiction")),
            "sci-fi-fantasy" to Triple("Sci-fi a fantasy", "Sci-Fi & Fantasy", listOf("Sci-Fi and Fantasy")),
            "short" to Triple("Krátkometrážní", "Short", emptyList()),
            "soap" to Triple("Telenovela", "Soap", listOf("Mýdlová opera")),
            "sport" to Triple("Sportovní", "Sport", listOf("Sports")),
            "talk" to Triple("Talk show", "Talk", emptyList()),
            "thriller" to Triple("Thriller", "Thriller", emptyList()),
            "tv-movie" to Triple("Televizní film", "TV Movie", listOf("TV film")),
            "war" to Triple("Válečný", "War", emptyList()),
            "war-politics" to Triple("Válečný a politický", "War & Politics", listOf("War and Politics")),
            "western" to Triple("Western", "Western", emptyList()),
        )

    private val lookup: Map<String, String> =
        CANONICAL
            .flatMap { (key, names) -> (listOf(names.first, names.second) + names.third).map { matchKey(it) to key } }
            .toMap()

    /** Genre key; an unknown genre gets "x-…" from the matching form (for example "x-loutkovy-muzikal"). */
    fun key(raw: String): String? {
        val m = matchKey(raw)
        return when {
            m.isEmpty() -> null
            else -> lookup[m] ?: "x-$m"
        }
    }
}

/** Languages: ISO 639-1/2 codes and names (cze, ces, czech, čeština …) → ISO 639-1. */
object Languages {
    private val ALIASES: Map<String, List<String>> =
        mapOf(
            "cs" to listOf("cz", "cze", "ces", "czech", "cesky", "cestina"),
            "sk" to listOf("slo", "slk", "slovak", "slovensky", "slovencina"),
            "en" to listOf("eng", "english", "anglicky", "anglictina"),
            "de" to listOf("ger", "deu", "german", "deutsch", "nemecky", "nemcina"),
            "fr" to listOf("fre", "fra", "french", "francais", "francouzsky"),
            "es" to listOf("spa", "spanish", "espanol", "spanelsky"),
            "it" to listOf("ita", "italian", "italsky"),
            "pl" to listOf("pol", "polish", "polsky"),
            "ru" to listOf("rus", "russian", "rusky"),
            "uk" to listOf("ukr", "ukrainian"),
            "hu" to listOf("hun", "hungarian", "madarsky"),
            "pt" to listOf("por", "portuguese"),
            "nl" to listOf("dut", "nld", "dutch"),
            "sv" to listOf("swe", "swedish"),
            "da" to listOf("dan", "danish"),
            "no" to listOf("nor", "nob", "norwegian"),
            "fi" to listOf("fin", "finnish"),
            "hr" to listOf("hrv", "croatian"),
            "sr" to listOf("srp", "serbian"),
            "sl" to listOf("slv", "slovenian"),
            "ro" to listOf("rum", "ron", "romanian"),
            "bg" to listOf("bul", "bulgarian"),
            "el" to listOf("gre", "ell", "greek"),
            "tr" to listOf("tur", "turkish"),
            "ja" to listOf("jpn", "japanese"),
            "zh" to listOf("chi", "zho", "chinese"),
            "ko" to listOf("kor", "korean"),
            "he" to listOf("heb", "hebrew"),
            "ar" to listOf("ara", "arabic"),
        )
    private val lookup = ALIASES.flatMap { (code, names) -> (names + code).map { it to code } }.toMap()
    private val ISO1 = Regex("^[a-z]{2}$")

    /** ISO 639-1, or null when the text does not describe a language ("forced", "sdh" …). */
    fun normalize(raw: String): String? {
        val m = matchKey(raw.substringBefore('-').substringBefore('_'))
        return lookup[m] ?: m.takeIf { ISO1.matches(it) && it !in NOT_LANGUAGES }
    }

    private val NOT_LANGUAGES = setOf("hi", "cc")
}

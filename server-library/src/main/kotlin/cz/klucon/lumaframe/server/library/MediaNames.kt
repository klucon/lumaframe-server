/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library

/** A movie or series name recognised from the canonical form `Title (year) [tmdbid-N] - version partN`. */
data class ParsedTitle(
    val title: String,
    val year: Int?,
    /** External IDs from the name (`[tmdbid-N]`, `{tmdb-N}`, `[tmdb=N]`…): tmdb, imdb, tvdb. */
    val ids: Map<String, String> = emptyMap(),
    val version: String? = null,
    val part: Int = 1,
    /** Does the name match the canonical form? The others are "unidentified". */
    val canonical: Boolean = true,
)

/** Episode number from `SxxEyy` (or `SxxEyy-Ezz`) and episode title from the canonical `Series - S01E01 - Title`. */
data class ParsedEpisode(
    val season: Int,
    val episode: Int,
    val episodeEnd: Int?,
    val title: String?,
)

/**
 * The single canonical naming (LIBRARY-TYPES.md) – the same one tinyMediaManager creates.
 * Variants are not supported; non-canonical names get a readable title but stay unidentified.
 */
object MediaNames {
    val VIDEO_EXTENSIONS =
        setOf("mkv", "mp4", "m4v", "avi", "mov", "wmv", "ts", "m2ts", "mts", "mpg", "mpeg", "webm", "flv", "ogv", "3gp", "divx")
    val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp")

    /** Folders with companion content; they are not standalone titles (handled later as "extras"). */
    val EXTRAS_FOLDERS =
        setOf(
            "extras",
            "trailers",
            "featurettes",
            "behind the scenes",
            "deleted scenes",
            "interviews",
            "scenes",
            "shorts",
            "other",
            "sample",
            "samples",
            "backdrops",
            "theme-music",
        )

    /** Working and system folders of NAS devices and tools that the scan skips. */
    private val IGNORED_FOLDERS = setOf("@eadir", "#recycle", "#snapshot", "lost+found", "\$recycle.bin", "system volume information")

    private const val ID_KEY = "(?:tmdb|imdb|tvdb)(?:id)?"
    private val TITLE =
        Regex(
            "^(?<title>.+?) \\((?<year>\\d{4})\\)(?<ids>(?: ?(?:\\[$ID_KEY[-=][^\\]]+]|\\{$ID_KEY[-=][^}]+}))*)" +
                "(?: - (?<version>.+?))?(?: (?:part|cd|pt)(?<part>\\d{1,2}))?$",
            RegexOption.IGNORE_CASE,
        )

    /**
     * External IDs in the name in all common notations: `[tmdbid-N]` (tinyMediaManager, Jellyfin), `[tmdbid=N]`,
     * `[tmdb=N]` (Emby), `{tmdb-N}` (Plex); the same for imdb and tvdb.
     */
    private val ID =
        Regex(
            "\\[(tmdb|imdb|tvdb)(?:id)?[-=]([^\\]]+)]|\\{(tmdb|imdb|tvdb)(?:id)?[-=]([^}]+)}",
            RegexOption.IGNORE_CASE,
        )
    private val EPISODE = Regex("(?i)(?:^|[^a-z0-9])S(\\d{1,2}|\\d{4})E(\\d{1,4})(?:-?E(\\d{1,4}))?(?![0-9])")
    private val CROSS_EPISODE = Regex("(?i)(?:^|[^a-z0-9])(\\d{1,2})x(\\d{1,3})(?:-(?:\\d{1,2}x)?(\\d{1,3}))?(?![0-9])")
    private val CANONICAL_EPISODE =
        Regex("(?i)^.+? - (?:S\\d{1,2}E\\d{1,3}(?:-E\\d{1,3})?|\\d{1,2}x\\d{1,3}(?:-(?:\\d{1,2}x)?\\d{1,3})?) - (.+)$")
    private val YEAR_TOKEN = Regex("(?<![0-9])(19\\d{2}|20\\d{2})(?![0-9])")
    private val SEASON_FOLDER = Regex("(?i)^(?:season|série|serie|řada|s) ?(\\d{1,3}|\\d{4})(?:\\s*[(\\[][^)\\]]*[)\\]])?$")

    fun isVideo(name: String): Boolean = extension(name) in VIDEO_EXTENSIONS

    fun isImage(name: String): Boolean = extension(name) in IMAGE_EXTENSIONS

    fun extension(name: String): String = name.substringAfterLast('.', "").lowercase()

    fun baseName(name: String): String = if ('.' in name) name.substringBeforeLast('.') else name

    /** Skip the folder? Hidden folders, NAS working folders and tool backups. */
    fun ignoredFolder(name: String): Boolean =
        name.startsWith(".") || name.startsWith("#") || name.lowercase() in IGNORED_FOLDERS || name.lowercase().startsWith(".zaloha")

    /**
     * Season by year (`Season 2021`, `S2021E1001`): YouTube channels in the Jellyfin/Plex form, episode = month and day.
     * Two videos from the same day have the same episode number but are different episodes.
     */
    fun isYearSeason(season: Int?): Boolean = season != null && season in YEAR_SEASONS

    fun isExtrasFolder(name: String): Boolean = name.lowercase() in EXTRAS_FOLDERS

    /** Season number from a `Season N` folder (or `Specials` = 0), otherwise null. */
    fun seasonFolder(name: String): Int? =
        if (name.equals("specials", ignoreCase = true)) {
            0
        } else {
            SEASON_FOLDER
                .find(name)
                ?.groupValues
                ?.get(1)
                ?.toInt()
        }

    fun parseTitle(name: String): ParsedTitle {
        val match = TITLE.find(name.trim())
        if (match != null) {
            val ids =
                ID.findAll(match.groups["ids"]?.value.orEmpty()).associate { id ->
                    // groups 1–2 for [square], 3–4 for {curly} brackets
                    val g = id.groupValues
                    g[1].ifEmpty { g[3] }.lowercase() to g[2].ifEmpty { g[4] }.trim()
                }
            return ParsedTitle(
                title = match.groups["title"]!!.value.trim(),
                year = match.groups["year"]!!.value.toInt(),
                ids = ids,
                version = match.groups["version"]?.value?.trim(),
                part = match.groups["part"]?.value?.toInt() ?: 1,
            )
        }
        return ParsedTitle(title = readable(name), year = YEAR_TOKEN.find(name)?.value?.toInt(), canonical = false)
    }

    fun parseEpisode(name: String): ParsedEpisode? {
        val match = EPISODE.find(name) ?: CROSS_EPISODE.find(name) ?: return null
        val (season, episode, end) = match.destructured
        return ParsedEpisode(
            season = season.toInt(),
            episode = episode.toInt(),
            episodeEnd = end.takeIf { it.isNotEmpty() }?.toInt(),
            title =
                CANONICAL_EPISODE
                    .find(name)
                    ?.groupValues
                    ?.get(1)
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() },
        )
    }

    /**
     * A readable title from a non-canonical file name: dots and underscores to spaces, cut off from the year or technical
     * tags onwards ("Nekanonicky.Nazev.2023.2160p.WEB" → "Nekanonicky Nazev").
     */
    fun readable(name: String): String {
        val spaced = name.replace('.', ' ').replace('_', ' ').trim()
        val cut = YEAR_TOKEN.find(spaced)?.range?.first ?: TECH.find(spaced)?.range?.first ?: spaced.length
        return spaced
            .take(cut)
            .trim()
            .trimEnd('-', '(', '[')
            .trim()
            .ifEmpty { spaced }
    }

    private val YEAR_SEASONS = 1900..2999

    private val TECH = Regex("(?i)\\b(2160p|1080p|720p|480p|4k|uhd|bluray|web-?dl|webrip|hdtv|x264|x265|h264|h265|hevc)\\b")
}

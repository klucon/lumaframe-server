/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.domain

/** Library types according to docs/architecture/LIBRARY-TYPES.md. */
enum class LibraryType(
    val code: String,
) {
    MOVIES("movies"),
    SHOWS("shows"),
    MIXED("mixed"),
    MUSIC("music"),
    AUDIOBOOKS("audiobooks"),
    PODCASTS("podcasts"),
    PHOTOS("photos"),
    BOOKS("books"),
    COMICS("comics"),
    MUSIC_VIDEOS("musicvideos"),
    VIDEOS("videos"),

    /** Video library: content comes from isolated add-ons; the library has no folders and is never scanned. */
    VOD("vod"),

    /** Live TV: channels from live TV add-ons; the library has no folders and is never scanned. */
    LIVE_TV("livetv"),

    /** Internet radio (big test 28. 12.): stations from radio add-ons; no folders, never scanned, created with the first radio add-on. */
    RADIO("radio"),
    ;

    /** Content from add-ons, not from folders on disk. */
    val addonBacked: Boolean get() = this == VOD || this == LIVE_TV || this == RADIO

    /** The scanner can read this type; other types will follow later (comics, podcasts). */
    val supported: Boolean get() = this in SUPPORTED

    companion object {
        private val SUPPORTED = setOf(MOVIES, SHOWS, MIXED, VIDEOS, MUSIC_VIDEOS, AUDIOBOOKS, MUSIC, BOOKS, PHOTOS)

        fun of(code: String): LibraryType? = entries.firstOrNull { it.code == code }
    }
}

data class Library(
    val id: Long,
    val name: String,
    val type: LibraryType,
    val folders: List<String>,
    /** Library metadata language (ISO 639-1); null = server default. */
    val metadataLanguage: String? = null,
    /** The "inbox" folder; it is also in [folders] so that the scanner and folder watching treat it like the others. */
    val inbox: String? = null,
    /** Vault: hidden until the session unlocks it with the vault PIN. */
    val vault: Boolean = false,
) {
    /** The library's own folders without the inbox (the administration edits them separately). */
    val libraryFolders: List<String> get() = folders.filter { it != inbox }
}

/** Metadata languages and countries offered by the administration (add-ons receive the library's resulting language). */
object MetadataLocale {
    val LANGUAGES = listOf("cs", "sk", "en", "de", "pl", "hu", "fr", "es", "it", "ru", "uk")
    val COUNTRIES = listOf("CZ", "SK", "US", "GB", "DE", "AT", "PL", "HU", "FR", "ES", "IT")
    const val DEFAULT_LANGUAGE = "en"
    const val DEFAULT_COUNTRY = "US"
}

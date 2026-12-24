/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.domain

/**
 * A restricted profile under an account. The main profile is the account itself and is not represented in the data.
 * [libraryIds] apply only when [allLibraries] = false and are always intersected with the account's libraries.
 */
data class Profile(
    val id: Long,
    val userId: Long,
    val name: String,
    val hasPin: Boolean,
    val allLibraries: Boolean,
    val libraryIds: Set<Long>,
    /** Child profile: only the listed libraries, leaving it requires the PIN. */
    val child: Boolean = false,
)

/**
 * Playback preferences of a profile. Languages are ISO 639-1/2 in lower case; null = no preference.
 * [subtitleMode]: `off` never, `auto` only when the audio is not in the subtitle language, `always` always, `forced` forced only.
 */
data class PlaybackPreferences(
    val audioLanguage: String? = null,
    val subtitleLanguage: String? = null,
    val subtitleMode: String = "auto",
) {
    companion object {
        val SUBTITLE_MODES = setOf("off", "auto", "always", "forced")
        val LANGUAGE = Regex("^[a-z]{2,3}$")
    }
}

/** Library access: [all] = all libraries, otherwise only [libraryIds]. */
data class LibraryAccess(
    val all: Boolean,
    val libraryIds: Set<Long>,
) {
    fun allows(libraryId: Long): Boolean = all || libraryId in libraryIds

    /** Intersection of two restrictions (account ∩ profile). */
    fun intersect(other: LibraryAccess): LibraryAccess =
        when {
            all -> other
            other.all -> this
            else -> LibraryAccess(false, libraryIds intersect other.libraryIds)
        }

    companion object {
        val ALL = LibraryAccess(true, emptySet())
    }
}

/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.auth

import cz.klucon.lumaframe.server.domain.PlaybackPreferences
import cz.klucon.lumaframe.server.storage.PreferenceStore

/** Playback preferences of the session's active profile: audio language, subtitle language and mode. */
class PreferenceService(
    private val store: PreferenceStore,
) {
    fun get(session: AuthenticatedSession): PlaybackPreferences = store.get(session.user.id, session.profileId)

    /** Saves the active profile's preferences; an invalid language or subtitle mode = IllegalArgumentException. */
    fun set(
        session: AuthenticatedSession,
        preferences: PlaybackPreferences,
    ): PlaybackPreferences {
        val clean =
            preferences.copy(
                audioLanguage =
                    preferences.audioLanguage
                        ?.trim()
                        ?.lowercase()
                        ?.ifEmpty { null },
                subtitleLanguage =
                    preferences.subtitleLanguage
                        ?.trim()
                        ?.lowercase()
                        ?.ifEmpty { null },
            )
        require(listOfNotNull(clean.audioLanguage, clean.subtitleLanguage).all { PlaybackPreferences.LANGUAGE.matches(it) }) {
            "Enter the language as an ISO 639 code (for example en, cs, eng)"
        }
        require(clean.subtitleMode in PlaybackPreferences.SUBTITLE_MODES) { "Unknown subtitle mode" }
        store.save(session.user.id, session.profileId, clean)
        return clean
    }
}

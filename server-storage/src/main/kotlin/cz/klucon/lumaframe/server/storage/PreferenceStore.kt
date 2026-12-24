/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import cz.klucon.lumaframe.server.domain.PlaybackPreferences
import java.sql.PreparedStatement
import java.sql.Types
import javax.sql.DataSource

/** Playback preferences per profile; [profileId] null = the account's main profile. */
class PreferenceStore(
    private val dataSource: DataSource,
) {
    fun get(
        userId: Long,
        profileId: Long?,
    ): PlaybackPreferences =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT audio_language, subtitle_language, subtitle_mode FROM playback_preference " +
                        "WHERE user_id = ? AND COALESCE(profile_id, 0) = ?",
                ).use { st ->
                    st.setLong(1, userId)
                    st.setLong(2, profileId ?: 0)
                    st.executeQuery().use { rs ->
                        if (rs.next()) PlaybackPreferences(rs.getString(1), rs.getString(2), rs.getString(3)) else PlaybackPreferences()
                    }
                }
        }

    fun save(
        userId: Long,
        profileId: Long?,
        preferences: PlaybackPreferences,
    ) {
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "INSERT INTO playback_preference (user_id, profile_id, audio_language, subtitle_language, subtitle_mode) " +
                        "VALUES (?, ?, ?, ?, ?) ON CONFLICT (user_id, (COALESCE(profile_id, 0))) DO UPDATE SET " +
                        "audio_language = EXCLUDED.audio_language, subtitle_language = EXCLUDED.subtitle_language, " +
                        "subtitle_mode = EXCLUDED.subtitle_mode",
                ).use { st ->
                    st.setLong(1, userId)
                    if (profileId == null) st.setNull(2, Types.BIGINT) else st.setLong(2, profileId)
                    st.setText(3, preferences.audioLanguage)
                    st.setText(4, preferences.subtitleLanguage)
                    st.setString(5, preferences.subtitleMode)
                    st.executeUpdate()
                }
        }
    }

    private fun PreparedStatement.setText(
        index: Int,
        value: String?,
    ) = if (value == null) setNull(index, Types.VARCHAR) else setString(index, value)
}

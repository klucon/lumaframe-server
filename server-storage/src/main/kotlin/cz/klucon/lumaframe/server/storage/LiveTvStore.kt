/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.sql.Connection
import java.sql.ResultSet
import java.sql.Timestamp
import java.sql.Types
import java.time.Instant
import javax.sql.DataSource

/** A live TV category from the provider with the administrator's edits. */
data class LiveCategory(
    val addonId: String,
    val id: String,
    val name: String,
    val customName: String?,
    val enabled: Boolean,
    val channels: Int,
) {
    val title: String get() = customName ?: name
}

/** A channel from the provider (data for synchronisation). */
data class LiveChannelSource(
    val id: String,
    val name: String,
    val number: Int?,
    val categoryId: String?,
    val logo: String?,
    val epgId: String?,
    /** A provider separator (for example "✶⋆✶ PLAY ✶⋆✶") – a new channel is hidden right away. */
    val separator: Boolean = false,
    /** The audio of the stream as the add-on reports it (radio): codec and bitrate in kb/s. */
    val audio: LiveAudio? = null,
)

/** Codec (lower case: mp3, aac, flac …) and bitrate in kb/s of a source; null = unknown. */
data class LiveAudio(
    val codec: String?,
    val bitrate: Int?,
)

/** A channel with the administrator's edits; [title] and [displayNumber] are the resulting values. */
data class LiveChannel(
    val id: Long,
    val addonId: String,
    val channelId: String,
    val categoryId: String?,
    val name: String,
    val number: Int?,
    val logo: String?,
    val epgId: String?,
    val customName: String?,
    val customNumber: Int?,
    val hidden: Boolean,
    val missing: Boolean,
    /** The resulting category name (custom, otherwise from the provider). */
    val categoryName: String? = null,
    /** The channel it is a source of; null = not assigned yet. */
    val stationId: Long? = null,
    /** Manual order within the channel; null = by quality. */
    val priority: Int? = null,
    /** Assigned manually – synchronisation does not move it. */
    val pinned: Boolean = false,
    /** The last source check: ok / stall / dead, null = unchecked. */
    val check: LiveCheck? = null,
    /** Audio language set by the administrator, ISO 639 code; null = not specified. */
    val audioLanguage: String? = null,
    /** Content verification by the administrator. */
    val review: LiveReview = LiveReview(),
    /** The audio of the stream as the add-on reports it (radio). */
    val audio: LiveAudio? = null,
) {
    val title: String get() = customName ?: name

    /** The channel number set by the administrator; provider numbers are often just the order within a category. */
    val displayNumber: Int? get() = customNumber
}

/**
 * Source verification by the administrator: [verdict] ok / unsure / wrong (null = unverified), the channel actually broadcast and a note.
 * A source marked "wrong" is not offered to viewers.
 */
data class LiveReview(
    val verdict: String? = null,
    val realName: String? = null,
    val note: String? = null,
    val at: Instant? = null,
)

/** A channel edit by the administrator; null = unchanged, empty text / 0 = remove the custom value. */
data class LiveChannelChange(
    val customName: String? = null,
    val customNumber: Int? = null,
    val hidden: Boolean? = null,
    val audioLanguage: String? = null,
)

/** Live TV categories and channels. */
class LiveTvStore(
    private val dataSource: DataSource,
) {
    /** Category renumbering at the provider, see [LiveCategorySync.renumber]. */
    fun renumber(
        addonId: String,
        categories: List<Pair<String, String>>,
    ): LiveRenumbering? = LiveCategorySync(dataSource).renumber(addonId, categories)

    fun upsertCategories(
        addonId: String,
        categories: List<Pair<String, String>>,
    ) = dataSource.inTransaction { c ->
        // Insert and mark missing ones at once – an interrupted synchronisation does not leave categories half done.
        c
            .prepareStatement(
                "INSERT INTO live_category (addon_id, category_id, name) VALUES (?, ?, ?) " +
                    "ON CONFLICT (addon_id, category_id) DO UPDATE SET name = EXCLUDED.name, seen_at = now(), missing = false",
            ).use { st ->
                categories.forEach { (id, name) ->
                    st.setString(1, addonId)
                    st.setString(2, id)
                    st.setString(3, name)
                    st.addBatch()
                }
                st.executeBatch()
            }
        // Categories not in the list (disabled source) stop being shown. An empty list says nothing.
        if (categories.isNotEmpty()) {
            c.prepareStatement("UPDATE live_category SET missing = true WHERE addon_id = ? AND category_id <> ALL (?)").use { st ->
                st.setString(1, addonId)
                st.setArray(2, c.createArrayOf("text", categories.map { it.first }.toTypedArray()))
                st.executeUpdate()
            }
        }
    }

    fun categories(addonId: String): List<LiveCategory> =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT k.category_id, k.name, k.custom_name, k.enabled, " +
                        "(SELECT count(*) FROM live_channel s WHERE s.addon_id = k.addon_id AND s.category_id = k.category_id " +
                        "AND NOT s.missing) FROM live_category k WHERE k.addon_id = ? AND NOT k.missing " +
                        "ORDER BY k.enabled DESC, k.position NULLS LAST, coalesce(k.custom_name, k.name)",
                ).use { st ->
                    st.setString(1, addonId)
                    st.executeQuery().use { rs ->
                        buildList {
                            while (rs.next()) {
                                add(
                                    LiveCategory(
                                        addonId,
                                        rs.getString(1),
                                        rs.getString(2),
                                        rs.getString(3),
                                        rs.getBoolean(4),
                                        rs.getInt(5),
                                    ),
                                )
                            }
                        }
                    }
                }
        }

    /** Enabling a category and its custom name (empty = original); returns false when the category does not exist. */
    fun updateCategory(
        addonId: String,
        categoryId: String,
        enabled: Boolean?,
        customName: String?,
    ): Boolean =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "UPDATE live_category SET enabled = coalesce(?, enabled), " +
                        "custom_name = CASE WHEN CAST(? AS TEXT) IS NULL THEN custom_name ELSE nullif(CAST(? AS TEXT), '') END " +
                        "WHERE addon_id = ? AND category_id = ?",
                ).use { st ->
                    st.setObject(1, enabled, Types.BOOLEAN)
                    st.setString(2, customName)
                    st.setString(3, customName)
                    st.setString(4, addonId)
                    st.setString(5, categoryId)
                    st.executeUpdate() > 0
                }
        }

    /** Enables or disables several categories at once; returns the number changed (unknown ones are skipped). */
    fun setCategoriesEnabled(
        addonId: String,
        categoryIds: Collection<String>,
        enabled: Boolean,
    ): Int =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "UPDATE live_category SET enabled = ? WHERE addon_id = ? AND category_id = ANY (?) AND enabled <> ?",
                ).use { st ->
                    st.setBoolean(1, enabled)
                    st.setString(2, addonId)
                    st.setArray(3, c.createArrayOf("text", categoryIds.toTypedArray()))
                    st.setBoolean(4, enabled)
                    st.executeUpdate()
                }
        }

    fun enabledCategories(addonId: String): List<String> = categories(addonId).filter { it.enabled }.map { it.id }

    /** Channels of a category from the provider; returns the start time for [markMissing]. */
    fun upsertChannels(
        addonId: String,
        channels: List<LiveChannelSource>,
    ) = dataSource.connection.use { c ->
        c
            .prepareStatement(
                "INSERT INTO live_channel (addon_id, channel_id, category_id, name, number, logo, epg_id, hidden, audio_codec, " +
                    "audio_bitrate) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) " +
                    "ON CONFLICT (addon_id, channel_id) DO UPDATE SET category_id = EXCLUDED.category_id, name = EXCLUDED.name, " +
                    "number = EXCLUDED.number, logo = EXCLUDED.logo, epg_id = EXCLUDED.epg_id, audio_codec = EXCLUDED.audio_codec, " +
                    "audio_bitrate = EXCLUDED.audio_bitrate, missing = false, seen_at = now()",
            ).use { st ->
                channels.forEach { ch ->
                    st.setString(1, addonId)
                    st.setString(2, ch.id)
                    st.setString(3, ch.categoryId)
                    st.setString(4, ch.name)
                    st.setObject(5, ch.number, Types.INTEGER)
                    st.setString(6, ch.logo)
                    st.setString(7, ch.epgId)
                    st.setBoolean(8, ch.separator)
                    st.setString(9, ch.audio?.codec)
                    st.setObject(10, ch.audio?.bitrate, Types.INTEGER)
                    st.addBatch()
                }
                st.executeBatch()
            }
    }

    /** Channels of enabled categories the provider has not confirmed since [since] are marked as missing. */
    fun markMissing(
        addonId: String,
        categoryIds: List<String>,
        since: Instant,
    ) = dataSource.connection.use { c ->
        c
            .prepareStatement(
                "UPDATE live_channel SET missing = true WHERE addon_id = ? AND category_id = ANY (?) AND seen_at < ?",
            ).use { st ->
                st.setString(1, addonId)
                st.setArray(2, c.createArrayOf("text", categoryIds.toTypedArray()))
                st.setTimestamp(3, Timestamp.from(since))
                st.executeUpdate()
            }
    }

    /** The current database time (the same clock as `now()` in seen_at). */
    fun databaseNow(): Instant =
        dataSource.connection.use { c ->
            c.createStatement().use { st -> st.executeQuery("SELECT now()").use { rs -> rs.next().let { rs.getTimestamp(1).toInstant() } } }
        }

    /** Channels of enabled categories; [all] = including hidden and missing ones (admin). */
    fun channels(
        addonIds: Collection<String>,
        all: Boolean,
    ): List<LiveChannel> =
        dataSource.connection.use { c ->
            // A category the provider no longer has (removed source) hides its channels too –
            // they are never marked as missing in it.
            val filter = if (all) "" else "AND NOT k.missing AND NOT s.hidden AND NOT s.missing AND s.verdict IS DISTINCT FROM 'wrong' "
            c
                .prepareStatement(
                    "$CHANNEL_SQL WHERE k.enabled AND s.addon_id = ANY (?) $filter" +
                        "ORDER BY s.custom_number NULLS LAST, k.position NULLS LAST, coalesce(k.custom_name, k.name), " +
                        "s.number NULLS LAST, coalesce(s.custom_name, s.name)",
                ).use { st ->
                    st.setArray(1, c.createArrayOf("text", addonIds.toTypedArray()))
                    st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toChannel()) } }
                }
        }

    fun channel(id: Long): LiveChannel? =
        dataSource.connection.use { c ->
            c.prepareStatement("$CHANNEL_SQL WHERE s.id = ?").use { st ->
                st.setLong(1, id)
                st.executeQuery().use { rs -> if (rs.next()) rs.toChannel() else null }
            }
        }

    fun updateChannel(
        id: Long,
        change: LiveChannelChange,
    ): Boolean = dataSource.connection.use { c -> update(c, id, change) }

    /** Stores a source verification; null = unchanged, empty text = remove. The date changes only with the verdict. */
    fun review(
        id: Long,
        change: LiveReview,
    ): Boolean =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "UPDATE live_channel s SET verdict = nullif(coalesce(v.verdict, s.verdict), ''), " +
                        "real_name = nullif(coalesce(v.real_name, s.real_name), ''), note = nullif(coalesce(v.note, s.note), ''), " +
                        "reviewed_at = CASE v.verdict WHEN '' THEN NULL ELSE " +
                        "CASE WHEN v.verdict IS NULL THEN s.reviewed_at ELSE now() END END " +
                        "FROM (SELECT CAST(? AS TEXT) AS verdict, CAST(? AS TEXT) AS real_name, CAST(? AS TEXT) AS note) v " +
                        "WHERE s.id = ?",
                ).use { st ->
                    st.setString(1, change.verdict)
                    st.setString(2, change.realName)
                    st.setString(3, change.note)
                    st.setLong(4, id)
                    st.executeUpdate() > 0
                }
        }

    private fun update(
        c: Connection,
        id: Long,
        change: LiveChannelChange,
    ): Boolean =
        c
            .prepareStatement(
                "UPDATE live_channel SET " +
                    "custom_name = CASE WHEN CAST(? AS TEXT) IS NULL THEN custom_name ELSE nullif(CAST(? AS TEXT), '') END, " +
                    "custom_number = CASE WHEN CAST(? AS INTEGER) IS NULL THEN custom_number ELSE nullif(CAST(? AS INTEGER), 0) END, " +
                    "hidden = coalesce(?, hidden), " +
                    "audio_language = CASE WHEN CAST(? AS TEXT) IS NULL THEN audio_language ELSE nullif(CAST(? AS TEXT), '') END " +
                    "WHERE id = ?",
            ).use { st ->
                st.setString(1, change.customName)
                st.setString(2, change.customName)
                st.setObject(3, change.customNumber, Types.INTEGER)
                st.setObject(4, change.customNumber, Types.INTEGER)
                st.setObject(5, change.hidden, Types.BOOLEAN)
                st.setString(6, change.audioLanguage)
                st.setString(7, change.audioLanguage)
                st.setLong(8, id)
                st.executeUpdate() > 0
            }

    private fun ResultSet.toChannel() =
        LiveChannel(
            getLong("id"),
            getString("addon_id"),
            getString("channel_id"),
            getString("category_id"),
            getString("name"),
            getObject("number") as Int?,
            getString("logo"),
            getString("epg_id"),
            getString("custom_name"),
            getObject("custom_number") as Int?,
            getBoolean("hidden"),
            getBoolean("missing"),
            getString("category_name"),
            getObject("station_id") as Long?,
            getObject("priority") as Int?,
            getBoolean("pinned"),
            getString("check_status")?.let {
                LiveCheck(
                    it,
                    getString("check_codec"),
                    getObject("check_width") as Int?,
                    getObject("check_height") as Int?,
                    getTimestamp("checked_at").toInstant(),
                )
            },
            getString("audio_language"),
            LiveReview(getString("verdict"), getString("real_name"), getString("note"), getTimestamp("reviewed_at")?.toInstant()),
            LiveAudio(getString("audio_codec"), getObject("audio_bitrate") as Int?).takeIf { it.codec != null || it.bitrate != null },
        )

    private companion object {
        const val CHANNEL_SQL =
            "SELECT s.id, s.addon_id, s.channel_id, s.category_id, s.name, s.number, s.logo, s.epg_id, s.custom_name, " +
                "s.custom_number, s.hidden, s.missing, coalesce(k.custom_name, k.name) AS category_name, s.station_id, s.priority, " +
                "s.pinned, s.check_status, s.check_codec, s.check_width, s.check_height, s.checked_at, s.audio_language, " +
                "s.verdict, s.real_name, s.note, s.reviewed_at, s.audio_codec, s.audio_bitrate " +
                "FROM live_channel s " +
                "LEFT JOIN live_category k ON k.addon_id = s.addon_id AND k.category_id = s.category_id"
    }
}

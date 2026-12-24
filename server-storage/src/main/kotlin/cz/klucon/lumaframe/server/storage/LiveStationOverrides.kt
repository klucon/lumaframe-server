/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import javax.sql.DataSource

/** The channel guide: automatic (EPG ID of the sources), a manually selected guide channel, or no guide. */
sealed interface StationGuide {
    data object Auto : StationGuide

    data object None : StationGuide

    data class Manual(
        val id: String,
    ) : StationGuide
}

/** Manual edits of live TV channels: guide and reset to the default state. */
class LiveStationOverrides(
    private val dataSource: DataSource,
) {
    /** Sets the channel guide; false = the channel does not exist. */
    fun setGuide(
        stationId: Long,
        guide: StationGuide,
    ): Boolean =
        dataSource.connection.use { c ->
            c.prepareStatement("UPDATE live_station SET guide_mode = ?, guide_id = ? WHERE id = ?").use { st ->
                st.setString(
                    1,
                    when (guide) {
                        StationGuide.Auto -> "auto"
                        StationGuide.None -> "none"
                        is StationGuide.Manual -> "manual"
                    },
                )
                st.setString(2, (guide as? StationGuide.Manual)?.id)
                st.setLong(THIRD, stationId)
                st.executeUpdate() > 0
            }
        }

    /** The channel guide (only the non-automatic ones). */
    fun guides(): Map<Long, StationGuide> =
        dataSource.connection.use { c ->
            c.prepareStatement("SELECT id, guide_mode, guide_id FROM live_station WHERE guide_mode <> 'auto'").use { st ->
                st.executeQuery().use { rs ->
                    buildMap {
                        while (rs.next()) {
                            put(
                                rs.getLong(1),
                                if (rs.getString(2) ==
                                    "manual"
                                ) {
                                    StationGuide.Manual(rs.getString(THIRD).orEmpty())
                                } else {
                                    StationGuide.None
                                },
                            )
                        }
                    }
                }
            }
        }

    /** Channel logo from the source [channelId] (null = automatic); removes a custom uploaded logo. False = the channel does not exist. */
    fun setLogoChannel(
        stationId: Long,
        channelId: Long?,
    ): Boolean =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "UPDATE live_station SET logo_channel = ?, custom_logo = NULL, custom_logo_type = NULL WHERE id = ?",
                ).use { st ->
                    st.setObject(1, channelId, java.sql.Types.BIGINT)
                    st.setLong(2, stationId)
                    st.executeUpdate() > 0
                }
        }

    /** A custom channel logo (image and its MIME type). False = the channel does not exist. */
    fun setCustomLogo(
        stationId: Long,
        image: ByteArray,
        type: String,
    ): Boolean =
        dataSource.connection.use { c ->
            c.prepareStatement("UPDATE live_station SET custom_logo = ?, custom_logo_type = ? WHERE id = ?").use { st ->
                st.setBytes(1, image)
                st.setString(2, type)
                st.setLong(THIRD, stationId)
                st.executeUpdate() > 0
            }
        }

    /** The custom channel logo and its MIME type; null = the channel has none. */
    fun customLogo(stationId: Long): Pair<ByteArray, String>? =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT custom_logo, custom_logo_type FROM live_station WHERE id = ? AND custom_logo IS NOT NULL",
                ).use { st ->
                    st.setLong(1, stationId)
                    st.executeQuery().use { rs -> if (rs.next()) rs.getBytes(1) to rs.getString(2) else null }
                }
        }

    /**
     * Resets the channels [stationIds] (null = all) to the default state: removes the custom name, number, hiding, guide,
     * logo and rejected merges; removes their sources' custom values, order and pinning. Returns the add-ons of the affected sources
     * (the sources are then reassigned to them automatically).
     */
    fun reset(stationIds: Collection<Long>?): Set<String> =
        dataSource.connection.use { c ->
            val filter = if (stationIds == null) "" else " WHERE station_id = ANY (?)"
            val addons =
                c.prepareStatement("SELECT DISTINCT addon_id FROM live_channel$filter").use { st ->
                    stationIds?.let { st.setArray(1, c.createArrayOf("bigint", it.toTypedArray())) }
                    st.executeQuery().use { rs -> buildSet { while (rs.next()) add(rs.getString(1)) } }
                }
            c
                .prepareStatement(
                    "UPDATE live_channel SET pinned = false, priority = NULL, custom_name = NULL, custom_number = NULL, " +
                        "hidden = false$filter",
                ).use { st ->
                    stationIds?.let { st.setArray(1, c.createArrayOf("bigint", it.toTypedArray())) }
                    st.executeUpdate()
                }
            c
                .prepareStatement(
                    "UPDATE live_station SET custom_name = NULL, custom_number = NULL, hidden = false, merge_dismissed = false, " +
                        "guide_mode = 'auto', guide_id = NULL, logo_channel = NULL, custom_logo = NULL, custom_logo_type = NULL" +
                        if (stationIds == null) "" else " WHERE id = ANY (?)",
                ).use { st ->
                    stationIds?.let { st.setArray(1, c.createArrayOf("bigint", it.toTypedArray())) }
                    st.executeUpdate()
                }
            addons
        }

    private companion object {
        const val THIRD = 3
    }
}

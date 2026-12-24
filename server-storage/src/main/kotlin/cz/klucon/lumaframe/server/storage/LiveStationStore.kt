/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.sql.Connection
import java.sql.ResultSet
import java.sql.Types
import javax.sql.DataSource

/** Live TV channels: what the viewer sees; the sources are provider channels ([LiveChannel]). */
data class LiveStation(
    val id: Long,
    val originAddon: String,
    val mergeKey: String?,
    val name: String,
    val customName: String?,
    val customNumber: Int?,
    val hidden: Boolean,
    val mergeDismissed: Boolean,
    /** Guide: auto (EPG ID of the sources), manual ([guideId]), none. */
    val guideMode: String = "auto",
    val guideId: String? = null,
    /** The logo of the selected source; null = the first source that has a logo. */
    val logoChannel: Long? = null,
    /** The hash of a custom uploaded logo; null = no custom logo. */
    val customLogo: String? = null,
) {
    val title: String get() = customName ?: name
}

/** A channel source for assignment: a provider channel with its key and the administrator's existing edits. */
data class StationSource(
    val channelId: Long,
    val stationId: Long?,
    val pinned: Boolean,
    val key: String?,
    val name: String,
    val customName: String?,
    val customNumber: Int?,
    val hidden: Boolean,
)

/** A channel edit; null = unchanged, empty text / 0 = remove the custom value. */
data class LiveStationChange(
    val customName: String? = null,
    val customNumber: Int? = null,
    val hidden: Boolean? = null,
)

/** Channels and source assignment. */
class LiveStationStore(
    val dataSource: DataSource,
) {
    /**
     * Assigns the sources of the add-on [addonId] to channels by key (manually assigned sources stay). A new channel
     * takes over the existing edits of its sources: the custom name and the lowest custom number; it is hidden only when all
     * its sources are hidden. Returns the number of the add-on's channels.
     */
    fun assign(
        addonId: String,
        sources: List<StationSource>,
        displayName: (String) -> String,
    ): Int =
        dataSource.connection.use { c ->
            c.autoCommit = false
            try {
                val existing = stationIds(c, addonId)
                sources
                    .filter { !it.pinned }
                    .groupBy { it.key ?: "#${it.channelId}" }
                    .forEach { (key, group) ->
                        val station = existing[key] ?: create(c, addonId, key, group, displayName)
                        move(c, group.filter { it.stationId != station }.map { it.channelId }, station, pinned = false)
                    }
                deleteEmpty(c)
                c.commit()
                c.prepareStatement("SELECT count(DISTINCT station_id) FROM live_channel WHERE addon_id = ?").use { st ->
                    st.setString(1, addonId)
                    st.executeQuery().use { rs ->
                        rs.next()
                        rs.getInt(1)
                    }
                }
            } catch (e: java.sql.SQLException) {
                c.rollback()
                throw e
            } finally {
                // Roll back an uncommitted change (any exception) before switching autoCommit would commit it.
                c.rollback()
                c.autoCommit = true
            }
        }

    /** Add-ons that have sources without a channel (first start after an update, new channels). */
    fun unassignedAddons(): List<String> =
        dataSource.connection.use { c ->
            c.prepareStatement("SELECT DISTINCT addon_id FROM live_channel WHERE station_id IS NULL").use { st ->
                st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
            }
        }

    fun station(id: Long): LiveStation? =
        dataSource.connection.use { c ->
            c.prepareStatement("$STATION_SQL WHERE id = ?").use { st ->
                st.setLong(1, id)
                st.executeQuery().use { rs -> if (rs.next()) rs.toStation() else null }
            }
        }

    fun stations(): List<LiveStation> =
        dataSource.connection.use { c ->
            c.prepareStatement("$STATION_SQL ORDER BY custom_number NULLS LAST, coalesce(custom_name, name)").use { st ->
                st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toStation()) } }
            }
        }

    fun update(
        id: Long,
        change: LiveStationChange,
    ): Boolean =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "UPDATE live_station SET " +
                        "custom_name = CASE WHEN CAST(? AS TEXT) IS NULL THEN custom_name ELSE nullif(CAST(? AS TEXT), '') END, " +
                        "custom_number = CASE WHEN CAST(? AS INTEGER) IS NULL THEN custom_number ELSE nullif(CAST(? AS INTEGER), 0) END, " +
                        "hidden = coalesce(?, hidden) WHERE id = ?",
                ).use { st ->
                    st.setString(1, change.customName)
                    st.setString(2, change.customName)
                    st.setObject(3, change.customNumber, Types.INTEGER)
                    st.setObject(4, change.customNumber, Types.INTEGER)
                    st.setObject(5, change.hidden, Types.BOOLEAN)
                    st.setLong(6, id)
                    st.executeUpdate() > 0
                }
        }

    /**
     * Manually moves the source [channelId] to the channel [stationId]; null = split into its own new channel. The moved source
     * is pinned – synchronisation does not move it back. Returns the source's channel, null = the source does not exist.
     */
    fun moveSource(
        channelId: Long,
        stationId: Long?,
    ): Long? =
        dataSource.connection.use { c ->
            val source =
                c.prepareStatement("SELECT addon_id, name, station_id FROM live_channel WHERE id = ?").use { st ->
                    st.setLong(1, channelId)
                    st.executeQuery().use { rs ->
                        if (rs.next()) Triple(rs.getString(1), rs.getString(2), rs.getObject(3) as Long?) else null
                    }
                } ?: return null
            val target = stationId ?: insert(c, source.first, null, source.second, null, null, false)
            move(c, listOf(channelId), target, pinned = true)
            // A channel emptied by a manual move vanishes along with its custom name (the administrator merged it into another)
            source.third?.takeIf { it != target }?.let {
                if (isEmpty(c, it)) {
                    inheritGroups(c, target, listOf(it))
                    inheritUserData(c, target, listOf(it))
                }
                deleteIfEmpty(c, listOf(it))
            }
            deleteEmpty(c)
            target
        }

    fun setPriority(
        channelId: Long,
        priority: Int?,
    ): Boolean =
        dataSource.connection.use { c ->
            c.prepareStatement("UPDATE live_channel SET priority = ? WHERE id = ?").use { st ->
                st.setObject(1, priority, Types.INTEGER)
                st.setLong(2, channelId)
                st.executeUpdate() > 0
            }
        }

    /** Merges the channels [others] into [target] (the sources are pinned, empty channels vanish). */
    fun merge(
        target: Long,
        others: Collection<Long>,
    ) = dataSource.connection.use { c ->
        c
            .prepareStatement(
                "UPDATE live_channel SET station_id = ?, pinned = true WHERE station_id = ANY (?)",
            ).use { st ->
                st.setLong(1, target)
                st.setArray(2, c.createArrayOf("bigint", others.filter { it != target }.toTypedArray()))
                st.executeUpdate()
            }
        inheritGroups(c, target, others.filter { it != target })
        inheritUserData(c, target, others.filter { it != target })
        // Merged channels vanish – one entry stays in the list
        deleteIfEmpty(c, others.filter { it != target })
        deleteEmpty(c)
    }

    /** A merge proposal rejected – the channels are not offered again. */
    fun dismiss(ids: Collection<Long>) =
        dataSource.connection.use { c ->
            c.prepareStatement("UPDATE live_station SET merge_dismissed = true WHERE id = ANY (?)").use { st ->
                st.setArray(1, c.createArrayOf("bigint", ids.toTypedArray()))
                st.executeUpdate()
            }
        }

    private fun stationIds(
        c: Connection,
        addonId: String,
    ): Map<String, Long> =
        c.prepareStatement("SELECT merge_key, id FROM live_station WHERE origin_addon = ? AND merge_key IS NOT NULL").use { st ->
            st.setString(1, addonId)
            st.executeQuery().use { rs -> buildMap { while (rs.next()) put(rs.getString(1), rs.getLong(2)) } }
        }

    private fun create(
        c: Connection,
        addonId: String,
        key: String,
        group: List<StationSource>,
        displayName: (String) -> String,
    ): Long {
        val main = group.minBy { it.channelId }
        return insert(
            c,
            addonId,
            key,
            displayName(main.name),
            group.firstNotNullOfOrNull { it.customName },
            group.mapNotNull { it.customNumber }.minOrNull(),
            group.all { it.hidden },
        )
    }

    @Suppress("LongParameterList")
    private fun insert(
        c: Connection,
        addonId: String,
        key: String?,
        name: String,
        customName: String?,
        customNumber: Int?,
        hidden: Boolean,
    ): Long =
        c
            .prepareStatement(
                "INSERT INTO live_station (origin_addon, merge_key, name, custom_name, custom_number, hidden) " +
                    "VALUES (?, ?, ?, ?, ?, ?) RETURNING id",
            ).use { st ->
                st.setString(1, addonId)
                st.setString(2, key)
                st.setString(3, name)
                st.setString(4, customName)
                st.setObject(5, customNumber, Types.INTEGER)
                st.setBoolean(6, hidden)
                st.executeQuery().use { rs ->
                    rs.next()
                    rs.getLong(1)
                }
            }

    private fun move(
        c: Connection,
        channels: List<Long>,
        station: Long,
        pinned: Boolean,
    ) {
        if (channels.isEmpty()) return
        c.prepareStatement("UPDATE live_channel SET station_id = ?, pinned = ? WHERE id = ANY (?)").use { st ->
            st.setLong(1, station)
            st.setBoolean(2, pinned)
            st.setArray(3, c.createArrayOf("bigint", channels.toTypedArray()))
            st.executeUpdate()
        }
    }

    /** Channels without sources vanish only when the administrator set nothing on them. */
    private fun deleteEmpty(c: Connection) =
        c
            .prepareStatement(
                "DELETE FROM live_station t WHERE NOT EXISTS (SELECT 1 FROM live_channel s WHERE s.station_id = t.id) " +
                    "AND t.custom_name IS NULL AND t.custom_number IS NULL AND t.guide_mode = 'auto' AND t.custom_logo IS NULL " +
                    "AND NOT EXISTS (SELECT 1 FROM live_group_station g WHERE g.station_id = t.id)",
            ).use { it.executeUpdate() }

    private fun ResultSet.toStation() =
        LiveStation(
            getLong("id"),
            getString("origin_addon"),
            getString("merge_key"),
            getString("name"),
            getString("custom_name"),
            getObject("custom_number") as Int?,
            getBoolean("hidden"),
            getBoolean("merge_dismissed"),
            getString("guide_mode"),
            getString("guide_id"),
            getObject("logo_channel") as Long?,
            getString("custom_logo_hash"),
        )

    private companion object {
        const val STATION_SQL =
            "SELECT id, origin_addon, merge_key, name, custom_name, custom_number, hidden, merge_dismissed, guide_mode, guide_id, " +
                "logo_channel, md5(custom_logo) AS custom_logo_hash FROM live_station"
    }
}

private fun isEmpty(
    c: Connection,
    stationId: Long,
): Boolean =
    c.prepareStatement("SELECT NOT EXISTS (SELECT 1 FROM live_channel WHERE station_id = ?)").use { st ->
        st.setLong(1, stationId)
        st.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
    }

/** Deletes the channels [ids] that have no source (manual merge / move). */
private fun deleteIfEmpty(
    c: Connection,
    ids: Collection<Long>,
) = c
    .prepareStatement(
        "DELETE FROM live_station t WHERE t.id = ANY (?) AND NOT EXISTS (SELECT 1 FROM live_channel s WHERE s.station_id = t.id)",
    ).use { st ->
        st.setArray(1, c.createArrayOf("bigint", ids.toTypedArray()))
        st.executeUpdate()
    }

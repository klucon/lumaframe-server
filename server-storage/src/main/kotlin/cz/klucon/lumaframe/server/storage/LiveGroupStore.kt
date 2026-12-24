/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.sql.Connection
import javax.sql.DataSource

/** A custom live TV category; [stations] = the number of filed channels. */
data class LiveGroup(
    val id: Long,
    val name: String,
    val position: Int,
    val stations: Int = 0,
)

/** The administrator's custom categories, channel filing and the switch whether the apps show channels by them. */
class LiveGroupStore(
    private val dataSource: DataSource,
) {
    private val settings = SetupStore(dataSource)

    /** Enabled = the apps show only channels filed into custom categories. */
    var active: Boolean
        get() = settings.setting(ACTIVE) == "true"
        set(value) = settings.setSetting(ACTIVE, value.toString())

    fun groups(): List<LiveGroup> =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT g.id, g.name, g.position, (SELECT count(*) FROM live_group_station s WHERE s.group_id = g.id) " +
                        "FROM live_group g ORDER BY g.position, g.id",
                ).use { st ->
                    st.executeQuery().use { rs ->
                        buildList { while (rs.next()) add(LiveGroup(rs.getLong(1), rs.getString(2), rs.getInt(3), rs.getInt(4))) }
                    }
                }
        }

    /** A new category at the end of the list; null = a category with this name already exists. */
    fun create(name: String): LiveGroup? =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "INSERT INTO live_group (name, position) SELECT ?, coalesce(max(position), 0) + 1 FROM live_group " +
                        "ON CONFLICT (lower(name)) DO NOTHING RETURNING id, position",
                ).use { st ->
                    st.setString(1, name)
                    st.executeQuery().use { rs -> if (rs.next()) LiveGroup(rs.getLong(1), name, rs.getInt(2)) else null }
                }
        }

    /** Renames a category; false = it does not exist, or another one already has the name. */
    fun rename(
        id: Long,
        name: String,
    ): Boolean =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "UPDATE live_group SET name = ? WHERE id = ? " +
                        "AND NOT EXISTS (SELECT 1 FROM live_group o WHERE o.id <> ? AND lower(o.name) = lower(?))",
                ).use { st ->
                    st.setString(1, name)
                    st.setLong(2, id)
                    st.setLong(3, id)
                    st.setString(4, name)
                    st.executeUpdate() > 0
                }
        }

    /** Deletes a category; the channels stay. */
    fun delete(id: Long): Boolean =
        dataSource.connection.use { c ->
            c.prepareStatement("DELETE FROM live_group WHERE id = ?").use { st ->
                st.setLong(1, id)
                st.executeUpdate() > 0
            }
        }

    /** Category order by [ids]; the unlisted ones stay after them in their current order. */
    fun order(ids: List<Long>) =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "UPDATE live_group g SET position = n.position FROM (SELECT id, row_number() OVER " +
                        "(ORDER BY array_position(CAST(? AS bigint[]), id) NULLS LAST, position, id) AS position FROM live_group) n " +
                        "WHERE n.id = g.id",
                ).use { st ->
                    st.setArray(1, c.createArrayOf("bigint", ids.toTypedArray()))
                    st.executeUpdate()
                }
        }

    /** Files channels into a category ([member] = true), or removes them from it; returns the number changed. */
    fun assign(
        groupId: Long,
        stationIds: Collection<Long>,
        member: Boolean,
    ): Int =
        dataSource.connection.use { c ->
            val sql =
                if (member) {
                    "INSERT INTO live_group_station (group_id, station_id) SELECT g.id, t.id FROM live_group g, live_station t " +
                        "WHERE g.id = ? AND t.id = ANY (?) ON CONFLICT DO NOTHING"
                } else {
                    "DELETE FROM live_group_station WHERE group_id = ? AND station_id = ANY (?)"
                }
            c.prepareStatement(sql).use { st ->
                st.setLong(1, groupId)
                st.setArray(2, c.createArrayOf("bigint", stationIds.toTypedArray()))
                st.executeUpdate()
            }
        }

    /** Categories of each filed channel in category order. */
    fun membership(): Map<Long, List<LiveGroup>> =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT s.station_id, g.id, g.name, g.position FROM live_group_station s JOIN live_group g ON g.id = s.group_id " +
                        "ORDER BY g.position, g.id",
                ).use { st ->
                    st.executeQuery().use { rs ->
                        buildMap<Long, MutableList<LiveGroup>> {
                            while (rs.next()) {
                                getOrPut(rs.getLong(1)) { mutableListOf() }.add(LiveGroup(rs.getLong(2), rs.getString(3), rs.getInt(4)))
                            }
                        }
                    }
                }
        }

    private companion object {
        const val ACTIVE = "live.groups.active"
    }
}

/** Merged channels [from] hand their custom categories to the channel [target], otherwise merging would remove it from the apps. */
internal fun inheritGroups(
    c: Connection,
    target: Long,
    from: Collection<Long>,
) = c
    .prepareStatement(
        "INSERT INTO live_group_station (group_id, station_id) SELECT DISTINCT group_id, CAST(? AS bigint) FROM live_group_station " +
            "WHERE station_id = ANY (?) ON CONFLICT DO NOTHING",
    ).use { st ->
        st.setLong(1, target)
        st.setArray(2, c.createArrayOf("bigint", from.toTypedArray()))
        st.executeUpdate()
    }

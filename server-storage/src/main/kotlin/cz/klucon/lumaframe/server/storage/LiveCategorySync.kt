/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.sql.Connection
import java.sql.SQLException
import javax.sql.DataSource

/** A renumbering result: names of enabled categories that were carried over and those the provider no longer has. */
data class LiveRenumbering(
    val kept: List<String>,
    val lost: List<String>,
)

private const val MIN_COMMON = 5
private val SPACES = Regex("\\s+")

private fun same(name: String) = name.trim().replace(SPACES, " ")

/**
 * IPTV providers renumber categories after restoring their panel and the same ID then belongs to completely different content.
 * This is recognised by most shared IDs having a different name. Renaming a few categories is not a renumbering,
 * and neither is a completely different set of IDs (switching to another playlist): old categories do not collide
 * and apply again on return.
 */
fun renumbered(
    old: Map<String, String>,
    new: Map<String, String>,
): Boolean {
    if (old.isEmpty() || new.isEmpty()) return false
    val common = old.keys.intersect(new.keys)
    val changed = common.count { same(old.getValue(it)) != same(new.getValue(it)) }
    return common.size >= MIN_COMMON && changed * 2 > common.size
}

/** Replacing categories after a renumbering; the administrator's settings carry over only to a category with exactly the same name. */
class LiveCategorySync(
    private val dataSource: DataSource,
) {
    private data class Old(
        val id: String,
        val name: String,
        val customName: String?,
        val enabled: Boolean,
        val position: Int?,
    )

    /** Returns null when the provider did not renumber the categories (nothing changes). */
    fun renumber(
        addonId: String,
        categories: List<Pair<String, String>>,
    ): LiveRenumbering? =
        dataSource.connection.use { c ->
            c.autoCommit = false
            try {
                val old = load(c, addonId)
                val result =
                    if (renumbered(old.associate { it.id to it.name }, categories.toMap())) replace(c, addonId, old, categories) else null
                c.commit()
                result
            } catch (e: SQLException) {
                c.rollback()
                throw e
            } finally {
                // Roll back an uncommitted change (any exception) before switching autoCommit would commit it.
                c.rollback()
                c.autoCommit = true
            }
        }

    private fun load(
        c: Connection,
        addonId: String,
    ): List<Old> =
        c
            .prepareStatement(
                "SELECT category_id, name, custom_name, enabled, position FROM live_category WHERE addon_id = ? FOR UPDATE",
            ).use { st ->
                st.setString(1, addonId)
                st.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            add(Old(rs.getString(1), rs.getString(2), rs.getString(3), rs.getBoolean(4), rs.getObject(5) as Int?))
                        }
                    }
                }
            }

    private fun replace(
        c: Connection,
        addonId: String,
        old: List<Old>,
        categories: List<Pair<String, String>>,
    ): LiveRenumbering {
        // Channels with old IDs do not play; loading channels confirms the valid ones again.
        for (sql in listOf("UPDATE live_channel SET missing = true WHERE addon_id = ?", "DELETE FROM live_category WHERE addon_id = ?")) {
            c.prepareStatement(sql).use { st ->
                st.setString(1, addonId)
                st.executeUpdate()
            }
        }
        // The name must be unique on both sides, otherwise it is not certain which category the settings belong to.
        val settings = old.groupBy { same(it.name) }.filterValues { it.size == 1 }.mapValues { it.value.single() }
        val unique =
            categories
                .groupingBy { same(it.second) }
                .eachCount()
                .filterValues { it == 1 }
                .keys
        c
            .prepareStatement(
                "INSERT INTO live_category (addon_id, category_id, name, custom_name, enabled, position) VALUES (?, ?, ?, ?, ?, ?) " +
                    "ON CONFLICT (addon_id, category_id) DO NOTHING",
            ).use { st ->
                categories.forEach { (id, name) ->
                    val carried = settings[same(name)]?.takeIf { same(name) in unique }
                    st.setString(1, addonId)
                    st.setString(2, id)
                    st.setString(3, name)
                    st.setString(4, carried?.customName)
                    st.setBoolean(5, carried?.enabled == true)
                    st.setObject(6, carried?.position, java.sql.Types.INTEGER)
                    st.addBatch()
                }
                st.executeBatch()
            }
        val (kept, lost) = old.filter { it.enabled }.partition { settings[same(it.name)] === it && same(it.name) in unique }
        return LiveRenumbering(kept.map { it.name }, lost.map { it.name })
    }
}

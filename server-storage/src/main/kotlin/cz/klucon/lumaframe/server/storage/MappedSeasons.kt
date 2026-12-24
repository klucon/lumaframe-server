/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.sql.Connection

/**
 * A manually assigned episode belongs in the catalog under its season, not under the season from the file name. The scan always
 * returns the episode under the season from the folders, so [place] is called after an assignment change and at the end of the scan.
 */
internal object MappedSeasons {
    private data class Move(
        val episode: Long,
        val season: Long,
        val series: Long,
        val number: Int,
    )

    /** Moves episodes with a manual assignment (and the episode [unmapped] whose assignment was removed) under the right season. */
    fun place(
        c: Connection,
        unmapped: Long? = null,
    ) {
        val moves =
            c.prepareStatement(MISPLACED).use { st ->
                st.setObject(1, unmapped, java.sql.Types.BIGINT)
                st.executeQuery().use { rs ->
                    buildList { while (rs.next()) add(Move(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getInt(4))) }
                }
            }
        for (move in moves) {
            val target = season(c, move.series, move.number)
            // A season without its own folder on disk survives the post-scan cleanup as long as the series has it.
            c.update("UPDATE item SET seen_scan = (SELECT r.seen_scan FROM item r WHERE r.id = ?) WHERE id = ?", move.series, target)
            c.update("UPDATE item SET parent_id = ? WHERE id = ?", target, move.episode)
        }
        for (old in moves.map { it.season }.distinct()) {
            c.update("DELETE FROM item s WHERE s.id = ? AND NOT EXISTS (SELECT 1 FROM item e WHERE e.parent_id = s.id)", old)
        }
    }

    private fun season(
        c: Connection,
        series: Long,
        number: Int,
    ): Long =
        c.prepareStatement(SEASON).use { st ->
            st.setLong(1, series)
            st.setInt(2, number)
            st.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else null }
        } ?: c.prepareStatement(NEW_SEASON).use { st ->
            st.setInt(1, number)
            st.setString(2, if (number == 0) "Specials" else "Season $number")
            st.setLong(3, series)
            st.executeQuery().use { rs ->
                rs.next()
                rs.getLong(1)
            }
        }

    private fun Connection.update(
        sql: String,
        vararg ids: Long,
    ) = prepareStatement(sql).use { st ->
        ids.forEachIndexed { i, id -> st.setLong(i + 1, id) }
        st.executeUpdate()
    }

    private const val MISPLACED =
        "SELECT e.id, s.id, s.parent_id, COALESCE(em.season, e.season_number) FROM item e " +
            "JOIN item s ON s.id = e.parent_id AND s.kind = 'season' LEFT JOIN episode_mapping em ON em.item_id = e.id " +
            "WHERE e.kind = 'episode' AND s.parent_id IS NOT NULL AND (em.item_id IS NOT NULL OR e.id = ?) " +
            "AND s.season_number IS DISTINCT FROM COALESCE(em.season, e.season_number) " +
            "AND COALESCE(em.season, e.season_number) IS NOT NULL ORDER BY e.id"

    /** A season the last scan saw (it has a folder or files on disk) wins. */
    private const val SEASON =
        "SELECT s.id FROM item s JOIN item r ON r.id = s.parent_id WHERE s.parent_id = ? AND s.kind = 'season' AND s.season_number = ? " +
            "ORDER BY s.seen_scan = r.seen_scan DESC, s.id LIMIT 1"

    /** The path as for a season without its own folder in the scan. */
    private const val NEW_SEASON =
        "INSERT INTO item (library_id, parent_id, kind, path, title, sort_title, season_number, seen_scan) " +
            "SELECT r.library_id, r.id, 'season', r.path || '#S' || n.number, n.title, n.title, n.number, r.seen_scan " +
            "FROM item r, (SELECT ?::integer AS number, ?::text AS title) n WHERE r.id = ? " +
            "ON CONFLICT (library_id, kind, path) DO UPDATE SET parent_id = EXCLUDED.parent_id, " +
            "season_number = EXCLUDED.season_number, title = EXCLUDED.title, sort_title = EXCLUDED.sort_title RETURNING id"
}

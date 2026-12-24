/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.sql.Connection
import java.sql.PreparedStatement

/**
 * User data and manual assignments when a title moves: the scan deletes the old item and creates another one at the new
 * place. [detach] sets the data aside before deletion, [reattach] returns it after every scan to the item with the same file or
 * external ID. So it does not matter whether the original or the new library is scanned first.
 */
internal object MovedItems {
    /** Sets aside the data of items about to be deleted; [doomed] = a condition on `item i`, [bind] fills in its parameters. */
    fun detach(
        c: Connection,
        doomed: String,
        bind: (PreparedStatement) -> Unit,
    ) {
        val count =
            c.prepareStatement(detachSql(doomed)).use { st ->
                bind(st)
                st.executeUpdate()
            }
        if (count == 0) return
        c.createStatement().use { st ->
            st.execute(
                "INSERT INTO detached_item_data SELECT u.item_id, u.user_id, u.profile_id, u.position_ms, u.duration_ms, u.played, " +
                    "u.play_count, u.last_played_at FROM user_item_data u JOIN detached_item d USING (item_id)",
            )
            st.execute(
                "INSERT INTO detached_favorite SELECT f.item_id, f.user_id, f.profile_id, f.created_at " +
                    "FROM favorite f JOIN detached_item d USING (item_id)",
            )
            st.execute(
                "INSERT INTO detached_episode_mapping SELECT m.item_id, m.season, m.episode, m.episode_end " +
                    "FROM episode_mapping m JOIN detached_item d USING (item_id)",
            )
            st.execute(
                "INSERT INTO detached_identification SELECT m.item_id, m.provider, m.provider_id " +
                    "FROM item_provider_metadata m JOIN detached_item d USING (item_id) WHERE m.manual AND m.provider_id IS NOT NULL",
            )
            st.execute("UPDATE playback_history h SET detached_item_id = h.item_id FROM detached_item d WHERE d.item_id = h.item_id")
        }
    }

    /** Returns the set-aside data to items found elsewhere; what the new item already has stays. Returns the item count. */
    fun reattach(c: Connection): Int {
        c.createStatement().use { it.execute("DELETE FROM detached_item WHERE detached_at < now() - interval '$KEEP_DAYS days'") }
        val moved =
            c.prepareStatement(MATCH).use { st ->
                st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getLong(1) to rs.getLong(2)) } }
            }
        if (moved.isEmpty()) return 0
        val old = c.createArrayOf("bigint", moved.map { it.first }.toTypedArray())
        val new = c.createArrayOf("bigint", moved.map { it.second }.toTypedArray())
        for (sql in REATTACH) {
            c.prepareStatement("WITH m AS (SELECT * FROM unnest(?::bigint[], ?::bigint[]) AS m(old_id, new_id)) $sql").use { st ->
                st.setArray(1, old)
                st.setArray(2, new)
                st.executeUpdate()
            }
        }
        return moved.size
    }

    private const val KEEP_DAYS = 90

    /** The file fingerprint: neither a rename nor a move changes it. */
    private const val SIGNATURE = "f.size_bytes || ':' || extract(epoch FROM f.modified_at)"

    /** Only IDs of a single title: a collection (`tmdbset`) or a network profile is shared by several movies. */
    private const val TITLE_IDS = "('tmdb', 'imdb', 'tvdb', 'wikidata', 'isbn', 'google', 'amazon')"

    private fun detachSql(doomed: String) =
        """
        INSERT INTO detached_item (item_id, kind, container, season, episode, files, ids)
        SELECT * FROM (
            SELECT i.id, i.kind, NOT EXISTS (SELECT 1 FROM media_file f WHERE f.item_id = i.id), i.season_number, i.episode_number,
                   ARRAY(WITH RECURSIVE t AS (SELECT i.id UNION ALL SELECT n.id FROM item n JOIN t ON n.parent_id = t.id)
                         SELECT $SIGNATURE FROM media_file f JOIN t ON t.id = f.item_id) AS files,
                   ARRAY(SELECT x.provider || '|' || x.value FROM external_id x WHERE x.provider IN $TITLE_IDS AND x.item_id = CASE i.kind
                         WHEN 'season' THEN i.parent_id
                         WHEN 'episode' THEN COALESCE((SELECT s.parent_id FROM item s WHERE s.id = i.parent_id), i.parent_id)
                         ELSE i.id END) AS ids
            FROM item i
            WHERE $doomed AND (EXISTS (SELECT 1 FROM user_item_data u WHERE u.item_id = i.id)
                OR EXISTS (SELECT 1 FROM favorite u WHERE u.item_id = i.id)
                OR EXISTS (SELECT 1 FROM playback_history u WHERE u.item_id = i.id)
                OR EXISTS (SELECT 1 FROM episode_mapping u WHERE u.item_id = i.id)
                OR EXISTS (SELECT 1 FROM item_provider_metadata u WHERE u.item_id = i.id AND u.manual))
        ) d WHERE cardinality(d.files) + cardinality(d.ids) > 0
        ON CONFLICT (item_id) DO NOTHING
        """.trimIndent()

    /**
     * The same file (a single item; for a series and season the one with most matching episodes),
     * otherwise the same external ID and episode number.
     */
    private val MATCH =
        """
        SELECT * FROM (
            SELECT d.item_id, COALESCE(
                CASE WHEN NOT d.container THEN
                    (SELECT CASE WHEN count(DISTINCT f.item_id) = 1 THEN min(f.item_id) END
                     FROM media_file f WHERE $SIGNATURE = ANY (d.files))
                ELSE
                    (SELECT a.id FROM media_file f JOIN item e ON e.id = f.item_id
                     LEFT JOIN item p ON p.id = e.parent_id LEFT JOIN item r ON r.id = p.parent_id
                     CROSS JOIN LATERAL (VALUES (p.id, p.kind), (r.id, r.kind)) AS a(id, kind)
                     WHERE $SIGNATURE = ANY (d.files) AND a.kind = d.kind GROUP BY a.id ORDER BY count(*) DESC, a.id LIMIT 1)
                END,
                (SELECT CASE WHEN count(DISTINCT i.id) = 1 THEN min(i.id) END
                 FROM external_id x JOIN item o ON o.id = x.item_id
                 JOIN item i ON i.kind = d.kind AND CASE d.kind
                     WHEN 'season' THEN i.parent_id = o.id AND i.season_number = d.season
                     WHEN 'episode' THEN i.season_number = d.season AND i.episode_number = d.episode
                         AND (i.parent_id = o.id OR i.parent_id IN (SELECT s.id FROM item s WHERE s.parent_id = o.id))
                     ELSE i.id = o.id END
                 WHERE x.provider || '|' || x.value = ANY (d.ids)
                     AND o.kind = CASE WHEN d.kind IN ('season', 'episode') THEN 'series' ELSE d.kind END)
            ) AS new_id
            FROM detached_item d
        ) m WHERE new_id IS NOT NULL
        """.trimIndent()

    private val REATTACH =
        listOf(
            "INSERT INTO user_item_data (user_id, profile_id, item_id, position_ms, duration_ms, played, play_count, last_played_at) " +
                "SELECT d.user_id, d.profile_id, m.new_id, d.position_ms, d.duration_ms, d.played, d.play_count, d.last_played_at " +
                "FROM detached_item_data d JOIN m ON m.old_id = d.item_id ORDER BY d.last_played_at DESC ON CONFLICT DO NOTHING",
            "INSERT INTO favorite (user_id, profile_id, item_id, created_at) SELECT d.user_id, d.profile_id, m.new_id, d.created_at " +
                "FROM detached_favorite d JOIN m ON m.old_id = d.item_id ON CONFLICT DO NOTHING",
            "INSERT INTO episode_mapping (item_id, season, episode, episode_end) SELECT m.new_id, d.season, d.episode, d.episode_end " +
                "FROM detached_episode_mapping d JOIN m ON m.old_id = d.item_id ON CONFLICT DO NOTHING",
            "INSERT INTO item_provider_metadata AS p (item_id, provider, provider_id, language, manual, stale) " +
                "SELECT DISTINCT ON (m.new_id) m.new_id, d.provider, d.provider_id, '', TRUE, TRUE " +
                "FROM detached_identification d JOIN m ON m.old_id = d.item_id ORDER BY m.new_id, d.item_id DESC " +
                "ON CONFLICT (item_id) DO UPDATE SET provider = EXCLUDED.provider, provider_id = EXCLUDED.provider_id, " +
                "manual = TRUE, stale = TRUE WHERE NOT p.manual",
            "UPDATE playback_history h SET item_id = m.new_id FROM m WHERE h.detached_item_id = m.old_id",
            "DELETE FROM detached_item d USING m WHERE d.item_id = m.old_id",
        )
}

/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.time.Instant

/**
 * Saved recordings past their age limit at [now]: [defaultMaxAgeDays] after finishing, [defaultWatchedAgeDays] after
 * the owner (any of their profiles) watched them. A rule's own value replaces the default; 0 turns the limit off.
 */
fun RecordingStore.expired(
    now: Instant,
    defaultMaxAgeDays: Int,
    defaultWatchedAgeDays: Int,
): List<Recording> =
    query(
        "LEFT JOIN live_recording_rule ru ON ru.id = r.rule_id " +
            "WHERE r.status IN ('done', 'incomplete') AND r.finished_at IS NOT NULL AND (" +
            "(COALESCE(ru.max_age_days, ?) > 0 " +
            "AND r.finished_at < ?::timestamptz - make_interval(days => COALESCE(ru.max_age_days, ?))) " +
            "OR (COALESCE(ru.watched_age_days, ?) > 0 AND m.item_id IS NOT NULL AND EXISTS (SELECT 1 FROM user_item_data d " +
            "WHERE d.item_id = m.item_id AND d.user_id = r.user_id AND d.played " +
            "AND d.last_played_at < ?::timestamptz - make_interval(days => COALESCE(ru.watched_age_days, ?))))) ORDER BY r.id",
        defaultMaxAgeDays,
        now,
        defaultMaxAgeDays,
        defaultWatchedAgeDays,
        now,
        defaultWatchedAgeDays,
    )

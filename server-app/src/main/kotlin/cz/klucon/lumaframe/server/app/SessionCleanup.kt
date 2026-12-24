/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.app

import cz.klucon.lumaframe.server.storage.AccountStore
import cz.klucon.lumaframe.server.storage.EventText
import cz.klucon.lumaframe.server.storage.HistoryCleanup
import cz.klucon.lumaframe.server.storage.TaskSchedule
import cz.klucon.lumaframe.server.storage.TaskScheduler
import java.time.Duration
import java.time.LocalTime

private const val TASK = "sessions"
private const val CLEANUP_HOUR = 5
private const val IDLE_DAYS = 7

/** Session cleanup: signs out every device unused for the configured number of days; also cleans up old task history. */
internal fun registerSessionCleanup(
    tasks: TaskScheduler,
    accounts: AccountStore,
    history: HistoryCleanup,
) = tasks.register(TASK, TaskSchedule.Daily(LocalTime.of(CLEANUP_HOUR, 0)), days = IDLE_DAYS) {
    val days = tasks.list().firstOrNull { it.key == TASK }?.days ?: IDLE_DAYS
    val count = accounts.purgeExpired(Duration.ofDays(ATTEMPT_RETENTION_DAYS), days)
    history.purge()
    EventText.of("task.sessions", "signed out: {count}", "count" to count)
}

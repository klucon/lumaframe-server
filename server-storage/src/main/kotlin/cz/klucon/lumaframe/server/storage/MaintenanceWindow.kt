/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeParseException

/**
 * The maintenance window: demanding scheduled tasks (scans, analysis, source checks) start only between [start]
 * and [end] in the server's time zone; a window over midnight (22:00–06:00) is allowed.
 */
data class MaintenanceWindow(
    val start: LocalTime,
    val end: LocalTime,
) {
    init {
        require(start != end) { "The window must not be empty" }
    }

    operator fun contains(time: LocalTime): Boolean = if (start < end) time >= start && time < end else time >= start || time < end

    companion object {
        /** "HH:MM" → time; null = invalid. */
        fun time(text: String?): LocalTime? =
            text?.takeIf { it.matches(Regex("""\d{2}:\d{2}""")) }?.let {
                try {
                    LocalTime.parse(it)
                } catch (_: DateTimeParseException) {
                    null
                }
            }
    }
}

/** The stored maintenance window and whether downloads for the road (offline conversions) wait for it too. */
class MaintenanceSettings(
    private val store: SetupStore,
    private val zone: ZoneId = ZoneId.systemDefault(),
) {
    /** The window; null = no window, demanding tasks run per their schedule. */
    fun window(): MaintenanceWindow? {
        val start = MaintenanceWindow.time(store.setting(START))
        val end = MaintenanceWindow.time(store.setting(END))
        return if (start != null && end != null && start != end) MaintenanceWindow(start, end) else null
    }

    /** Offline conversions wait for the window. */
    fun offline(): Boolean = store.setting(OFFLINE) == "true"

    /** An offline conversion may start now. */
    fun offlineAllowed(): Boolean = !offline() || window()?.let { ZonedDateTime.now(zone).toLocalTime() in it } ?: true

    /** Stores the window (null = remove it) and the offline option. */
    fun write(
        window: MaintenanceWindow?,
        offline: Boolean,
    ) {
        store.setSetting(START, window?.start?.toString().orEmpty())
        store.setSetting(END, window?.end?.toString().orEmpty())
        store.setSetting(OFFLINE, offline.toString())
    }

    private companion object {
        const val START = "maintenance.start"
        const val END = "maintenance.end"
        const val OFFLINE = "maintenance.offline"
    }
}

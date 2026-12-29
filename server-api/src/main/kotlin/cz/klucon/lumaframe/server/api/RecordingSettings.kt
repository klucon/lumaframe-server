/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.storage.Recording
import cz.klucon.lumaframe.server.storage.SetupStore
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant

/** Recording settings; [folder] null = recording is not set up yet. */
data class RecordingOptions(
    val folder: Path?,
    val before: Duration,
    val after: Duration,
    val minFreeBytes: Long,
    /** Users the administrator allowed to record (administrators always may). */
    val users: Set<Long>,
    /** Default for all recordings: delete this many days after finishing; 0 = never. */
    val maxAgeDays: Int = 0,
    /** Default for all recordings: delete this many days after the owner watched them; 0 = never. */
    val watchedAgeDays: Int = 0,
) {
    fun begin(r: Recording): Instant = r.start.minus(before)

    fun end(r: Recording): Instant = r.stop.plus(after)

    /** At least the set minimum is left on the recordings disk. */
    fun hasSpace(): Boolean = folder != null && runCatching { Files.getFileStore(folder).usableSpace >= minFreeBytes }.getOrDefault(false)
}

class RecordingSettings(
    private val store: SetupStore,
) {
    fun read() =
        RecordingOptions(
            folder = store.setting(FOLDER)?.takeIf { it.isNotBlank() }?.let { Path.of(it) },
            before = Duration.ofMinutes(number(BEFORE, DEFAULT_BEFORE)),
            after = Duration.ofMinutes(number(AFTER, DEFAULT_AFTER)),
            minFreeBytes = number(MIN_FREE, DEFAULT_MIN_FREE) * GB,
            users =
                store
                    .setting(USERS)
                    .orEmpty()
                    .split(',')
                    .mapNotNull { it.toLongOrNull() }
                    .toSet(),
            maxAgeDays = number(MAX_AGE, 0L).toInt(),
            watchedAgeDays = number(WATCHED_AGE, 0L).toInt(),
        )

    fun write(request: RecordingSettingsDto) {
        store.setSetting(FOLDER, request.folder.orEmpty())
        store.setSetting(BEFORE, request.beforeMinutes.toString())
        store.setSetting(AFTER, request.afterMinutes.toString())
        store.setSetting(MIN_FREE, request.minFreeGb.toString())
        store.setSetting(USERS, request.users.distinct().joinToString(","))
        store.setSetting(MAX_AGE, request.maxAgeDays.toString())
        store.setSetting(WATCHED_AGE, request.watchedAgeDays.toString())
    }

    private fun number(
        key: String,
        default: Long,
    ) = store.setting(key)?.toLongOrNull() ?: default

    companion object {
        const val GB = 1_000_000_000L
        private const val FOLDER = "recording.folder"
        private const val BEFORE = "recording.beforeMinutes"
        private const val AFTER = "recording.afterMinutes"
        private const val MIN_FREE = "recording.minFreeGb"
        private const val USERS = "recording.users"
        private const val MAX_AGE = "recording.maxAgeDays"
        private const val WATCHED_AGE = "recording.watchedAgeDays"
        private const val DEFAULT_BEFORE = 2L
        private const val DEFAULT_AFTER = 10L
        private const val DEFAULT_MIN_FREE = 20L
    }
}

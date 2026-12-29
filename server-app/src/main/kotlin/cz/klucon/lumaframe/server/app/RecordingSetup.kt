/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.app

import cz.klucon.lumaframe.server.api.LiveTvContext
import cz.klucon.lumaframe.server.api.RecordingPlanner
import cz.klucon.lumaframe.server.api.expire
import cz.klucon.lumaframe.server.storage.EventText
import cz.klucon.lumaframe.server.storage.NotificationKind
import cz.klucon.lumaframe.server.storage.NotificationStore
import cz.klucon.lumaframe.server.storage.RecordingStatus
import cz.klucon.lumaframe.server.storage.TaskSchedule
import cz.klucon.lumaframe.server.storage.TaskScheduler

private const val PLAN_MINUTES = 15L
private const val CLEANUP_MINUTES = 60L

/** Live TV recording: starts the recorder, follows the guide and notifies whoever scheduled the recording. */
internal fun registerRecordings(
    live: LiveTvContext,
    notifications: NotificationStore?,
    tasks: TaskScheduler,
) {
    live.recorder.onFinished = { r ->
        r.userId?.let { user ->
            when (r.status) {
                RecordingStatus.DONE -> notifications?.notifyUser(user, NotificationKind.RECORDED, r.programme.title, r.stationName)
                // The detail starts with a code; the client composes the text.
                RecordingStatus.INCOMPLETE, RecordingStatus.FAILED ->
                    notifications?.notifyUser(user, NotificationKind.RECORDING_FAILED, r.programme.title, r.error ?: r.status.code)
                else -> Unit
            }
        }
    }
    val planner = RecordingPlanner(live)
    tasks.register("recordings", TaskSchedule.Every(PLAN_MINUTES)) {
        EventText.of(
            "task.recordings",
            "scheduled {count} recordings",
            "count" to planner.plan(),
        )
    }
    tasks.register("recording-cleanup", TaskSchedule.Every(CLEANUP_MINUTES)) {
        EventText.of(
            "task.recording-cleanup",
            "deleted {count} recordings past their age limit",
            "count" to live.recorder.expire(),
        )
    }
    live.recorder.start()
}

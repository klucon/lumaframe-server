/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.storage.MaintenanceSettings
import cz.klucon.lumaframe.server.storage.MaintenanceWindow
import cz.klucon.lumaframe.server.storage.TaskRun
import cz.klucon.lumaframe.server.storage.TaskScheduler
import cz.klucon.lumaframe.server.storage.TaskView
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.serialization.Serializable

/** A scheduled task in the admin. */
@Serializable
data class TaskResponse(
    val key: String,
    val enabled: Boolean,
    /** `every:<minutes>`, `daily:HH:MM` or `cron:<5 fields>`. */
    val schedule: String,
    val defaultSchedule: String,
    val running: Boolean,
    val lastStart: String?,
    val lastEnd: String?,
    val lastOk: Boolean?,
    /** The last result in English; clients with a template for [lastCode] show it in the user's language instead. */
    val lastMessage: String?,
    val lastCode: String?,
    val lastParams: Map<String, String>,
    val nextRun: String?,
    val history: List<TaskRunResponse>,
    /** Progress of a running task: done / total (null = not reported). */
    val progressDone: Int?,
    val progressTotal: Int?,
    /** A configurable number of days (sign-in cleanup); null = the task has none. */
    val days: Int?,
    val defaultDays: Int?,
    /** A demanding task that starts only in the maintenance window. */
    val heavy: Boolean = false,
    /** Due, but waiting for the maintenance window. */
    val waiting: Boolean = false,
)

/** The maintenance window for demanding tasks; start and end null = no window. */
@Serializable
data class MaintenanceWindowDto(
    /** HH:MM in the server's time zone. */
    val start: String? = null,
    val end: String? = null,
    /** Downloads for the road (offline conversions) wait for the window too. */
    val offline: Boolean = false,
)

@Serializable
data class TaskRunResponse(
    val start: String,
    val end: String,
    val ok: Boolean,
    val message: String?,
    val code: String?,
    val params: Map<String, String>,
)

@Serializable
data class TaskRequest(
    val enabled: Boolean,
    val schedule: String,
    val days: Int? = null,
)

private fun TaskRun.toResponse() = TaskRunResponse(start.toString(), end.toString(), ok, text?.message, text?.code, text?.params.orEmpty())

private fun TaskView.toResponse() =
    TaskResponse(
        key,
        enabled,
        schedule,
        defaultSchedule,
        running,
        lastStart?.toString(),
        lastEnd?.toString(),
        lastOk,
        lastText?.message,
        lastText?.code,
        lastText?.params.orEmpty(),
        nextRun?.toString(),
        history.map { it.toResponse() },
        progressDone,
        progressTotal,
        days,
        defaultDays,
        heavy,
        waiting,
    )

/** Admin → Scheduled tasks: list, schedule change, enabling and Run now. */
internal fun Route.taskRoutes(
    tasks: TaskScheduler,
    auth: AuthService,
) {
    get("/api/v1/admin/tasks") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        call.respond(tasks.list().map { it.toResponse() })
    }
    put("/api/v1/admin/tasks/{key}") {
        auth.requireAdmin(call) ?: return@put
        val key = call.parameters["key"].orEmpty()
        val body = call.receiveOrNull<TaskRequest>() ?: return@put
        if (!tasks.update(key, body.enabled, body.schedule, body.days)) {
            return@put call.respondProblem(HttpStatusCode.BadRequest, "invalid-schedule", "Invalid task schedule", "schedule")
        }
        call.respond(HttpStatusCode.NoContent)
    }
    tasks.maintenance?.let { maintenanceRoutes(it, auth) }
    post("/api/v1/admin/tasks/{key}/run") {
        auth.requireAdmin(call) ?: return@post
        if (!tasks.runNow(call.parameters["key"].orEmpty())) {
            return@post call.respondProblem(HttpStatusCode.Conflict, "task-busy", "The task does not exist or is running", "task")
        }
        call.respond(HttpStatusCode.Accepted)
    }
}

/** Admin → Scheduled tasks → Maintenance window. */
private fun Route.maintenanceRoutes(
    maintenance: MaintenanceSettings,
    auth: AuthService,
) {
    get("/api/v1/admin/maintenance-window") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        val window = maintenance.window()
        call.respond(MaintenanceWindowDto(window?.start?.toString(), window?.end?.toString(), maintenance.offline()))
    }
    put("/api/v1/admin/maintenance-window") {
        auth.requireAdmin(call) ?: return@put
        val body = call.receiveOrNull<MaintenanceWindowDto>() ?: return@put
        val none = body.start.isNullOrBlank() && body.end.isNullOrBlank()
        val window = if (none) null else body.window()
        if (!none && window == null) {
            return@put call.respondProblem(HttpStatusCode.BadRequest, "invalid-request", "Invalid maintenance window", "maintenance-window")
        }
        maintenance.write(window, body.offline)
        call.respond(HttpStatusCode.NoContent)
    }
}

/** A valid window from the request; null = invalid times or an empty window. */
private fun MaintenanceWindowDto.window(): MaintenanceWindow? {
    val from = MaintenanceWindow.time(start)
    val to = MaintenanceWindow.time(end)
    return if (from != null && to != null && from != to) MaintenanceWindow(from, to) else null
}

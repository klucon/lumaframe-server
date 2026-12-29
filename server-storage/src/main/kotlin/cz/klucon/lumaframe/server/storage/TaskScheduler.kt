/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Progress of a running task: [done] of [total] done (sources, add-ons, libraries). */
fun interface TaskProgress {
    fun report(
        done: Int,
        total: Int,
    )
}

/** A task overview for the admin. */
data class TaskView(
    val key: String,
    val enabled: Boolean,
    val schedule: String,
    val defaultSchedule: String,
    val running: Boolean,
    val lastStart: Instant?,
    val lastEnd: Instant?,
    val lastOk: Boolean?,
    val lastText: EventText?,
    val nextRun: Instant?,
    val history: List<TaskRun>,
    /** Progress of a running task (null = the task does not report progress or is not running). */
    val progressDone: Int? = null,
    val progressTotal: Int? = null,
    /** The set and default number of days; null = the task has none. */
    val days: Int? = null,
    val defaultDays: Int? = null,
    /** A demanding task that starts only in the maintenance window. */
    val heavy: Boolean = false,
    /** The task is due but waits for the maintenance window. */
    val waiting: Boolean = false,
)

/**
 * The task scheduler inside the server: the application registers tasks with a default schedule, the administrator changes it in the admin.
 * A missed run (the server was off) is caught up after start; a task never runs twice concurrently.
 * A task that has never run first runs per its schedule (not right after deployment).
 */
class TaskScheduler(
    private val store: TaskStore,
    private val zone: ZoneId = ZoneId.systemDefault(),
    private val now: () -> Instant = Instant::now,
    // Threads on demand: each task runs at most once, so there are at most as many threads as tasks. A long
    // download (up to 12 h) does not hold up quick tasks, as happened with a fixed pool of two threads.
    private val workers: ExecutorService =
        Executors.newCachedThreadPool { r -> Thread(r, "lumaframe-task").apply { isDaemon = true } },
    /** The maintenance window for demanding tasks; null = none. */
    val maintenance: MaintenanceSettings? = null,
) {
    /** The end of a task run: (key, success, result or error); notifies the administrators. */
    @Volatile var onFinished: (String, Boolean, String?) -> Unit = { _, _, _ -> }

    private class Task(
        val default: TaskSchedule,
        val defaultDays: Int?,
        val heavy: Boolean,
        val action: (TaskProgress) -> EventText?,
    )

    private val tasks = linkedMapOf<String, Task>()
    private val running = ConcurrentHashMap.newKeySet<String>()
    private val progress = ConcurrentHashMap<String, Pair<Int, Int>>()
    private val firstSeen = ConcurrentHashMap<String, Instant>()
    private val timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "lumaframe-scheduler").apply { isDaemon = true } }

    /**
     * Registers a task; [action] returns a short result for the history (e.g. "120 programmes"). [days] = default number of days,
     * [heavy] = a demanding task that waits for the maintenance window (Run now starts it at any time).
     */
    fun register(
        key: String,
        default: TaskSchedule,
        days: Int? = null,
        heavy: Boolean = false,
        action: (TaskProgress) -> EventText?,
    ) {
        tasks[key] = Task(default, days, heavy, action)
        store.ensure(key, default.text, days)
        firstSeen.putIfAbsent(key, now())
    }

    fun start() {
        // An exception in one tick (for example an invalid schedule) must not stop the scheduler for good.
        timer.scheduleWithFixedDelay({ runCatching { tick() } }, START_DELAY_SECONDS, TICK_SECONDS, TimeUnit.SECONDS)
    }

    fun stop() {
        timer.shutdownNow()
        workers.shutdownNow()
    }

    /** Starts the tasks that are due. */
    fun tick() {
        val states = runCatching { store.all() }.getOrDefault(emptyList()).associateBy { it.key }
        val at = now()
        val closed = closed(at)
        tasks.forEach { (key, task) ->
            val state = states[key]
            val due = state?.takeIf { it.enabled }?.let { !nextRun(key, task, it).isAfter(at) } ?: false
            // A demanding task outside the window stays due and starts when the window opens.
            if (due && !(task.heavy && closed)) launch(key, task)
        }
    }

    /** Starts a task right away (Run now); false = it does not exist or is already running. */
    fun runNow(key: String): Boolean = tasks[key]?.let { launch(key, it) } ?: false

    /** Changes enabling, schedule and number of days ([days] null = unchanged); false = an unknown task or invalid values. */
    fun update(
        key: String,
        enabled: Boolean,
        schedule: String,
        days: Int? = null,
    ): Boolean {
        val task = tasks[key]
        val parsed = TaskSchedule.parse(schedule)
        val daysOk = days == null || (task?.defaultDays != null && days in 1..MAX_DAYS)
        return task != null && parsed != null && daysOk && store.update(key, enabled, parsed.text, days)
    }

    fun list(): List<TaskView> {
        val states = store.all().associateBy { it.key }
        val at = now()
        val closed = closed(at)
        return tasks.mapNotNull { (key, task) ->
            states[key]?.let { s ->
                val next = if (s.enabled) nextRun(key, task, s) else null
                TaskView(
                    key,
                    s.enabled,
                    s.schedule,
                    task.default.text,
                    key in running,
                    s.lastStart,
                    s.lastEnd,
                    s.lastOk,
                    s.lastText,
                    next,
                    store.runs(key),
                    progress[key]?.first,
                    progress[key]?.second,
                    s.days,
                    task.defaultDays,
                    task.heavy,
                    task.heavy && closed && key !in running && next?.isAfter(at) == false,
                )
            }
        }
    }

    /** The maintenance window is set and closed at [at]. */
    private fun closed(at: Instant): Boolean =
        runCatching { maintenance?.window() }.getOrNull()?.let { ZonedDateTime.ofInstant(at, zone).toLocalTime() !in it } ?: false

    private fun nextRun(
        key: String,
        task: Task,
        state: TaskState,
    ): Instant {
        val schedule = TaskSchedule.parse(state.schedule) ?: task.default
        val from = state.lastStart ?: firstSeen[key] ?: now()
        return schedule.next(ZonedDateTime.ofInstant(from, zone)).toInstant()
    }

    private fun launch(
        key: String,
        task: Task,
    ): Boolean {
        if (!running.add(key)) return false
        val start = now()
        runCatching { store.started(key, start) }
        workers.execute {
            val result = runCatching { task.action { done, total -> progress[key] = done to total } }
            val text =
                result.fold({ it }, { EventText.plain(it.message ?: it.javaClass.simpleName) })?.let {
                    it.copy(message = it.message.take(MAX_MESSAGE))
                }
            runCatching { store.finished(key, TaskRun(start, now(), result.isSuccess, text)) }
            runCatching { onFinished(key, result.isSuccess, text?.message) }
            progress.remove(key)
            running.remove(key)
        }
        return true
    }

    companion object {
        private const val START_DELAY_SECONDS = 60L
        private const val TICK_SECONDS = 30L
        private const val MAX_MESSAGE = 500
        private const val MAX_DAYS = 365
    }
}

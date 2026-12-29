/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.time.Duration
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Task scheduler: schedules, catching up a missed run, no concurrency, history. */
class TaskSchedulerTest {
    private val zone = ZoneId.of("Europe/Prague")
    private lateinit var db: Database

    /** Runs tasks right away in the calling thread (deterministic test). */
    private class Inline : AbstractExecutorService() {
        override fun execute(command: Runnable) = command.run()

        override fun shutdown() = Unit

        override fun shutdownNow() = emptyList<Runnable>()

        override fun isShutdown() = false

        override fun isTerminated() = false

        override fun awaitTermination(
            timeout: Long,
            unit: TimeUnit,
        ) = true
    }

    @BeforeTest
    fun setUp() {
        db = TestDatabase.fresh()
    }

    @AfterTest
    fun tearDown() {
        if (::db.isInitialized) db.close()
    }

    private fun at(text: String) = ZonedDateTime.of(java.time.LocalDateTime.parse(text), zone)

    @Test
    fun schedules() {
        assertEquals(TaskSchedule.Every(90), TaskSchedule.parse("every:90"))
        assertEquals(TaskSchedule.Daily(LocalTime.of(3, 0)), TaskSchedule.parse("daily:3:00"))
        assertEquals("daily:03:00", TaskSchedule.parse("daily:03:00")?.text)
        assertNull(TaskSchedule.parse("every:0"))
        assertNull(TaskSchedule.parse("daily:25:00"))
        assertNull(TaskSchedule.parse("cron:* * *"))
        assertNull(TaskSchedule.parse("cron:61 * * * *"))
        assertNull(TaskSchedule.parse("hourly"))
        assertEquals(at("2026-11-29T03:00"), TaskSchedule.Daily(LocalTime.of(3, 0)).next(at("2026-11-28T10:00")))
        assertEquals(at("2026-11-30T03:00"), TaskSchedule.Daily(LocalTime.of(3, 0)).next(at("2026-11-29T03:00")))
        val cron = TaskSchedule.parse("cron:*/15 2-4 * * 1-5")!!
        // Friday 27 Nov 2026 4:50 → the next working day (Monday 30 Nov) at 2:00
        assertEquals(at("2026-11-30T02:00"), cron.next(at("2026-11-27T04:50")))
        assertEquals(at("2026-11-27T04:15"), cron.next(at("2026-11-27T04:05")))
        assertEquals(at("2026-12-06T00:00"), TaskSchedule.parse("cron:0 0 * * 0")!!.next(at("2026-11-29T12:00")), "Sunday = 0")
    }

    @Test
    fun catchUpWithoutConcurrencyAndHistory() {
        var clock = Instant.parse("2026-11-29T10:00:00Z")
        val store = TaskStore(db.dataSource)
        val scheduler = TaskScheduler(store, zone, { clock }, Inline())
        var runs = 0
        scheduler.register("guide", TaskSchedule.Every(60)) {
            runs++
            EventText.of("test.ok", "ok {runs}", "runs" to runs)
        }
        scheduler.register("broken", TaskSchedule.Every(60)) { error("broken") }
        scheduler.tick()
        assertEquals(0, runs, "a new task does not run right after deployment, but per its schedule")
        clock = clock.plus(Duration.ofMinutes(61))
        scheduler.tick()
        assertEquals(1, runs)
        scheduler.tick()
        assertEquals(1, runs, "the next run only in an hour")
        // server restart after 3 h: the missed run is caught up once
        clock = clock.plus(Duration.ofHours(3))
        val restarted = TaskScheduler(store, zone, { clock }, Inline())
        restarted.register("guide", TaskSchedule.Every(60)) {
            runs++
            EventText.of("test.ok", "ok {runs}", "runs" to runs)
        }
        restarted.tick()
        assertEquals(2, runs)
        val view = restarted.list().first { it.key == "guide" }
        assertEquals(EventText("test.ok", mapOf("runs" to "2"), "ok 2"), view.lastText)
        assertEquals(EventText("test.ok", mapOf("runs" to "2"), "ok 2"), view.history.first().text)
        assertEquals(2, view.history.size)
        assertEquals(clock.plus(Duration.ofHours(1)), view.nextRun)
        assertFalse(restarted.update("guide", true, "every:abc"))
        assertTrue(restarted.update("guide", false, "daily:04:30"))
        clock = clock.plus(Duration.ofDays(2))
        restarted.tick()
        assertEquals(2, runs, "a disabled task does not run")
        assertNull(restarted.list().first { it.key == "guide" }.nextRun)
        assertTrue(restarted.runNow("guide"), "Run now even for a disabled one")
        assertEquals(3, runs)
        assertFalse(restarted.runNow("neexistuje"))
        assertTrue(scheduler.runNow("broken"))
        val broken = scheduler.list().first { it.key == "broken" }
        assertEquals(false, broken.lastOk)
        assertEquals(EventText.plain("broken"), broken.lastText)
    }

    @Test
    fun maintenanceWindow() {
        var clock = Instant.parse("2026-11-29T10:00:00Z")
        val maintenance = MaintenanceSettings(SetupStore(db.dataSource), zone)
        maintenance.write(MaintenanceWindow(LocalTime.of(22, 0), LocalTime.of(6, 0)), offline = false)
        val scheduler = TaskScheduler(TaskStore(db.dataSource), zone, { clock }, Inline(), maintenance)
        var scans = 0
        var light = 0
        scheduler.register("scan", TaskSchedule.Every(60), heavy = true) {
            scans++
            null
        }
        scheduler.register("light", TaskSchedule.Every(60)) {
            light++
            null
        }
        clock = clock.plus(Duration.ofHours(2))
        scheduler.tick()
        assertEquals(0 to 1, scans to light, "outside the window only light tasks run")
        assertTrue(scheduler.list().first { it.key == "scan" }.let { it.heavy && it.waiting })
        assertTrue(scheduler.runNow("scan"), "Run now ignores the window")
        assertEquals(1, scans)

        clock = clock.plus(Duration.ofHours(2))
        scheduler.tick()
        assertEquals(1, scans, "still outside the window")
        clock =
            Instant
                .parse("2026-11-29T23:30:00Z")
                .atZone(java.time.ZoneOffset.UTC)
                .withZoneSameLocal(zone)
                .toInstant()
        scheduler.tick()
        assertEquals(2, scans, "the waiting task starts when the window opens")
        assertFalse(scheduler.list().first { it.key == "scan" }.waiting)

        maintenance.write(null, offline = false)
        assertNull(maintenance.window())
    }

    @Test
    fun windowOverMidnight() {
        val w = MaintenanceWindow(LocalTime.of(22, 0), LocalTime.of(6, 0))
        assertTrue(LocalTime.of(23, 0) in w && LocalTime.of(5, 59) in w)
        assertFalse(LocalTime.of(6, 0) in w || LocalTime.of(12, 0) in w)
        val day = MaintenanceWindow(LocalTime.of(1, 0), LocalTime.of(5, 0))
        assertTrue(LocalTime.of(1, 0) in day)
        assertFalse(LocalTime.of(5, 0) in day)
        assertNull(MaintenanceWindow.time("25:00"))
        assertNull(MaintenanceWindow.time("1:00"))
    }

    @Test
    fun dayCount() {
        val scheduler = TaskScheduler(TaskStore(db.dataSource), zone, { Instant.parse("2026-11-29T10:00:00Z") }, Inline())
        scheduler.register("sessions", TaskSchedule.Daily(LocalTime.of(5, 0)), days = 7) { null }
        scheduler.register("guide", TaskSchedule.Every(60)) { null }

        fun days(key: String) = scheduler.list().first { it.key == key }.days
        assertEquals(7, days("sessions"))
        assertNull(days("guide"))
        assertTrue(scheduler.update("sessions", true, "daily:05:00", 30))
        assertEquals(30, days("sessions"))
        assertTrue(scheduler.update("sessions", true, "daily:06:00"))
        assertEquals(30, days("sessions"), "without a number of days unchanged")
        assertFalse(scheduler.update("sessions", true, "daily:05:00", 0))
        assertFalse(scheduler.update("guide", true, "every:60", 5), "the task has no number of days")
        scheduler.register("sessions", TaskSchedule.Daily(LocalTime.of(5, 0)), days = 7) { null }
        assertEquals(30, days("sessions"), "settings survive a restart")
    }

    @Test
    fun signInCleanup() {
        val accounts = AccountStore(db.dataSource)
        val user = accounts.createUser("jana", "Jana", "x", cz.klucon.lumaframe.server.domain.Role.USER)
        val expires = Instant.now().plus(Duration.ofDays(400))
        listOf("dnes" to 0, "osm" to 8, "dvacet" to 20).forEach { (token, age) ->
            accounts.createSession(token, user.id, "csrf", expires, null, null)
            db.dataSource.connection.use { c ->
                c.createStatement().use {
                    it.executeUpdate("UPDATE user_session SET last_seen_at = now() - interval '$age days' WHERE token_hash = '$token'")
                }
            }
        }
        assertEquals(0, accounts.purgeExpired(Duration.ofDays(30)), "without a number of days only expired ones")
        assertEquals(1, accounts.purgeExpired(Duration.ofDays(30), 14))
        assertEquals(1, accounts.purgeExpired(Duration.ofDays(30), 7))
        assertEquals(0, accounts.purgeExpired(Duration.ofDays(30), 7))
        assertEquals(user.id, accounts.findSession("dnes", expires)?.user?.id)
    }

    @Test
    fun runningTaskProgress() {
        val scheduler = TaskScheduler(TaskStore(db.dataSource), zone, { Instant.parse("2026-11-29T10:00:00Z") }, Inline())
        var seen: Pair<Int?, Int?>? = null
        lateinit var self: TaskScheduler
        scheduler.register("check", TaskSchedule.Every(60)) { p ->
            p.report(2, 5)
            seen = self.list().first().let { it.progressDone to it.progressTotal }
            EventText.plain("done")
        }
        self = scheduler
        assertTrue(scheduler.runNow("check"))
        assertEquals(2 to 5, seen, "progress is visible during the run")
        assertNull(scheduler.list().first().progressTotal, "progress disappears after the end")
    }
}

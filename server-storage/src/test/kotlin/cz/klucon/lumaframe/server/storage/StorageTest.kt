/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Integration tests against a real PostgreSQL (LUMAFRAME_TEST_DATABASE_URL). Each test starts with an empty schema. */
class StorageTest {
    private lateinit var db: Database
    private lateinit var queue: JobQueue

    @BeforeTest
    fun setUp() {
        db = TestDatabase.fresh()
        queue = JobQueue(db.dataSource)
    }

    @AfterTest
    fun tearDown() {
        if (::db.isInitialized) db.close()
    }

    @Test
    fun migrationIsRepeatable() {
        assertEquals(0, db.migrate())
        assertTrue(db.isHealthy())
    }

    @Test
    fun rejectsSchemaNewerThanServer() {
        db.dataSource.connection.use {
            it.createStatement().execute(
                "INSERT INTO flyway_schema_history (installed_rank, version, description, type, script, checksum, installed_by, " +
                    "execution_time, success) VALUES (99, '999', 'from the future', 'SQL', 'V999__x.sql', 0, 'test', 0, true)",
            )
        }
        assertFailsWith<SchemaNewerThanServerException> { db.migrate() }
    }

    @Test
    fun taskGoesThroughQueueToEnd() {
        val id = queue.enqueue("scan", """{"library": 1}""")
        val job = assertNotNull(queue.claim("w1"))
        assertEquals(id, job.id)
        assertEquals("scan", job.type)
        assertEquals(1, job.attempts)
        assertNull(queue.claim("w2"), "another worker must not take a job in progress")
        queue.complete(id)
        assertEquals(JobState.DONE, queue.state(id))
    }

    @Test
    fun higherPriorityGoesFirst() {
        queue.enqueue("nizka", priority = 0)
        val vysoka = queue.enqueue("vysoka", priority = 10)
        assertEquals(vysoka, queue.claim("w")?.id)
    }

    @Test
    fun futureTaskIsNotTakenYet() {
        queue.enqueue("pozdeji", runAt = Instant.now().plusSeconds(3600))
        assertNull(queue.claim("w"))
    }

    @Test
    fun failureRetriesUntilAttemptsExhausted() {
        val id = queue.enqueue("vadna", maxAttempts = 2)
        queue.claim("w")
        queue.fail(id, "chyba 1", retryAfter = Duration.ZERO)
        assertEquals(JobState.QUEUED, queue.state(id))
        queue.claim("w")
        queue.fail(id, "chyba 2", retryAfter = Duration.ZERO)
        assertEquals(JobState.FAILED, queue.state(id))
    }

    @Test
    fun runningTaskSurvivesRestart() {
        val id = queue.enqueue("dlouha")
        queue.claim("w-pred-padem")
        // a new server run: tasks left in the RUNNING state go back to the queue
        assertEquals(1, queue.recoverStale())
        assertEquals(JobState.QUEUED, queue.state(id))
        assertEquals(id, queue.claim("w-po-restartu")?.id)
    }

    @Test
    fun taskCrashingServerEndsAfterAttemptsExhausted() {
        // a stuck task does not go back to the queue forever
        val id = queue.enqueue("pada", maxAttempts = 2)
        repeat(2) {
            queue.claim("w$it")
            queue.recoverStale()
        }
        assertEquals(JobState.FAILED, queue.state(id))
    }

    @Test
    fun historyCleanupDeletesOnlyOldFinishedTasks() {
        // the task history does not grow forever
        val old = queue.enqueue("stara")
        val fresh = queue.enqueue("cerstva")
        val waiting = queue.enqueue("ceka")
        db.dataSource.connection.use { c ->
            c.createStatement().use {
                it.executeUpdate("UPDATE job SET state = 'done', finished_at = now() - interval '40 days' WHERE id = $old")
                it.executeUpdate("UPDATE job SET state = 'done', finished_at = now() WHERE id = $fresh")
            }
        }
        assertEquals(1, HistoryCleanup(db.dataSource).purge())
        assertEquals(null, queue.state(old))
        assertEquals(JobState.DONE, queue.state(fresh))
        assertEquals(JobState.QUEUED, queue.state(waiting))
    }

    @Test
    fun concurrentWorkersDoNotTakeSameTask() {
        val ids = (1..50).map { queue.enqueue("u$it") }.toSet()
        val taken = ConcurrentHashMap.newKeySet<Long>()
        val pool = Executors.newFixedThreadPool(8)
        repeat(8) { w ->
            pool.execute {
                while (true) {
                    val job = queue.claim("w$w") ?: break
                    assertTrue(taken.add(job.id), "job ${job.id} taken twice")
                }
            }
        }
        pool.shutdown()
        assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS))
        assertEquals(ids, taken)
    }
}

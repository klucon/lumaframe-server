/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ServerEventStoreTest {
    @Test
    fun eventsCombineRecordScansAddonErrorsAndSignIns() =
        TestDatabase.fresh().use { db ->
            fun sql(statement: String) = db.dataSource.connection.use { c -> c.createStatement().use { it.execute(statement) } }
            sql("INSERT INTO server_event (at, kind, level, message) VALUES (now() - interval '100 days', 'server', 'info', 'old')")
            val events = ServerEventStore(db.dataSource)
            events.started("1.2.3")
            events.record(
                "addon",
                EventText.of("addon.installed", "Installed add-on {id} {version}", "id" to "ytdlp", "version" to "0.1.3"),
            )
            sql("INSERT INTO library (name, type) VALUES ('Movies', 'movies')")
            sql(
                "INSERT INTO library_scan (library_id, state, files_seen, items_found, finished_at) " +
                    "SELECT id, 'done', 10, 2, now() FROM library",
            )
            sql(
                "INSERT INTO library_scan (library_id, state, error, finished_at) " +
                    "SELECT id, 'failed', 'disk unavailable', now() FROM library",
            )
            sql(
                "INSERT INTO extension_event (extension_id, level, message, code, params) " +
                    "VALUES ('iptv', 'error', 'Test: provider-error', 'addon.test-failed', '{\"error\": \"provider-error\"}'), " +
                    "('iptv', 'info', 'Enabled', 'addon.enabled', '{}')",
            )
            sql("INSERT INTO login_attempt (ip, username, success) VALUES ('10.0.0.5', 'admin', false), ('10.0.0.5', 'admin', true)")

            val all = events.recent(50)
            assertTrue(all.none { it.text.message == "old" }, "older than 90 days are purged at start")
            assertEquals(setOf("server", "addon", "scan", "login"), all.map { it.kind }.toSet())
            assertEquals(1, all.count { it.kind == "login" }, "only failed sign-ins")
            val failed = all.single { it.kind == "scan" && it.level == "error" }
            assertEquals("Movies" to EventText.plain("disk unavailable"), failed.subject to failed.text)
            val finished = all.single { it.kind == "scan" && it.level == "info" }
            assertEquals("scan.finished", finished.text.code)
            assertEquals(mapOf("files" to "10", "new" to "2", "removed" to "0"), finished.text.params)
            val login = all.single { it.kind == "login" }
            assertEquals("admin" to mapOf("ip" to "10.0.0.5"), login.subject to login.text.params)
            assertEquals(EventText.of("server.started", "Server started (version {version})", "version" to "1.2.3"), all.last().text)
            assertTrue(all.none { it.text.message == "Enabled" }, "only errors from the add-on log")
            val addon = events.recent(50, "addon")
            assertEquals(listOf("iptv", null), addon.map { it.subject })
            assertEquals(listOf("addon.test-failed", "addon.installed"), addon.map { it.text.code })
            assertEquals(mapOf("error" to "provider-error"), addon.first().text.params)
            assertEquals("Installed add-on ytdlp 0.1.3", addon.last().text.message)
            assertEquals(2, events.recent(2).size)
            events.record("playback", EventText.plain("Station (eva)"), error = true)
            assertEquals(listOf("Station (eva)"), events.recent(50, "playback").map { it.text.message })
        }
}

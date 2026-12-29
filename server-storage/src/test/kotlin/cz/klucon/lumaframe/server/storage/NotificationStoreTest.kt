/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.time.Duration
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Notifications: new episodes of followed series, server problems, reading and disabled kinds. */
class NotificationStoreTest {
    private lateinit var db: Database
    private lateinit var store: NotificationStore
    private val later = Instant.now().plus(Duration.ofHours(1))

    @BeforeTest
    fun setUp() {
        db = TestDatabase.fresh()
        store = NotificationStore(db.dataSource)
    }

    @AfterTest
    fun tearDown() {
        if (::db.isInitialized) db.close()
    }

    private fun id(sql: String): Long =
        db.dataSource.connection.use { c ->
            c.createStatement().executeQuery("$sql RETURNING id").use { rs -> rs.next().let { rs.getLong(1) } }
        }

    private fun run(sql: String) = db.dataSource.connection.use { c -> c.createStatement().use { it.execute(sql) } }

    private fun user(
        name: String,
        role: String = "user",
    ) = id("INSERT INTO user_account (username, display_name, password_hash, role) VALUES ('$name', '$name', 'x', '$role')")

    private fun item(
        library: Long,
        kind: String,
        title: String,
        parent: Long? = null,
        numbers: Pair<Int?, Int?> = null to null,
    ) = id(
        "INSERT INTO item (library_id, parent_id, kind, path, title, sort_title, season_number, episode_number, seen_scan) VALUES " +
            "($library, $parent, '$kind', '/m/$title', '$title', '$title', ${numbers.first}, ${numbers.second}, 1)",
    )

    private fun episode(
        library: Long,
        season: Long,
        number: Int,
    ) = item(library, "episode", "Díl $number", season, 1 to number).also {
        run("INSERT INTO media_file (item_id, path, size_bytes, modified_at) VALUES ($it, '/m/$it.mkv', 1, now())")
    }

    private fun watched(
        user: Long,
        item: Long,
    ) = run("INSERT INTO user_item_data (user_id, item_id, played) VALUES ($user, $item, TRUE)")

    private fun list(
        user: Long,
        library: Long,
        admin: Boolean = false,
    ) = store.list(NotificationReader(user, null, admin, listOf(library)))

    @Test
    fun newEpisodeOnlyForThoseWatchingSeries() {
        val library = id("INSERT INTO library (name, type) VALUES ('Seriály', 'shows')")
        val series = item(library, "series", "Seriál")
        val season = item(library, "season", "Řada 1", series, 1 to null)
        val (viewer, other, fan) = listOf(user("a"), user("b"), user("c"))
        watched(viewer, episode(library, season, 1))
        run("INSERT INTO favorite (user_id, item_id) VALUES ($fan, $series)")
        assertEquals(1, store.announceEpisodes(later), "first episode: seen already, only My list gets it")
        run("DELETE FROM notification")

        val second = episode(library, season, 2)
        assertEquals(0, store.announceEpisodes(Instant.now().minus(Duration.ofHours(1))), "a fresh episode waits for its title")
        assertEquals(2, store.announceEpisodes(later))
        assertEquals(0, store.announceEpisodes(later), "the same episode only once")
        val one = list(viewer, library).single()
        assertEquals(listOf("Seriál", "S01E02 · Díl 2", 1, second), listOf(one.subject, one.detail, one.amount, one.itemId))
        assertEquals(emptyList(), list(other, library))
        assertEquals(emptyList(), list(viewer, library + 1), "a library the user may not access")

        episode(library, season, 3)
        episode(library, season, 4)
        store.announceEpisodes(later)
        val many = list(viewer, library).first()
        assertEquals(Triple(null, 2, series), Triple(many.detail, many.amount, many.itemId), "several episodes = one notification")

        store.setEnabled(viewer, NotificationKind.NEW_EPISODE, false)
        episode(library, season, 5)
        assertEquals(1, store.announceEpisodes(later), "a disabled kind is not stored")
    }

    @Test
    fun problemIsReportedOnceAndAgainAfterResolution() {
        val admin = user("spravce", "admin")
        user("divak")
        assertTrue(store.problem("disk:a", NotificationKind.DISK_LOW, "Filmy", "3 GB"))
        assertFalse(store.problem("disk:a", NotificationKind.DISK_LOW, "Filmy", "2 GB"), "an ongoing problem is not repeated")
        store.resolved("disk:a")
        assertTrue(store.problem("disk:a", NotificationKind.DISK_LOW, "Filmy", "1 GB"))
        assertEquals(listOf("1 GB", "3 GB"), list(admin, 1, admin = true).map { it.detail })
        assertEquals(emptyList(), list(admin, 1), "without admin rights (profile) operational notifications are not visible")
        run("SELECT 1 / (CASE WHEN count(*) = 2 THEN 1 ELSE 0 END) FROM notification")
    }

    @Test
    fun readAndDelete() {
        val admin = user("spravce", "admin")
        repeat(2) { store.notifyAdmins(NotificationKind.DOWNLOADED, "YouTube", amount = it + 1) }
        val (newer, older) = list(admin, 1, admin = true)
        store.markRead(admin, null, older.id)
        assertEquals(listOf(false, true), list(admin, 1, admin = true).map { it.read }, "the newer one stays unread")
        store.delete(admin, null, newer.id)
        assertEquals(listOf(older.id), list(admin, 1, admin = true).map { it.id })
        store.delete(admin, null, null)
        assertEquals(emptyList(), list(admin, 1, admin = true))
        store.notifyAdmins(NotificationKind.DOWNLOADED, "YouTube")
        store.purge(Instant.now().plus(NotificationStore.RETENTION).plusSeconds(60))
        assertEquals(emptyList(), list(admin, 1, admin = true))
    }

    /** Big test 27. 12.: a download leads to its library, a failed download to the add-on page. */
    @Test
    fun linksOfDownloads() {
        val admin = user("spravce", "admin")
        val library = id("INSERT INTO library (name, type) VALUES ('YouTube', 'mixed')")
        store.notifyAdmins(NotificationKind.DOWNLOADED, "YT-DLP", amount = 1, link = NotificationLink(library, "ytb-dl"))
        store.problem("download:1", NotificationKind.DOWNLOAD_FAILED, "YT-DLP", "Video: x", NotificationLink(extensionId = "ytb-dl"))
        val (failed, downloaded) = list(admin, library, admin = true)
        assertEquals(NotificationLink(library, "ytb-dl"), downloaded.link)
        assertEquals(NotificationLink(null, "ytb-dl"), failed.link)
    }
}

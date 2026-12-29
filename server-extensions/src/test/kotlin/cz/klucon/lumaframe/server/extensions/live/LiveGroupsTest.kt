/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.live

import cz.klucon.lumaframe.server.extensions.ExtensionRegistry
import cz.klucon.lumaframe.server.platform.SecretBox
import cz.klucon.lumaframe.server.storage.Database
import cz.klucon.lumaframe.server.storage.ExtensionStore
import cz.klucon.lumaframe.server.storage.LiveChannelSource
import cz.klucon.lumaframe.server.storage.LiveReview
import cz.klucon.lumaframe.server.storage.LiveStationStore
import cz.klucon.lumaframe.server.storage.LiveTvStore
import cz.klucon.lumaframe.server.storage.TestDatabase
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Custom live TV categories. */
class LiveGroupsTest {
    private val addon = listOf("tv")

    private fun stations(
        db: Database,
        vararg names: String,
    ): LiveStations {
        val store = LiveTvStore(db.dataSource)
        val registry =
            ExtensionRegistry(
                emptyList(),
                ExtensionStore(db.dataSource),
                SecretBox.openOrCreate(Files.createTempDirectory("skupiny")),
                "test",
            )
        store.upsertCategories("tv", listOf("1" to "Poskytovatel"))
        store.updateCategory("tv", "1", enabled = true, customName = null)
        store.upsertChannels("tv", names.mapIndexed { i, name -> LiveChannelSource("$i", name, null, "1", null, null) })
        return LiveStations(LiveTvService(registry, store), LiveStationStore(db.dataSource)).also { it.assign("tv") }
    }

    private fun LiveStations.id(name: String) = all(addon).single { it.station.title == name }.id

    private fun LiveStations.seen() = visible(addon).associate { s -> s.station.title to s.groups.map { it.name } }

    @Test
    fun radioIgnoresLiveTvCategories() =
        TestDatabase.fresh().use { db ->
            val live = stations(db, "Alfa", "Beta")
            val czech = assertNotNull(live.groups.create("Česko"))
            live.groups.assign(czech.id, listOf(live.id("Alfa")), true)
            live.groups.active = true
            assertEquals(listOf("Alfa"), live.visible(addon).map { it.station.title })
            // Radio add-on stations (big test 28. 12.): all shown, without the custom categories of live TV.
            assertEquals(listOf("Alfa", "Beta"), live.visible(addon, ungrouped = addon).map { it.station.title }.sorted())
            assertTrue(live.visible(addon, ungrouped = addon).all { it.groups.isEmpty() })
            assertNotNull(live.visibleStation(live.id("Beta"), addon, ungrouped = addon))
            assertNull(live.visibleStation(live.id("Beta"), addon))
        }

    @Test
    fun appsShowAssignedOnlyAfterEnabling() =
        TestDatabase.fresh().use { db ->
            val live = stations(db, "Alfa", "Beta", "Gama")
            val groups = live.groups
            val sport = assertNotNull(groups.create("Sport"))
            val czech = assertNotNull(groups.create("Česko"))
            assertNull(groups.create("SPORT"), "same name regardless of letter case")
            assertEquals(2, groups.assign(czech.id, listOf(live.id("Alfa"), live.id("Beta")), true))
            assertEquals(1, groups.assign(sport.id, listOf(live.id("Beta"), 999_999), true), "an unknown channel is skipped")
            assertEquals(
                mapOf("Alfa" to emptyList(), "Beta" to emptyList(), "Gama" to emptyList<String>()),
                live.seen(),
                "off = as before",
            )

            groups.active = true
            assertEquals(mapOf("Alfa" to listOf("Česko"), "Beta" to listOf("Sport", "Česko")), live.seen())
            groups.order(listOf(czech.id))
            assertEquals(listOf("Česko", "Sport"), live.seen()["Beta"], "the administrator sets the order")
            assertEquals(listOf(2, 1), groups.groups().map { it.stations })

            assertFalse(groups.rename(sport.id, "česko"))
            assertTrue(groups.rename(sport.id, "Sporty"))
            assertEquals(1, groups.assign(czech.id, listOf(live.id("Alfa")), false))
            assertTrue(groups.delete(sport.id))
            assertEquals(mapOf("Beta" to listOf("Česko")), live.seen())
            assertEquals(3, live.all(addon).size, "deleting a category does not delete channels")
        }

    @Test
    fun assignmentSurvivesMergeAndProviderSwap() =
        TestDatabase.fresh().use { db ->
            val live = stations(db, "Alfa", "Beta", "Gama")
            val groups = live.groups
            val czech = assertNotNull(groups.create("Česko"))
            val kids = assertNotNull(groups.create("Děti"))
            groups.assign(czech.id, listOf(live.id("Alfa"), live.id("Gama")), true)
            groups.assign(kids.id, listOf(live.id("Beta")), true)
            groups.active = true

            live.store.merge(live.id("Alfa"), listOf(live.id("Beta")))
            assertEquals(mapOf("Alfa" to listOf("Česko", "Děti"), "Gama" to listOf("Česko")), live.seen(), "merge adds up")

            // Manually moving the last source empties the channel – the categories move to the target.
            groups.assign(kids.id, listOf(live.id("Gama")), true)
            groups.assign(kids.id, listOf(live.id("Alfa")), false)
            val source = live.all(addon).single { it.station.title == "Gama" }.main
            live.store.moveSource(source.id, live.id("Alfa"))
            assertEquals(mapOf("Alfa" to listOf("Česko", "Děti")), live.seen())

            // A channel without sources that the administrator filed does not disappear at the next load.
            val id = live.id("Alfa")
            db.dataSource.connection.use { c -> c.createStatement().use { it.executeUpdate("DELETE FROM live_channel") } }
            live.assign("tv")
            assertTrue(live.store.station(id) != null)
        }

    private fun Database.sql(text: String): Long =
        dataSource.connection.use { c ->
            c.createStatement().use { st -> st.executeQuery(text).use { rs -> if (rs.next()) rs.getLong(1) else 0 } }
        }

    @Test
    fun mergeKeepsFavouritesAndRecordingRules() =
        TestDatabase.fresh().use { db ->
            // a vanished merged channel must not take user data with it
            val live = stations(db, "Alfa", "Beta")
            val beta = live.id("Beta")
            val alfa = live.id("Alfa")

            val user =
                db.sql("INSERT INTO user_account (username, display_name, password_hash, role) VALUES ('a', 'A', 'x', 'user') RETURNING id")
            db.sql("INSERT INTO favorite (user_id, station_id) VALUES ($user, $beta) RETURNING id")
            db.sql("INSERT INTO live_recording_rule (user_id, station_id, title) VALUES ($user, $beta, 'Zprávy') RETURNING id")
            live.store.merge(alfa, listOf(beta))
            assertEquals(1, db.sql("SELECT count(*) FROM favorite WHERE station_id = $alfa"))
            assertEquals(1, db.sql("SELECT count(*) FROM live_recording_rule WHERE station_id = $alfa"))
        }

    /** A source that streams something else is not offered to viewers; notes stay in the admin even after the next load. */
    @Test
    fun mismatchedSourceNotOfferedToViewers() {
        TestDatabase.fresh().use { db ->
            val live = stations(db, "Alfa", "Beta")
            val store = LiveTvStore(db.dataSource)
            val beta = live.all(addon).single { it.station.title == "Beta" }.main
            assertTrue(store.review(beta.id, LiveReview("wrong", "Gama", "ověřit večer")))
            assertEquals(setOf("Alfa"), live.seen().keys)
            store.upsertChannels("tv", listOf(LiveChannelSource("1", "Beta", null, "1", null, null)))
            val saved = assertNotNull(store.channel(beta.id)).review
            assertEquals(listOf("wrong", "Gama", "ověřit večer"), listOf(saved.verdict, saved.realName, saved.note))

            assertTrue(store.review(beta.id, LiveReview(note = "")))
            val noted = assertNotNull(store.channel(beta.id)).review
            assertEquals(saved.copy(note = null), noted, "a note changes neither the verdict nor the date")
            assertTrue(store.review(beta.id, LiveReview("")))
            assertNull(assertNotNull(store.channel(beta.id)).review.at)
            assertEquals(setOf("Alfa", "Beta"), live.seen().keys)
            assertFalse(store.review(999_999, LiveReview("ok")))
        }
    }

    /** A disabled source: its channels and categories disappear from the admin, after it returns the earlier filing applies. */
    @Test
    fun adminShowsOnlyRealStations() {
        TestDatabase.fresh().use { db ->
            val live = stations(db, "Alfa", "Beta")
            val store = LiveTvStore(db.dataSource)
            val czech = assertNotNull(live.groups.create("Česko"))
            live.groups.assign(czech.id, listOf(live.id("Beta")), true)
            Thread.sleep(5)
            val started = java.time.Instant.now()
            store.upsertChannels("tv", listOf(LiveChannelSource("0", "Alfa", null, "1", null, null)))
            store.markMissing("tv", listOf("1"), started)
            assertEquals(listOf("Alfa"), live.all(addon).map { it.station.title })

            store.upsertChannels("tv", listOf(LiveChannelSource("1", "Beta", null, "1", null, null)))
            assertEquals(
                listOf("Česko"),
                live
                    .all(addon)
                    .single { it.station.title == "Beta" }
                    .groups
                    .map { it.name },
            )

            store.upsertCategories("tv", listOf("2" to "Jiný zdroj"))
            assertEquals(listOf("2"), store.categories("tv").map { it.id })
            store.upsertCategories("tv", listOf("1" to "Poskytovatel", "2" to "Jiný zdroj"))
            assertTrue(store.categories("tv").single { it.id == "1" }.enabled, "enabling survives the source's return")
        }
    }
}

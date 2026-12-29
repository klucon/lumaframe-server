/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.live

import cz.klucon.lumaframe.server.storage.LiveAudio
import cz.klucon.lumaframe.server.storage.LiveChannelChange
import cz.klucon.lumaframe.server.storage.LiveChannelSource
import cz.klucon.lumaframe.server.storage.LiveRenumbering
import cz.klucon.lumaframe.server.storage.LiveTvStore
import cz.klucon.lumaframe.server.storage.TestDatabase
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LiveTvStoreTest {
    @Test
    fun adminEditsSurviveSync() =
        TestDatabase.fresh().use { db ->
            val store = LiveTvStore(db.dataSource)
            store.upsertCategories("xtream", listOf("10" to "CZ: GENERAL", "20" to "DE: SPORT"))
            assertTrue(store.updateCategory("xtream", "10", enabled = true, customName = "Česko"))
            assertFalse(store.updateCategory("xtream", "99", enabled = true, customName = null))

            fun ch(
                id: String,
                name: String,
                number: Int?,
            ) = LiveChannelSource(id, name, number, "10", "http://logo/$id.png", null)
            store.upsertChannels("xtream", listOf(ch("1", "CZ: CT 1 [720p]", 2), ch("2", "CZ: Nova", 1)))
            store.upsertChannels("xtream", listOf(LiveChannelSource("3", "DE: Sport1", 1, "20", null, null)))
            val ct1 = store.channels(listOf("xtream"), all = false).first { it.channelId == "1" }
            assertEquals(
                listOf("2", "1"),
                store.channels(listOf("xtream"), all = false).map { it.channelId },
                "only enabled categories, by number",
            )
            assertEquals("Česko", ct1.categoryName)
            store.updateChannel(ct1.id, LiveChannelChange(customName = "ČT1", customNumber = 1))
            store.updateChannel(
                store.channels(listOf("xtream"), all = false).first { it.channelId == "2" }.id,
                LiveChannelChange(hidden = true),
            )
            val since = Instant.now()
            Thread.sleep(20)
            // A new sync: the provider renames channel 1 and no longer offers channel 2.
            store.upsertChannels("xtream", listOf(ch("1", "CZ: ČT 1 HD", 5)))
            store.markMissing("xtream", listOf("10"), since)
            val visible = store.channels(listOf("xtream"), all = false)
            assertEquals(listOf("ČT1"), visible.map { it.title }, "the custom name stayed, hidden and missing channels are not shown")
            assertEquals(1, visible.single().displayNumber)
            assertEquals("CZ: ČT 1 HD", visible.single().name)
            val all = store.channels(listOf("xtream"), all = true)
            assertTrue(all.single { it.channelId == "2" }.missing)
            store.updateChannel(visible.single().id, LiveChannelChange(customName = "", customNumber = 0))
            assertEquals("CZ: ČT 1 HD", store.channel(visible.single().id)?.title, "empty name = original")
            assertEquals(null, store.channel(visible.single().id)?.displayNumber, "without a custom number no number is shown")
            assertEquals(listOf(true, false), store.categories("xtream").map { it.enabled }, "enabled categories first")
        }

    /** Enabling and disabling several categories at once; another add-on and other categories do not change. */
    @Test
    fun radioAudioIsStored() =
        TestDatabase.fresh().use { db ->
            val store = LiveTvStore(db.dataSource)
            store.upsertCategories("radio", listOf("cz" to "Česko"))
            store.updateCategory("radio", "cz", enabled = true, customName = null)
            store.upsertChannels(
                "radio",
                listOf(
                    LiveChannelSource("a", "Jazz", null, "cz", null, null, audio = LiveAudio("flac", 1411)),
                    LiveChannelSource("b", "Pop", null, "cz", null, null),
                ),
            )
            val audio = store.channels(listOf("radio"), all = true).associate { it.name to it.audio }
            assertEquals(mapOf("Jazz" to LiveAudio("flac", 1411), "Pop" to null), audio)
        }

    @Test
    fun bulkCategoryEnable() =
        TestDatabase.fresh().use { db ->
            val store = LiveTvStore(db.dataSource)
            store.upsertCategories("xtream", listOf("1" to "A", "2" to "B", "3" to "C"))
            store.upsertCategories("m3u", listOf("1" to "A"))
            assertEquals(2, store.setCategoriesEnabled("xtream", listOf("1", "2", "neznámá"), true))
            assertEquals(listOf("1", "2"), store.enabledCategories("xtream"))
            assertEquals(emptyList(), store.enabledCategories("m3u"))
            assertEquals(1, store.setCategoriesEnabled("xtream", listOf("2", "3"), false), "only changed ones count")
            assertEquals(listOf("1"), store.enabledCategories("xtream"))
            assertEquals(0, store.setCategoriesEnabled("xtream", emptyList(), true))
        }

    @Test
    fun renumberingCarriesSelectionOnlyByName() =
        TestDatabase.fresh().use { db ->
            val store = LiveTvStore(db.dataSource)
            val before = (1..6).map { "$it" to "Kategorie $it" }
            store.upsertCategories("xtream", before)
            store.updateCategory("xtream", "1", enabled = true, customName = "Moje")
            store.updateCategory("xtream", "2", enabled = true, customName = null)
            store.upsertChannels("xtream", listOf(LiveChannelSource("c1", "Stanice", null, "1", null, null)))
            assertEquals(null, store.renumber("xtream", before), "unchanged")
            assertEquals(
                null,
                store.renumber(
                    "xtream",
                    before.map { (id, n) ->
                        id to
                            if (id ==
                                "1"
                            ) {
                                "Nový název"
                            } else {
                                n
                            }
                    },
                ),
                "only the rename",
            )

            assertEquals(null, store.renumber("xtream", (10..20).map { "$it" to "Jiný playlist $it" }), "another source, not a renumbering")

            // ID 1 now belongs to a foreign category, "Kategorie 1" has ID 4; "Kategorie 2" disappeared.
            val after = listOf("1" to "Cizí", "2" to "Jiná", "3" to "Další", "4" to "Kategorie  1", "5" to "Páté", "6" to "Kategorie 6")
            assertEquals(LiveRenumbering(listOf("Kategorie 1"), listOf("Kategorie 2")), store.renumber("xtream", after))
            assertEquals(listOf("4"), store.enabledCategories("xtream"))
            assertEquals("Moje", store.categories("xtream").first().customName)
            assertTrue(store.channels(listOf("xtream"), all = true).isEmpty(), "channels of the old category are not shown")
            store.updateCategory("xtream", "1", enabled = true, customName = null)
            assertTrue(store.channels(listOf("xtream"), all = true).single().missing)
        }
}

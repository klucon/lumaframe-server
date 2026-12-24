/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.live

import cz.klucon.lumaframe.server.storage.LiveChannelChange
import cz.klucon.lumaframe.server.storage.LiveChannelSource
import cz.klucon.lumaframe.server.storage.LiveStation
import cz.klucon.lumaframe.server.storage.LiveStationOverrides
import cz.klucon.lumaframe.server.storage.LiveStationStore
import cz.klucon.lumaframe.server.storage.LiveTvStore
import cz.klucon.lumaframe.server.storage.StationSource
import cz.klucon.lumaframe.server.storage.TestDatabase
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LiveStationsTest {
    @Test
    fun orderByNumberThenAlphabetically() {
        fun st(
            name: String,
            number: Int? = null,
        ) = LiveStation(0, "m3u", null, name, null, number, hidden = false, mergeDismissed = false)
        val list = listOf(st("Óčko"), st("Prima", 2), st("Čt sport"), st("nova", 1), st("Barrandov"), st("Zoom"), st("ČT1", 3))
        val expected = listOf("nova", "Prima", "ČT1", "Barrandov", "Čt sport", "Óčko", "Zoom")
        assertEquals(expected, list.sortedWith(STATION_ORDER).map { it.name })
    }

    @Test
    fun keyNameAndOrder() {
        val prima = StationKeys.key("CZ: PRIMA [720p]", "Prima.cz")
        assertEquals("czsk:prima", prima)
        assertEquals(prima, StationKeys.key("SKY: PRIMA  [1080p]", null), "CZ and SKY = one region")
        assertEquals(prima, StationKeys.key("Prima", "Prima.cz"), "M3U: region from tvg-id")
        assertEquals(prima, StationKeys.key("CZ: PRIMA [H265]", "PrimaCool.cz"))
        assertNotEquals(StationKeys.key("CZ: NOVA [720p]", null), StationKeys.key("CZ: NOVA SPORT 1 [720p]", null), "exact match only")
        assertNotEquals(prima, StationKeys.key("RO: PRIMA TV", null), "another region")
        assertEquals("czsk:ct1", StationKeys.key("CZ: CT 1 HD", null))
        assertEquals("czsk:markiza+1", StationKeys.key("Markíza +1", "Markíza.+1.cz"))
        assertNull(StationKeys.key("CZ: [1080p]", null))
        assertEquals("Prima Love", StationKeys.displayName("CZ: PRIMA LOVE [720p]"))
        assertEquals("Prima MAX", StationKeys.displayName("CZ: PRIMA MAX [720p]"), "abbreviations up to 3 letters stay")
        assertEquals("CNN Prima News", StationKeys.displayName("CZ: CNN PRIMA NEWS  [1080p]"))
        assertEquals("CT 1", StationKeys.displayName("CZ: CT 1 [H265]"))
        assertEquals("Nova", StationKeys.displayName("|CZ| NOVA FHD"))
        assertEquals(StationKeys.key("CZ: NOVA", null), StationKeys.key("|CZ|  NOVA SD", "nova.cz"))
        assertEquals(
            listOf(false, false, true, true, true),
            listOf("|CZ| NOVA", "CZ: NOVA", "✶⋆✶ PLAY ✶⋆✶", "#### UEFA ####", "|CZ| --- FILMY ---").map(StationKeys::separator),
        )
        assertEquals(
            listOf("CZ: PRIMA [1080p]", "CZ: PRIMA [720p]", "CZ: PRIMA [H265]"),
            listOf("CZ: PRIMA [H265]", "CZ: PRIMA [720p]", "CZ: PRIMA [1080p]").sortedBy(StationKeys::rank),
        )
        assertEquals("primacool", StationKeys.epgKey("Prima.Cool.cz"))
        assertEquals(StationKeys.epgKey("CZ| NOVA SPORT 1 HD"), StationKeys.epgKey("cz.NOVA Sport 1"))
    }

    @Test
    fun audioLanguageDeterminesSourceOrder() =
        TestDatabase.fresh().use { db ->
            // the administrator sets the language on the source, it survives reloading channels and can be removed
            val store = LiveTvStore(db.dataSource)
            val sources = listOf("1", "2", "3").map { LiveChannelSource(it, "Dětská $it", null, "10", null, null) }
            store.upsertCategories("m3u", listOf("10" to "Děti"))
            store.updateCategory("m3u", "10", enabled = true, customName = null)
            store.upsertChannels("m3u", sources)

            fun channel(id: String) = store.channels(listOf("m3u"), all = true).single { it.channelId == id }
            store.updateChannel(channel("1").id, LiveChannelChange(audioLanguage = "en"))
            store.updateChannel(channel("3").id, LiveChannelChange(audioLanguage = "cs"))
            store.updateChannel(channel("3").id, LiveChannelChange(hidden = false))
            store.upsertChannels("m3u", sources)
            val (en, none, cs) = listOf("1", "2", "3").map(::channel)
            assertEquals(listOf("en", null, "cs"), listOf(en, none, cs).map { it.audioLanguage })

            LiveStationStore(db.dataSource).moveSource(en.id, null)
            val station = LiveStationStore(db.dataSource).stations().single()
            val view = StationView(station, listOf(en, cs, none))
            assertEquals(listOf("en", "cs"), view.languages)
            assertEquals(listOf(en, none, cs), view.playback(null).sources, "default = the first source's language")
            assertEquals(listOf(cs, none, en), view.playback("cs").sources)
            assertEquals(listOf(en, none, cs), view.playback("de").sources, "a language the channel does not have")
            assertEquals(listOf(none, cs, en), StationView(station, listOf(none, cs, en)).playback(null).sources, "no language: unchanged")

            store.updateChannel(cs.id, LiveChannelChange(audioLanguage = ""))
            assertNull(channel("3").audioLanguage)
        }

    @Test
    fun assignmentKeepsAdminEdits() =
        TestDatabase.fresh().use { db ->
            val channels = LiveTvStore(db.dataSource)
            val stations = LiveStationStore(db.dataSource)
            channels.upsertCategories("xtream", listOf("10" to "CZ: GENERAL"))
            channels.updateCategory("xtream", "10", enabled = true, customName = null)
            channels.upsertChannels(
                "xtream",
                listOf(
                    LiveChannelSource("1", "CZ: PRIMA [720p]", null, "10", null, "Prima.cz"),
                    LiveChannelSource("2", "CZ: PRIMA [H265]", null, "10", null, "Prima.cz"),
                    LiveChannelSource("3", "SKY: PRIMA  [1080p]", null, "10", null, null),
                    LiveChannelSource("4", "CZ: NOVA [720p]", null, "10", null, null),
                    LiveChannelSource("5", "CZ: NOVA [H265]", null, "10", null, null),
                ),
            )
            val byId = channels.channels(listOf("xtream"), all = true).associateBy { it.channelId }
            // Existing edits: Prima 720p number 3 and a custom name, Nova: both variants hidden.
            channels.updateChannel(byId.getValue("1").id, LiveChannelChange(customName = "Prima", customNumber = 3))
            channels.updateChannel(byId.getValue("2").id, LiveChannelChange(hidden = true))
            channels.updateChannel(byId.getValue("4").id, LiveChannelChange(hidden = true))
            channels.updateChannel(byId.getValue("5").id, LiveChannelChange(hidden = true))

            fun assign() =
                stations.assign(
                    "xtream",
                    channels.channels(listOf("xtream"), all = true).map {
                        StationSource(
                            it.id,
                            it.stationId,
                            it.pinned,
                            StationKeys.key(it.name, it.epgId),
                            it.name,
                            it.customName,
                            it.customNumber,
                            it.hidden,
                        )
                    },
                    StationKeys::displayName,
                )
            assertEquals(2, assign())
            val all = stations.stations().associateBy { it.mergeKey }
            val prima = all.getValue("czsk:prima")
            assertEquals("Prima", prima.title)
            assertEquals(3, prima.customNumber)
            assertFalse(prima.hidden, "only one variant hidden → channel visible")
            assertTrue(all.getValue("czsk:nova").hidden, "all variants hidden → channel hidden")
            val after = channels.channels(listOf("xtream"), all = true).associateBy { it.channelId }
            assertEquals(setOf(prima.id), listOf("1", "2", "3").map { after.getValue(it).stationId }.toSet())

            // A manual source split survives the next assignment.
            val separate = stations.moveSource(after.getValue("3").id, null)
            assertEquals(3, assign())
            assertEquals(separate, channels.channel(after.getValue("3").id)?.stationId)
            assertEquals(prima.id, channels.channel(after.getValue("1").id)?.stationId)

            // Merging back and rejecting a proposal.
            stations.merge(prima.id, listOf(separate!!))
            assertEquals(prima.id, channels.channel(after.getValue("3").id)?.stationId)
            assertNull(stations.station(separate), "the empty channel vanished")
            stations.dismiss(listOf(prima.id))
            assertTrue(stations.station(prima.id)!!.mergeDismissed)

            // The queue of manual checks in the database: survives a restart, a channel only once.
            val queue =
                cz.klucon.lumaframe.server.storage
                    .LiveCheckStore(db.dataSource)
            queue.enqueue(prima.id)
            queue.enqueue(prima.id)
            assertEquals(
                listOf(prima.id),
                cz.klucon.lumaframe.server.storage
                    .LiveCheckStore(db.dataSource)
                    .queued(),
            )
            queue.dequeue(prima.id)
            assertTrue(queue.queued().isEmpty())
        }

    @Test
    fun stationLogoSurvivesAssignmentAndResetClearsIt() =
        TestDatabase.fresh().use { db ->
            val channels = LiveTvStore(db.dataSource)
            val stations = LiveStationStore(db.dataSource)
            val overrides = LiveStationOverrides(db.dataSource)
            channels.upsertCategories("xtream", listOf("10" to "CZ: GENERAL"))
            channels.updateCategory("xtream", "10", enabled = true, customName = null)
            channels.upsertChannels(
                "xtream",
                listOf(
                    LiveChannelSource("1", "CZ: PRIMA [720p]", null, "10", "https://a.example/prima-old.png", "Prima.cz"),
                    LiveChannelSource("2", "CZ: PRIMA [H265]", null, "10", "https://a.example/prima-new.png", "Prima.cz"),
                ),
            )

            fun assign() =
                stations.assign(
                    "xtream",
                    channels.channels(listOf("xtream"), all = true).map {
                        StationSource(
                            it.id,
                            it.stationId,
                            it.pinned,
                            StationKeys.key(it.name, it.epgId),
                            it.name,
                            it.customName,
                            it.customNumber,
                            it.hidden,
                        )
                    },
                    StationKeys::displayName,
                )

            fun view(): StationView {
                val station = stations.stations().single()
                return StationView(station, channels.channels(listOf("xtream"), all = true).filter { it.stationId == station.id })
            }
            assign()
            assertEquals("https://a.example/prima-old.png", view().logo, "automatically the first source with a logo")
            val second = channels.channels(listOf("xtream"), all = true).single { it.channelId == "2" }
            assertTrue(overrides.setLogoChannel(view().id, second.id))
            assign()
            assertEquals("https://a.example/prima-new.png", view().logo, "the selection survives source assignment")

            val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
            assertTrue(overrides.setCustomLogo(view().id, png, "image/png"))
            assertNotNull(view().station.customLogo)
            assertContentEquals(png, overrides.customLogo(view().id)?.first)

            overrides.reset(listOf(view().id))
            assertNull(view().station.customLogo)
            assertNull(view().station.logoChannel)
            assertNull(overrides.customLogo(view().id))
        }
}

/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Watch together: codes, shared state, waiting for a change and leaving. */
class TogetherHubTest {
    private var now = 1_000_000L
    private val hub = TogetherHub { now }

    @Test
    fun `code is readable and the room starts paused`() {
        val room = hub.create(42, 60_000, "a", "Ondřej")
        assertEquals(TogetherHub.CODE_LENGTH, room.code.length)
        assertTrue(room.code.all { it in TogetherHub.ALPHABET })
        assertTrue(room.state.value.paused)
        assertEquals(room, hub.room(room.code.lowercase()))
    }

    @Test
    fun `play pause and seek apply to everybody and the position runs on`() =
        runBlocking {
            val room = hub.create(42, 0, "a", "Ondřej")
            hub.join(room, "b", "Jana")
            val since = room.state.value.version
            val waiting = async { hub.await(room, "b", since, 5_000) }
            yield()
            hub.change(room, TogetherStateRequest("play", 10_000), "Ondřej")
            val got = waiting.await()
            assertFalse(got.paused)
            assertEquals("Ondřej", got.by)
            now += 5_000
            assertEquals(15_000, room.state.value.positionAt(hub.now()))
            hub.change(room, TogetherStateRequest("pause", 15_500), "Jana")
            now += 5_000
            assertEquals(15_500, room.state.value.positionAt(hub.now()))
            assertEquals(
                listOf("Jana", "Ondřej"),
                room.members.values
                    .map { it.first }
                    .sorted(),
            )
        }

    @Test
    fun `members who stop waiting leave and an empty room ends`() {
        val room = hub.create(42, 0, "a", "Ondřej")
        hub.join(room, "b", "Jana")
        hub.leave(room, "a")
        assertEquals("leave", room.state.value.action)
        now += TogetherHub.MEMBER_ALIVE_MS + 1
        assertNull(hub.room(room.code))
    }
}

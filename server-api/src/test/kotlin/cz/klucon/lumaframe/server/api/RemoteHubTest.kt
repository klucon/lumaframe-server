/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthenticatedSession
import cz.klucon.lumaframe.server.domain.Role
import cz.klucon.lumaframe.server.domain.User
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** "Play on…" receivers: command delivery, account separation and expiry. */
class RemoteHubTest {
    private var now = 1_000_000L
    private val hub = RemoteHub { now }

    private fun session(
        userId: Long,
        device: String? = null,
    ) = AuthenticatedSession(User(userId, "u$userId", "Uživatel $userId", Role.USER, false), "csrf", device = device)

    @Test
    fun `command reaches receiver of same account`() =
        runBlocking {
            val tv = hub.touch("tv", session(1, "Sony"), "Sony")
            val target = hub.target(1, "tv")!!
            hub.send(target, RemoteCommandRequest("play", 42, 60_000), "Ondřej")
            val got = hub.await(tv, 1000)
            assertEquals(listOf("play"), got.map { it.type })
            assertEquals(42L, got.single().itemId)
            assertEquals(60_000L, got.single().positionMs)
            assertEquals("Ondřej", got.single().from)
        }

    @Test
    fun `phone keys and typed text reach the TV`() =
        runBlocking {
            val tv = hub.touch("tv", session(1, "Sony"), "Sony")
            val target = hub.target(1, "tv")!!
            hub.send(target, RemoteCommandRequest("key", key = "ok"), "Mobil")
            hub.send(target, RemoteCommandRequest("text", text = "Pelíšky"), "Mobil")
            val got = hub.await(tv, 1000)
            assertEquals(listOf("key", "text"), got.map { it.type })
            assertEquals("ok", got[0].key)
            assertEquals("Pelíšky", got[1].text)
        }

    @Test
    fun `other account and own device are not in list`() {
        hub.touch("tv", session(1), "Sony")
        hub.touch("box", session(2), "H96")
        assertEquals(listOf("tv"), hub.targets(1, null).map { it.id })
        assertTrue(hub.targets(1, "tv").isEmpty())
        assertEquals(null, hub.target(2, "tv"))
    }

    @Test
    fun `kids profile controls only devices with same profile`() {
        // a kids profile must neither see nor control the main profile's playback
        val main = hub.touch("tv", session(1), "Sony")
        val kidsTv = hub.touch("box", session(1).copy(profileId = 7, profileName = "Děti", child = true), "H96")
        val kids = session(1).copy(profileId = 7, profileName = "Děti", child = true)
        assertFalse(kids.mayControl(main))
        assertTrue(kids.mayControl(kidsTv))
        // the main and another (non-kids) profile see all devices of the account
        assertTrue(session(1).mayControl(kidsTv))
        assertTrue(session(1).copy(profileId = 8, profileName = "Host").mayControl(main))
    }

    @Test
    fun `old command is dropped and silent receiver disappears`() =
        runBlocking {
            val tv = hub.touch("tv", session(1), "Sony")
            hub.send(tv, RemoteCommandRequest("pause"), null)
            now += RemoteHub.COMMAND_TTL_MS + 1
            hub.send(tv, RemoteCommandRequest("stop"), null)
            assertEquals(listOf("stop"), hub.await(tv, 1000).map { it.type })
            now += RemoteHub.ALIVE_MS + 1
            assertTrue(hub.targets(1, null).isEmpty())
        }

    @Test
    fun `state is reported and signing off removes receiver`() {
        val tv = hub.touch("tv", session(1), "Sony")
        hub.report(tv, RemoteStateRequest(7, 1000, 5000, paused = true))
        assertEquals(7L, hub.target(1, "tv")?.state?.itemId)
        hub.report(tv, RemoteStateRequest())
        assertEquals(null, hub.target(1, "tv")?.state)
        hub.leave("tv")
        assertTrue(hub.targets(1, null).isEmpty())
    }

    @Test
    fun `signing off while waiting ends the wait without an error`() =
        runBlocking {
            val tv = hub.touch("tv", session(1), "Sony")
            val waiting = async { hub.await(tv, 5_000) }
            delay(100)
            hub.leave("tv")
            assertEquals(emptyList(), waiting.await())
        }
}

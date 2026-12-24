/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ServerOptionsTest {
    @Test
    fun validServerOptions() {
        assertTrue(ServerOptions.valid(ServerOptions.AUTO_UPDATE, "false"))
        assertTrue(ServerOptions.valid(ServerOptions.LIVE_QUALITY, "highest"))
        assertTrue(ServerOptions.valid(ServerOptions.LIVE_CONNECTIONS, "2"))
        assertTrue(ServerOptions.valid(ServerOptions.LIVE_CONNECTIONS, null), "default")
        assertFalse(ServerOptions.valid(ServerOptions.LIVE_CONNECTIONS, "0"))
        assertFalse(ServerOptions.valid(ServerOptions.LIVE_CONNECTIONS, "99"))
        assertFalse(ServerOptions.valid(ServerOptions.LIVE_QUALITY, "lowest"))
        assertFalse(ServerOptions.valid("vod.categories", "x"), "server options only")
    }
}

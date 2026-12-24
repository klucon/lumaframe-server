/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.app

import cz.klucon.lumaframe.server.domain.ServerInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DiscoveryTest {
    private val info = ServerInfo(name = "Lumaframe Server", version = "1.2.3", serverId = "abc123")

    @Test
    fun announcementCarriesIdentityAndVersion() {
        val service = Discovery.serviceInfo(8095, info)
        assertEquals("_lumaframe._tcp.local.", service.type)
        assertEquals(8095, service.port)
        assertEquals("abc123", service.getPropertyString("id"))
        assertEquals("1.2.3", service.getPropertyString("version"))
        assertEquals("/api/v1/system/info", service.getPropertyString("api"))
        assertTrue(service.name.startsWith("Lumaframe Server ("))
    }

    @Test
    fun onlyLocalNetworkIpv4Addresses() {
        assertTrue(Discovery.lanAddresses().all { it is java.net.Inet4Address && it.isSiteLocalAddress })
        assertTrue(Discovery.bridge("docker0") && Discovery.bridge("br-0f3a") && Discovery.bridge("veth12"))
        assertTrue(!Discovery.bridge("enp2s0") && !Discovery.bridge("eth0") && !Discovery.bridge("wlan0"))
    }
}

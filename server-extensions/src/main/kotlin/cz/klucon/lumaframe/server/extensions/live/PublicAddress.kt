/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.live

import java.net.InetAddress
import java.net.URI

/**
 * Public addresses for downloading from foreign servers (logos, streams and the guide of an M3U playlist): the server must not
 * go into the local network (loopback, LAN, link-local, CGNAT, IPv6 ULA, multicast).
 */
object PublicAddress {
    /** An http(s) address without credentials in the authority whose server resolves only to public IPs. */
    fun isPublicUrl(url: String): Boolean {
        val uri =
            runCatching { URI(url) }.getOrNull()?.takeIf {
                it.scheme in setOf("http", "https") && it.host != null && it.userInfo == null
            } ?: return false
        return runCatching { InetAddress.getAllByName(uri.host).all(::isPublic) }.getOrDefault(false)
    }

    fun isPublic(address: InetAddress): Boolean {
        val b = address.address
        val local =
            address.isLoopbackAddress || address.isSiteLocalAddress || address.isLinkLocalAddress || address.isAnyLocalAddress
        // IPv6 unique local fc00::/7, carrier-grade shared space 100.64.0.0/10
        val private =
            (b.size == IPV6 && (b[0].toInt() and FC_MASK) == FC) ||
                (b.size == IPV4 && b[0].toInt() == CGNAT && (b[1].toInt() and CGNAT_MASK) == CGNAT_BITS)
        return !(local || private || address.isMulticastAddress)
    }

    private const val IPV4 = 4
    private const val IPV6 = 16
    private const val FC = 0xfc
    private const val FC_MASK = 0xfe
    private const val CGNAT = 100
    private const val CGNAT_MASK = 0xc0
    private const val CGNAT_BITS = 0x40
}

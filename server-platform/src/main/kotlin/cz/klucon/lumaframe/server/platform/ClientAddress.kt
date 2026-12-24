/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.platform

/**
 * The real client address. The X-Forwarded-For header is trusted only when the connection came
 * from a trusted proxy; the chain is read from the right and the first untrusted address is the client.
 * Without this anyone on the internet could spoof any IP with the header.
 */
object ClientAddress {
    fun resolve(
        remote: String,
        forwardedFor: String?,
        trusted: List<IpRange>,
    ): String {
        if (forwardedFor.isNullOrBlank() || trusted.none { it.contains(remote) }) return remote
        val chain = forwardedFor.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        return chain.asReversed().firstOrNull { hop -> trusted.none { it.contains(hop) } } ?: chain.firstOrNull() ?: remote
    }
}

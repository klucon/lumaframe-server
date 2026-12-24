/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions

import java.util.concurrent.ConcurrentHashMap

/**
 * Logos of built-in add-ons (PNG 256×256 in `extension-logos/<id>.png` among the server resources). Separate add-ons
 * carry their logo in the package; built-in ones have it here so the admin does not show just a generic icon.
 */
object BuiltinLogos {
    private val ID = Regex("^[a-z0-9][a-z0-9-]{1,40}$")
    private val cache = ConcurrentHashMap<String, ByteArray>()
    private val missing = ConcurrentHashMap.newKeySet<String>()

    /** The add-on logo, or null. */
    fun png(id: String): ByteArray? =
        if (!ID.matches(id) || id in missing) {
            null
        } else {
            cache[id] ?: javaClass.getResourceAsStream("/extension-logos/$id.png")?.use { it.readAllBytes() }.also { bytes ->
                if (bytes == null) missing += id else cache[id] = bytes
            }
        }
}

/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.domain

/** Basic information about the running server instance. */
data class ServerInfo(
    val name: String,
    val version: String,
    /** Public identifier of the instance (identity key fingerprint), empty in tests. */
    val serverId: String = "",
)

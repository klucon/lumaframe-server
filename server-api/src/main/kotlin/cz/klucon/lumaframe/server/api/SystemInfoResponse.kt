/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import kotlinx.serialization.Serializable

/** The `GET /api/v1/system/info` response. */
@Serializable
data class SystemInfoResponse(
    val name: String,
    val version: String,
    val serverId: String,
)

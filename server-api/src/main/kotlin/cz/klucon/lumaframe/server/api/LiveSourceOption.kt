/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.extensions.live.StationView
import kotlinx.serialization.Serializable

/** A channel source for the viewer: name, audio language and the result of the last check. */
@Serializable
data class LiveSourceOption(
    val name: String,
    val language: String?,
    val height: Int?,
    val status: String?,
)

internal fun StationView.sourceOptions() = sources.map { LiveSourceOption(it.title, it.audioLanguage, it.check?.height, it.check?.status) }

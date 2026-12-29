/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.storage.Recording
import kotlinx.serialization.Serializable

/** A programme recording. */
@Serializable
data class RecordingResponse(
    val id: Long,
    /** Null = the channel is no longer on the server. */
    val channelId: Long?,
    val channelName: String,
    val title: String,
    val subtitle: String?,
    val episode: String?,
    val description: String?,
    val start: String,
    val stop: String,
    /** scheduled, recording, done, incomplete, failed. */
    val status: String,
    /** missed, no-folder, no-signal, disk-full, save-failed; only for a failed one. */
    val error: String?,
    val sizeBytes: Long?,
    /** The video in the library once the scan has found it. */
    val itemId: Long?,
    val ruleId: Long?,
    /** Who scheduled the recording; null = the account no longer exists. */
    val userName: String?,
    /** At that time more channels are recorded than the provider allows at once. */
    val conflict: Boolean,
)

/** Series recording of all programmes of the channel with the same title. */
@Serializable
data class RecordingRuleResponse(
    val id: Long,
    val channelId: Long,
    val title: String,
    /** How many latest recordings to keep; null = all. */
    val keep: Int?,
    val userName: String?,
    /** Delete this many days after finishing; null = the server default, 0 = never. */
    val maxAgeDays: Int? = null,
    /** Delete this many days after watching; null = the server default, 0 = never. */
    val watchedAgeDays: Int? = null,
)

@Serializable
data class RecordingsResponse(
    /** The user may record and the recordings folder is set. */
    val allowed: Boolean,
    /** Channels that may be recorded from. */
    val channels: List<Long>,
    val recordings: List<RecordingResponse>,
    val rules: List<RecordingRuleResponse>,
)

/** Record the programme starting at [start]; without it the programme currently on the channel. */
@Serializable
data class RecordRequest(
    val channelId: Long,
    val start: String? = null,
    /** Record all programmes of the channel with this title. */
    val repeat: Boolean = false,
)

@Serializable
data class RecordingRuleRequest(
    val keep: Int? = null,
    /** Days after finishing; null = the server default, 0 = never. */
    val maxAgeDays: Int? = null,
    /** Days after watching; null = the server default, 0 = never. */
    val watchedAgeDays: Int? = null,
)

internal fun Recording.toResponse(conflict: Boolean) =
    RecordingResponse(
        id,
        stationId,
        stationName,
        programme.title,
        programme.subtitle,
        programme.episode,
        programme.description,
        start.toString(),
        stop.toString(),
        status.code,
        error,
        sizeBytes,
        itemId,
        ruleId,
        userName,
        conflict,
    )

/** Live TV recording settings; administrators only. */
@Serializable
data class RecordingSettingsDto(
    /** The recordings folder; null = recording disabled. */
    val folder: String?,
    /** Padding before the start and after the end of the programme. */
    val beforeMinutes: Int,
    val afterMinutes: Int,
    /** Below this free space nothing is recorded. */
    val minFreeGb: Int,
    /** Users allowed to record besides administrators. */
    val users: List<Long>,
    /** The library showing the recordings folder; read-only. */
    val library: String?,
    /** Default for all recordings: delete this many days after finishing; 0 = never. */
    val maxAgeDays: Int = 0,
    /** Default for all recordings: delete this many days after the owner watched them; 0 = never. */
    val watchedAgeDays: Int = 0,
)

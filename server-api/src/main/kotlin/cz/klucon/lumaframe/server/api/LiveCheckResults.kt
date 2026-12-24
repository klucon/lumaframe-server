/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.playback.ProbeResult
import cz.klucon.lumaframe.server.storage.LiveChannel

/**
 * Results of checking all sources. "Not broadcasting" is stored for an add-on only once at least one of its sources sends data.
 * When none broadcasts at all, it is more likely an add-on or connection error than the channels' state and the results are dropped.
 */
internal class LiveCheckResults(
    private val save: (LiveChannel, ProbeResult) -> Unit,
) {
    private val alive = mutableSetOf<String>()
    private val held = linkedMapOf<String, MutableList<Pair<LiveChannel, ProbeResult>>>()

    fun add(
        source: LiveChannel,
        result: ProbeResult,
    ) {
        if (result.status == DEAD && source.addonId !in alive) {
            held.getOrPut(source.addonId) { mutableListOf() } += source to result
        } else {
            alive += source.addonId
            held.remove(source.addonId)?.forEach { (s, r) -> save(s, r) }
            save(source, result)
        }
    }

    /** Stores the rest and returns the suspicious add-ons (ID → number of sources) whose results were not stored. */
    fun finish(): Map<String, Int> {
        val (suspicious, plausible) = held.entries.partition { it.value.size >= MIN_SOURCES }
        plausible.forEach { e -> e.value.forEach { (s, r) -> save(s, r) } }
        return suspicious.associate { it.key to it.value.size }.also { held.clear() }
    }

    companion object {
        const val DEAD = "dead"

        /** For an add-on with a few sources an outage of all of them may be real. */
        const val MIN_SOURCES = 5
    }
}

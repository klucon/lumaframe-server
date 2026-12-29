/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.storage.expired
import org.slf4j.LoggerFactory
import java.time.Instant

private val log = LoggerFactory.getLogger("cz.klucon.lumaframe.server.api.RecordingCleanup")

/** Deletes saved recordings (including files) past the age limits of their rule or the server defaults. */
fun LiveRecorder.expire(now: Instant = Instant.now()): Int {
    val options = settings.read()
    val expired = store.expired(now, options.maxAgeDays, options.watchedAgeDays)
    expired.forEach {
        log.info("Recording {} past its age limit, deleting", it.id)
        delete(it, file = true)
    }
    return expired.size
}

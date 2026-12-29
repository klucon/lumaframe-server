/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.storage.WebhookFeedQueries
import cz.klucon.lumaframe.server.storage.WebhookStore
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Webhooks: targets, sending and the event sources – playback from the players' reports, new library titles and
 * finished recordings from the database (checked every minute, only changes after the server started).
 */
class WebhookService(
    val store: WebhookStore,
    private val feed: WebhookFeedQueries,
    val dispatcher: WebhookDispatcher,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val log = LoggerFactory.getLogger(WebhookService::class.java)
    val playback = PlaybackEvents(dispatcher::emit, feed::item, clock)
    private var since: Instant = clock.instant()
    private val timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "lumaframe-webhook-feed").apply { isDaemon = true } }

    fun start() {
        since = clock.instant()
        timer.scheduleWithFixedDelay({ runCatching { playback.sweep() } }, SWEEP_SECONDS, SWEEP_SECONDS, TimeUnit.SECONDS)
        timer.scheduleWithFixedDelay(
            { runCatching { checkFeed() }.onFailure { log.warn("Webhook events from the library failed: {}", it.toString()) } },
            FEED_SECONDS,
            FEED_SECONDS,
            TimeUnit.SECONDS,
        )
    }

    fun stop() {
        timer.shutdownNow()
        dispatcher.stop()
    }

    /** New titles (one event with a count) and finished recordings since the last check. */
    internal fun checkFeed(until: Instant = clock.instant()) {
        val from = since
        val (count, items) = feed.added(from, until, ITEMS_IN_EVENT)
        if (count > 0) {
            dispatcher.emit(
                WebhookEvents.ITEMS_ADDED,
                buildJsonObject {
                    put("count", count)
                    put("items", JsonArray(items.map { it.toJson() }))
                },
            )
        }
        feed.recordings(from).filter { !it.finishedAt.isAfter(until) }.forEach { r ->
            dispatcher.emit(
                WebhookEvents.RECORDING_FINISHED,
                buildJsonObject {
                    put("id", r.id)
                    put("title", r.title)
                    put("station", r.station)
                    put("complete", r.status == "done")
                    put("finishedAt", r.finishedAt.toString())
                },
            )
        }
        since = until
    }

    private companion object {
        const val SWEEP_SECONDS = 15L
        const val FEED_SECONDS = 60L
        const val ITEMS_IN_EVENT = 20
    }
}

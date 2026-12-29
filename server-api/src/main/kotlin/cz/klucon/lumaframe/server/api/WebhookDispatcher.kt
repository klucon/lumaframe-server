/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.storage.Webhook
import cz.klucon.lumaframe.server.storage.WebhookStore
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Webhook events. */
object WebhookEvents {
    const val PLAYBACK_STARTED = "playback.started"
    const val PLAYBACK_PAUSED = "playback.paused"
    const val PLAYBACK_RESUMED = "playback.resumed"
    const val PLAYBACK_STOPPED = "playback.stopped"
    const val ITEMS_ADDED = "library.items-added"
    const val RECORDING_FINISHED = "recording.finished"
    const val TEST = "test"

    val ALL = listOf(PLAYBACK_STARTED, PLAYBACK_PAUSED, PLAYBACK_RESUMED, PLAYBACK_STOPPED, ITEMS_ADDED, RECORDING_FINISHED)
}

/**
 * Sends events to the webhook targets: JSON `{event, id, timestamp, server, data}` by POST, signed with the target's
 * secret (`X-Lumaframe-Signature: sha256=HMAC(secret, "<timestamp>.<body>")`). A failed delivery is retried once after
 * [retryMillis]; the result of the last delivery is shown in the admin.
 */
class WebhookDispatcher(
    private val store: WebhookStore,
    private val server: () -> String = { "Lumaframe" },
    private val clock: Clock = Clock.systemUTC(),
    private val retryMillis: Long = RETRY_MILLIS,
    private val client: HttpClient =
        HttpClient
            .newBuilder()
            // Plain HTTP/1.1: over http:// the default HTTP/2 client asks for an h2c upgrade (Upgrade: h2c with the POST body),
            // which some receivers (home automation, small web frameworks, proxies) answer with an error.
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(TIMEOUT_SECONDS))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build(),
) {
    private val log = LoggerFactory.getLogger(WebhookDispatcher::class.java)
    private val worker =
        Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "lumaframe-webhooks").apply { isDaemon = true } }

    /** Queues [event] for every enabled target that subscribes to it. */
    fun emit(
        event: String,
        data: JsonObject,
    ) {
        val hooks = runCatching { store.list() }.getOrDefault(emptyList()).filter { it.enabled && event in it.events }
        if (hooks.isEmpty()) return
        val body = payload(event, data)
        hooks.forEach { hook -> worker.execute { deliver(hook, event, body, retry = true) } }
    }

    /** Sends a test event right away; returns (HTTP status, error). */
    fun test(hook: Webhook): Pair<Int?, String?> {
        val body = payload(WebhookEvents.TEST, buildJsonObject { put("message", "Test from Lumaframe Server") })
        return send(hook, WebhookEvents.TEST, body).also { (status, error) -> runCatching { store.delivered(hook.id, status, error) } }
    }

    fun stop() {
        worker.shutdownNow()
    }

    private fun deliver(
        hook: Webhook,
        event: String,
        body: String,
        retry: Boolean,
    ) {
        val (status, error) = send(hook, event, body)
        if (error != null && retry) {
            worker.schedule({ deliver(hook, event, body, retry = false) }, retryMillis, TimeUnit.MILLISECONDS)
        } else {
            if (error != null) log.warn("Webhook {} ({}) failed: {}", hook.name, event, error)
            runCatching { store.delivered(hook.id, status, error) }
        }
    }

    private fun send(
        hook: Webhook,
        event: String,
        body: String,
    ): Pair<Int?, String?> {
        val timestamp = clock.instant().epochSecond.toString()
        return try {
            val request =
                HttpRequest
                    .newBuilder(URI.create(hook.url))
                    .timeout(Duration.ofSeconds(TIMEOUT_SECONDS))
                    .header("Content-Type", "application/json")
                    .header("User-Agent", "Lumaframe-Server")
                    .header("X-Lumaframe-Event", event)
                    .header("X-Lumaframe-Timestamp", timestamp)
                    .header("X-Lumaframe-Signature", signature(hook.secret, timestamp, body))
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build()
            val status = client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()
            status to (if (status in OK_STATUS) null else "HTTP $status")
        } catch (e: java.io.IOException) {
            null to (e.message ?: e.javaClass.simpleName)
        } catch (e: IllegalArgumentException) {
            null to (e.message ?: "Invalid address")
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            null to "Interrupted"
        }
    }

    private fun payload(
        event: String,
        data: JsonObject,
    ): String =
        buildJsonObject {
            put("event", event)
            put("id", UUID.randomUUID().toString())
            put("timestamp", clock.instant().toString())
            put("server", server())
            put("data", data)
        }.toString()

    companion object {
        private const val TIMEOUT_SECONDS = 10L
        private const val RETRY_MILLIS = 5_000L
        private val OK_STATUS = 200..299

        /** `sha256=<hex HMAC-SHA256 of "<timestamp>.<body>">` – the receiver checks it with the shared secret. */
        fun signature(
            secret: String,
            timestamp: String,
            body: String,
        ): String {
            val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(secret.toByteArray(), "HmacSHA256")) }
            return "sha256=" + mac.doFinal("$timestamp.$body".toByteArray()).joinToString("") { "%02x".format(it) }
        }
    }
}

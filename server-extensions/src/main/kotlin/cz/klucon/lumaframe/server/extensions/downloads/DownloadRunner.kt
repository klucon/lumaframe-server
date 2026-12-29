/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.downloads

import cz.klucon.lumaframe.server.extensions.ExtensionPoint
import cz.klucon.lumaframe.server.extensions.ExtensionRegistry
import cz.klucon.lumaframe.server.extensions.ItemsSpec
import cz.klucon.lumaframe.server.extensions.SettingType
import cz.klucon.lumaframe.server.extensions.external.AddonProviderFailure
import cz.klucon.lumaframe.server.storage.AddonItem
import cz.klucon.lumaframe.server.storage.AddonItemResult
import cz.klucon.lumaframe.server.storage.AddonItemStore
import cz.klucon.lumaframe.server.storage.TaskProgress
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/** The result of one item with its name (notifications). */
data class DownloadedItem(
    val id: Long,
    val title: String?,
    val result: AddonItemResult,
)

/** Summary of one run of the download task. */
data class DownloadSummary(
    val items: Int,
    val downloaded: Int,
    val failed: Int,
)

/**
 * The download task: walks the enabled download add-ons, picks items whose check interval has elapsed
 * and hands them to the add-on (`download-start`). Then it asks for the status (`download-status`), reports progress in Tasks and
 * writes the results to the items. Folders with new files are handed over for scanning. During the run it keeps the same set of
 * writable folders for the add-on, so editing items does not restart the add-on in the middle of a download.
 */
class DownloadRunner(
    private val registry: ExtensionRegistry,
    private val items: DownloadItems,
    private val store: AddonItemStore,
    private val onDownloaded: (List<String>) -> Unit,
    private val now: () -> Instant = Instant::now,
    private val sleep: (Long) -> Unit = Thread::sleep,
    private val pollMillis: Long = POLL_MILLIS,
    /** Results of one add-on after the run ends: (add-on id, add-on name, items). */
    private val onResults: (String, String, List<DownloadedItem>) -> Unit = { _, _, _ -> },
) {
    private val log = LoggerFactory.getLogger(DownloadRunner::class.java)
    private val active = ConcurrentHashMap<String, List<String>>()

    /** Writable folders the runner gets (frozen during downloads). */
    fun folders(extensionId: String): List<String> = active[extensionId] ?: items.folders(extensionId)

    fun run(progress: TaskProgress): DownloadSummary {
        val start = now()
        val jobs =
            registry
                .list()
                .filter { it.enabled && ExtensionPoint.DOWNLOADS in it.manifest.points }
                .mapNotNull { view -> items.spec(view.manifest.id)?.let { view.manifest.id to it } }
                .map { (id, spec) -> Triple(id, spec, store.list(id).filter { it.enabled && due(it, spec, start) }) }
                .filter { it.third.isNotEmpty() }
        return jobs.fold(DownloadSummary(0, 0, 0)) { sum, (id, spec, due) ->
            val r = runExtension(id, spec, due, start, progress)
            DownloadSummary(sum.items + r.items, sum.downloaded + r.downloaded, sum.failed + r.failed)
        }
    }

    private fun due(
        item: AddonItem,
        spec: ItemsSpec,
        at: Instant,
    ): Boolean {
        val hours = spec.intervalKey?.let { item.values[it]?.toLongOrNull() }?.coerceIn(1, MAX_INTERVAL_HOURS) ?: DEFAULT_HOURS
        val last = item.lastRun ?: return true
        return !last.plus(Duration.ofHours(hours)).minusSeconds(SLACK_SECONDS).isAfter(at)
    }

    private fun runExtension(
        id: String,
        spec: ItemsSpec,
        due: List<AddonItem>,
        start: Instant,
        progress: TaskProgress,
    ): DownloadSummary {
        active[id] = items.folders(id)
        val results =
            try {
                download(id, spec, due, progress)
            } catch (e: AddonProviderFailure) {
                due.associate { it.id to AddonItemResult(false, e.code, 0) }
            } catch (e: java.io.IOException) {
                log.warn("Download by add-on {} failed: {}", id, e.toString())
                due.associate { it.id to AddonItemResult(false, "addon-transport", 0) }
            } finally {
                active.remove(id)
            }
        val finished = due.map { DownloadedItem(it.id, it.values[spec.titleKey], results[it.id] ?: AddonItemResult(false, "no-result", 0)) }
        finished.forEach { store.finished(it.id, start, it.result) }
        runCatching {
            onResults(
                id,
                registry
                    .list()
                    .firstOrNull { it.manifest.id == id }
                    ?.manifest
                    ?.name ?: id,
                finished,
            )
        }.onFailure { log.warn("Could not save the download notice of add-on {}: {}", id, it.message) }
        val folderKeys = spec.settings.filter { it.type == SettingType.FOLDER }.map { it.key }
        val changed = due.filter { (results[it.id]?.count ?: 0) > 0 }.flatMap { item -> folderKeys.mapNotNull { item.values[it] } }
        if (changed.isNotEmpty()) runCatching { onDownloaded(changed.distinct()) }
        return DownloadSummary(due.size, results.values.sumOf { it.count }, results.values.count { !it.ok })
    }

    private fun download(
        id: String,
        spec: ItemsSpec,
        due: List<AddonItem>,
        progress: TaskProgress,
    ): Map<Long, AddonItemResult> {
        val body = JsonObject(mapOf("items" to JsonArray(due.map { item -> itemJson(item, spec) })))
        registry.invokeExternal(id, "download-start", body) ?: return emptyMap()
        val deadline = now().plus(Duration.ofHours(MAX_RUN_HOURS))
        var status = JsonObject(emptyMap())
        var stopped = false
        // The add-on is stopped even on interruption or a failed status request – otherwise it would keep downloading unattended.
        try {
            do {
                sleep(pollMillis)
                status = registry.invokeExternal(id, "download-status", JsonObject(emptyMap())) as? JsonObject ?: break
                progress.report(status.int("done") ?: 0, status.int("total") ?: due.size)
            } while (status.bool("running") == true && now().isBefore(deadline))
            stopped = status.bool("running") == false
        } finally {
            if (!stopped) runCatching { registry.invokeExternal(id, "download-stop", JsonObject(emptyMap())) }
        }
        return (status["items"] as? JsonArray)
            .orEmpty()
            .filterIsInstance<JsonObject>()
            .mapNotNull { r ->
                r.text("id")?.toLongOrNull()?.let {
                    it to AddonItemResult(r.text("state") == "ok", r.text("message")?.take(MAX_MESSAGE), r.int("downloaded") ?: 0)
                }
            }.toMap()
    }

    private fun itemJson(
        item: AddonItem,
        spec: ItemsSpec,
    ): JsonObject {
        val defaults = spec.settings.mapNotNull { s -> s.default?.let { s.key to it } }.toMap()
        val values = (defaults + item.values).filterKeys { key -> spec.settings.any { it.key == key } }
        return JsonObject(
            mapOf("id" to JsonPrimitive(item.id.toString()), "values" to JsonObject(values.mapValues { JsonPrimitive(it.value) })),
        )
    }

    private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.int(key: String) = (this[key] as? JsonPrimitive)?.intOrNull

    private fun JsonObject.bool(key: String) = (this[key] as? JsonPrimitive)?.booleanOrNull

    private companion object {
        const val POLL_MILLIS = 5_000L
        const val MAX_RUN_HOURS = 12L
        const val DEFAULT_HOURS = 24L
        const val MAX_INTERVAL_HOURS = 24L * 30
        const val SLACK_SECONDS = 300L
        const val MAX_MESSAGE = 300
    }
}

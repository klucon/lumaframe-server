/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions

import cz.klucon.lumaframe.server.domain.Library
import cz.klucon.lumaframe.server.storage.EventText
import cz.klucon.lumaframe.server.storage.ImageCandidate
import cz.klucon.lumaframe.server.storage.RemoteImageStore
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Images from add-ons: for items without their own image (neither in the folder nor embedded in the file) an enabled provider
 * finds one. Runs in the background after a scan, after an add-on is enabled and once every 6 hours; stores images in
 * `/cache/remote-images`, writes nothing to the media folders.
 */
class RemoteImages(
    private val registry: ExtensionRegistry,
    private val store: RemoteImageStore,
    private val libraries: () -> List<Library>,
    /** Does the index path have a real image? (a reference to an embedded cover may not) */
    private val hasImage: (String) -> Boolean,
    cacheDir: Path,
) {
    private val log = LoggerFactory.getLogger(RemoteImages::class.java)
    private val dir = cacheDir.resolve("remote-images")
    private val wake = Semaphore(0)

    @Volatile private var running = false

    fun start() {
        running = true
        registry.onChanged = { id ->
            store.forgetMisses(id)
            wake()
        }
        Thread(::loop, "remote-images")
            .apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }.start()
    }

    fun wake() = wake.release()

    private fun loop() {
        while (running) {
            runCatching { runOnce() }.onFailure { log.warn("Add-on images failed: {}", it.toString()) }
            wake.tryAcquire(INTERVAL_HOURS, TimeUnit.HOURS)
            wake.drainPermits()
        }
    }

    /**
     * One pass through all libraries; returns the number of images found. A provider that fails (outage,
     * overload, refused connection) is not called again until the end of the pass – the next attempt is at the next run.
     */
    fun runOnce(): Int {
        val down = mutableSetOf<String>()
        return libraries().sumOf { library ->
            val providers = registry.active(ImageProvider::class.java, library)
            if (providers.isEmpty()) 0 else fill(library, providers, down)
        }
    }

    private fun fill(
        library: Library,
        providers: List<Pair<ImageProvider, ExtensionContext>>,
        down: MutableSet<String>,
    ): Int {
        var found = 0
        for (candidate in store.candidates(library.id, WANTED, BATCH)) {
            if (providers.all { it.first.manifest.id in down }) break
            val missing = candidate.missing.filterValues { it?.let(hasImage) != true }.keys
            if (missing.isNotEmpty()) found += fillItem(candidate, missing, providers, down)
        }
        if (found > 0) log.info("Add-on images: library {}, found {}", library.name, found)
        return found
    }

    /** Fills in the item's missing image kinds from the first provider that has them; returns the number stored. */
    private fun fillItem(
        candidate: ImageCandidate,
        missing: Set<String>,
        providers: List<Pair<ImageProvider, ExtensionContext>>,
        down: MutableSet<String>,
    ): Int {
        val left = missing.toMutableSet()
        var failed = false
        var saved = 0
        val request = ImageRequest(candidate.kind, candidate.title, candidate.year, candidate.creator, candidate.ids)
        for ((provider, context) in providers) {
            val id = provider.manifest.id
            failed = failed || id in down
            if (left.isEmpty() || id in down) continue
            val images =
                registry.call(provider, EventText.of("addon.op.images", "Images: {title}", "title" to candidate.title)) {
                    provider.images(request, context)
                }
            if (images == null) {
                failed = true
                down += id // the error is already in the add-on log
            } else {
                saved += save(provider, context, images, left, candidate)
            }
        }
        // A provider error (outage, overload) is not remembered as "not found" – it is retried at the next run.
        if (!failed) {
            left.forEach {
                store.save(
                    candidate.itemId,
                    it,
                    providers
                        .first()
                        .first.manifest.id,
                    null,
                )
            }
        }
        return saved
    }

    /** Downloads and stores the missing kinds the provider has; removes them from [left]. */
    private fun save(
        provider: ImageProvider,
        context: ExtensionContext,
        images: List<RemoteImage>,
        left: MutableSet<String>,
        candidate: ImageCandidate,
    ): Int {
        var saved = 0
        for (kind in left.toList()) {
            val path = download(provider, context, images, kind, candidate) ?: continue
            store.save(candidate.itemId, kind, provider.manifest.id, path)
            left -= kind
            saved++
        }
        return saved
    }

    /** The first image of kind [kind] that downloads successfully. */
    private fun download(
        provider: ImageProvider,
        context: ExtensionContext,
        images: List<RemoteImage>,
        kind: String,
        candidate: ImageCandidate,
    ): String? =
        images.filter { it.kind == kind }.firstNotNullOfOrNull { image ->
            registry.call(provider, EventText.of("addon.op.image-download", "Download: {title}", "title" to candidate.title)) {
                download(context, image, candidate.itemId)
            }
        }

    private fun download(
        context: ExtensionContext,
        image: RemoteImage,
        itemId: Long,
    ): String? {
        val r = context.http.get(image.url)
        val ext =
            when {
                r.status != OK -> null
                r.contentType?.startsWith("image/jpeg") == true -> "jpg"
                r.contentType?.startsWith("image/png") == true -> "png"
                r.contentType?.startsWith("image/webp") == true -> "webp"
                else -> null
            } ?: return null
        Files.createDirectories(dir)
        val target = dir.resolve("$itemId-${image.kind}.$ext")
        val tmp = dir.resolve("$itemId-${image.kind}.tmp")
        Files.write(tmp, r.body)
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        return target.toString()
    }

    private companion object {
        /** Item kind → image kinds an add-on can fill in. */
        val WANTED =
            mapOf(
                "album" to listOf("poster"),
                "audiobook" to listOf("poster"),
                "movie" to listOf("poster", "fanart", "logo"),
                "series" to listOf("poster", "fanart", "logo"),
            )
        const val BATCH = 500
        const val OK = 200

        /** A safeguard; the regular pass is started by the task scheduler through [wake]. */
        const val INTERVAL_HOURS = 168L
    }
}

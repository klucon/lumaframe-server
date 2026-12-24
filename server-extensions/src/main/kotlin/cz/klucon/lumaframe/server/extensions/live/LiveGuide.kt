/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.live

import cz.klucon.lumaframe.server.extensions.external.AddonProviderFailure
import cz.klucon.lumaframe.server.storage.LiveGuideStore
import cz.klucon.lumaframe.server.storage.LiveProgramme
import org.slf4j.LoggerFactory
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.zip.GZIPInputStream
import javax.xml.stream.XMLStreamException

/**
 * Live TV guide: the server downloads the add-on's XMLTV (only from a confirmed server address), streams out the programmes
 * of displayed channels and stores a window from [PAST] back to [AHEAD] ahead. Refreshed by the task scheduler
 * (default every [EVERY_HOURS] h) and on request.
 */
class LiveGuide(
    private val live: LiveTvService,
    val store: LiveGuideStore,
    cacheDir: Path,
    /** Guide source channels for manual selection in the admin. */
    val channels: cz.klucon.lumaframe.server.storage.LiveGuideChannelStore,
) {
    private val log = LoggerFactory.getLogger(LiveGuide::class.java)
    private val dir = cacheDir.resolve("live-guide")
    private val client =
        HttpClient
            .newBuilder()
            .connectTimeout(Duration.ofSeconds(CONNECT_SECONDS))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build()

    /**
     * Refreshes the guide from the sources of all add-ons (scheduled task); returns the number of programmes. Stores the guide of all
     * source channels (a channel gets it by the EPG ID from the playlist, or by a manually selected channel) and the channel list for
     * manual selection in the admin. A channel with several sources takes the guide from the first.
     */
    @Synchronized
    fun refreshAll(onProgress: (Int, Int) -> Unit = { _, _ -> }): Int {
        val addons = live.addons()
        val urls =
            addons
                .flatMap { addon ->
                    runCatching { live.guideSources(addon.id) }
                        .onFailure { log.warn("Guide sources ({}) are not available: {}", addon.id, it.javaClass.simpleName) }
                        .getOrDefault(emptyList())
                }.distinct()
        val now = Instant.now()
        // Guide directly from the add-on (the `guide` action) – without an XMLTV file.
        val own =
            addons.filter { live.ownGuide(it.id) }.map { addon ->
                {
                    runCatching { live.guide(addon.id, now.minus(PAST), now.plus(AHEAD)) }
                        .onFailure { log.warn("Could not load the live TV guide ({}): {}", addon.id, it.javaClass.simpleName) }
                        .getOrDefault(emptyList<LiveProgramme>() to emptyMap())
                }
            }
        if (urls.isNotEmpty()) Files.createDirectories(dir)
        val byChannel = linkedMapOf<String, List<LiveProgramme>>()
        val names = linkedMapOf<String, Pair<String, Int>>()
        val total = urls.size + own.size

        fun add(
            index: Int,
            programmes: List<LiveProgramme>,
            channels: Map<String, String>,
        ) {
            channels.forEach { (id, name) -> names.putIfAbsent(id, name to index + 1) }
            programmes.groupBy { it.epgId }.forEach { (id, list) -> byChannel.putIfAbsent(id, list) }
        }
        var failed = 0
        urls.forEachIndexed { index, url ->
            onProgress(index, total)
            runCatching { read(url, now) }
                .onSuccess { (programmes, channels) -> add(index, programmes, channels) }
                .onFailure { failed++ }
                .onFailure { log.warn("Could not load the live TV guide from source {}: {}", index + 1, it.javaClass.simpleName) }
        }
        own.forEachIndexed { i, load ->
            onProgress(urls.size + i, total)
            val (programmes, channels) = load()
            add(urls.size + i, Xmltv.withoutOverlaps(programmes), channels)
        }
        // A temporary outage of all sources must not delete the guide or the channel list.
        if (byChannel.isEmpty() && (urls.isEmpty() || failed == urls.size)) return 0
        val programmes = byChannel.values.flatten()
        store.replace(byChannel.keys, programmes, now.minus(PAST))
        // The channel list for manual assignment is replaced only from a complete load –
        // otherwise channels of an unavailable source would vanish.
        if (failed == 0) channels.replace(names) else log.warn("Guide channel list kept: {} sources unavailable", failed)
        log.info("Live TV guide: {} programmes, {} channels from {} sources", programmes.size, names.size, total)
        return programmes.size
    }

    /** Refreshes the guide (on request at the add-on) – the guide sources of all add-ons. */
    fun refresh(
        @Suppress("UNUSED_PARAMETER") addonId: String,
    ): Int = refreshAll()

    /** Programmes and channels (ID → name) of one guide source. */
    private fun read(
        url: String,
        now: Instant,
    ): Pair<List<LiveProgramme>, Map<String, String>> {
        val file = Files.createTempFile(dir, "xmltv", ".xml")
        try {
            if (url.startsWith("/")) {
                Files.copy(Path.of(url), file, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            } else {
                download(url, file)
            }
            return try {
                val programmes = open(file).use { Xmltv.programmes(it, { id, _ -> setOf(id) }, now.minus(PAST), now.plus(AHEAD)) }
                val channels = open(file).use { Xmltv.channels(it) }
                programmes to channels
            } catch (_: XMLStreamException) {
                throw AddonProviderFailure("guide-invalid")
            } catch (_: IOException) {
                throw AddonProviderFailure("guide-invalid")
            }
        } finally {
            Files.deleteIfExists(file)
        }
    }

    /** The guide is often gzipped (`guide.xml.gz` for M3U playlists) – it is unpacked according to the file header. */
    private fun open(file: Path): InputStream {
        val input = BufferedInputStream(Files.newInputStream(file))
        input.mark(2)
        val gzip = input.read() == GZIP_1 && input.read() == GZIP_2
        input.reset()
        // The unpacked guide has a ceiling – a forged "gzip bomb" fills neither the disk nor memory.
        return if (gzip) LimitedInput(GZIPInputStream(input), MAX_UNPACKED) else input
    }

    private class LimitedInput(
        source: InputStream,
        private val limit: Long,
    ) : java.io.FilterInputStream(source) {
        private var count = 0L

        override fun read(): Int = super.read().also { if (it >= 0) counted(1) }

        override fun read(
            b: ByteArray,
            off: Int,
            len: Int,
        ): Int = super.read(b, off, len).also { if (it > 0) counted(it.toLong()) }

        private fun counted(n: Long) {
            count += n
            if (count > limit) throw IOException("The guide is too large when unpacked")
        }
    }

    // The address contains credentials – it never gets into exceptions or the log.
    private fun download(
        url: String,
        file: Path,
    ) {
        val request =
            HttpRequest
                .newBuilder(URI.create(url))
                .timeout(Duration.ofMinutes(DOWNLOAD_MINUTES))
                .header("User-Agent", "Lumaframe")
                .build()
        val response =
            try {
                client.send(request, HttpResponse.BodyHandlers.ofInputStream())
            } catch (_: IOException) {
                throw IOException("The guide could not be downloaded")
            }
        response.body().use { body ->
            if (response.statusCode() != HTTP_OK) throw IOException("Program: HTTP ${response.statusCode()}")
            copyLimited(body, file)
        }
    }

    private fun copyLimited(
        body: java.io.InputStream,
        file: Path,
    ) = Files.newOutputStream(file).use { out ->
        val buffer = ByteArray(BUFFER)
        var total = 0L
        while (true) {
            val n = body.read(buffer)
            if (n < 0) break
            total += n
            if (total > MAX_BYTES) throw IOException("The guide is too large")
            out.write(buffer, 0, n)
        }
    }

    private companion object {
        val PAST: Duration = Duration.ofHours(12)
        val AHEAD: Duration = Duration.ofDays(4)
        const val EVERY_HOURS = 6L
        const val CONNECT_SECONDS = 10L
        const val DOWNLOAD_MINUTES = 10L
        const val HTTP_OK = 200
        const val BUFFER = 64 * 1024
        const val MAX_BYTES = 600L * 1024 * 1024
        const val GZIP_1 = 0x1f
        const val GZIP_2 = 0x8b
        const val MAX_UNPACKED = 2L * 1024 * 1024 * 1024
    }
}

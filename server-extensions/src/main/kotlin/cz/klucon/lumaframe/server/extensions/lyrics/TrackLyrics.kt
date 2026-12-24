/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.lyrics

import cz.klucon.lumaframe.server.extensions.ExtensionRegistry
import cz.klucon.lumaframe.server.extensions.LyricsProvider
import cz.klucon.lumaframe.server.extensions.LyricsRequest
import cz.klucon.lumaframe.server.platform.ProcessOutput
import cz.klucon.lumaframe.server.storage.EventText
import cz.klucon.lumaframe.server.storage.LyricsStore
import cz.klucon.lumaframe.server.storage.LyricsTrack
import cz.klucon.lumaframe.server.storage.StoredLyrics
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.Path
import java.util.Optional

/** Song lyrics for the client: lines with times (synchronised) and plain text. */
data class TrackLyricsResult(
    /** lrc | txt | tags | add-on ID */
    val source: String,
    val synced: Boolean,
    val lines: List<LyricsLine>,
    val text: String,
    val url: String?,
)

/**
 * Song lyrics: first a local `.lrc` / `.txt` next to the track, then the text in the file tags, finally enabled
 * lyrics add-ons (LRCLIB). The add-on result is stored; "not found" is retried after 30 days. Nothing is written to the folders.
 */
class TrackLyrics(
    private val registry: ExtensionRegistry,
    private val store: LyricsStore,
    private val ffprobe: String?,
) {
    private val json = Json { ignoreUnknownKeys = true }

    fun track(fileId: Long): LyricsTrack? = store.track(fileId)

    fun lyrics(track: LyricsTrack): TrackLyricsResult? = local(Path.of(track.path)) ?: tags(track.path) ?: remote(track)

    private fun local(path: Path): TrackLyricsResult? {
        val base = path.fileName.toString().substringBeforeLast('.')
        val dir = path.parent ?: return null
        return listOf("lrc", "txt").firstNotNullOfOrNull { ext ->
            listOf(ext, ext.uppercase())
                .map { dir.resolve("$base.$it") }
                .firstOrNull { Files.isRegularFile(it) && Files.size(it) <= MAX_BYTES }
                ?.let { result(ext, decode(Files.readAllBytes(it)), null) }
        }
    }

    /** Text in the file tags (LYRICS, UNSYNCEDLYRICS, lyrics-eng …) through ffprobe. */
    private fun tags(path: String): TrackLyricsResult? {
        val out = ffprobe?.let { probe -> runCatching { probeTags(probe, path) }.getOrNull() }
        val tags =
            out?.let {
                runCatching {
                    json
                        .parseToJsonElement(
                            it,
                        ).jsonObject["format"]
                        ?.jsonObject
                        ?.get("tags") as? JsonObject
                }.getOrNull()
            }
        val text =
            tags
                ?.entries
                ?.firstOrNull { (key, value) -> "lyrics" in key.lowercase() && value.jsonPrimitive.contentOrNull?.isNotBlank() == true }
                ?.value
                ?.jsonPrimitive
                ?.contentOrNull
        return text?.let { result("tags", it, null) }
    }

    private fun probeTags(
        probe: String,
        path: String,
    ): String {
        val p =
            ProcessBuilder(probe, "-v", "quiet", "-print_format", "json", "-show_entries", "format_tags", path)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
        return ProcessOutput.read(p, PROBE_SECONDS, MAX_BYTES.toInt()).text()
    }

    private fun remote(track: LyricsTrack): TrackLyricsResult? {
        val cached = store.cached(track.fileId)
        val providers = registry.active(LyricsProvider::class.java, null)
        return when {
            cached?.source != null -> result(cached.source.orEmpty(), cached.content.orEmpty(), cached.url)
            (cached != null && cached.fresh) || providers.isEmpty() -> null
            else -> ask(track, providers)
        }
    }

    private fun ask(
        track: LyricsTrack,
        providers: List<Pair<LyricsProvider, cz.klucon.lumaframe.server.extensions.ExtensionContext>>,
    ): TrackLyricsResult? {
        val request = LyricsRequest(track.artist, track.title, track.album, track.durationMs?.let { (it / MS).toInt() })
        var failed = false
        for ((provider, context) in providers) {
            val answer =
                registry.call(provider, EventText.of("addon.op.lyrics", "Lyrics: {title}", "title" to track.title)) {
                    Optional.ofNullable(provider.lyrics(request, context))
                }
            val found = answer?.orElse(null)?.takeIf { it.content.isNotBlank() }
            if (answer == null) failed = true
            if (found != null) {
                val id = provider.manifest.id
                store.save(track.fileId, StoredLyrics(id, found.synced, found.content, found.url, true))
                return result(id, found.content, found.url)
            }
        }
        // An outage is not remembered as "not found" – it is retried at the next display.
        if (!failed) store.save(track.fileId, StoredLyrics(null, false, null, null, true))
        return null
    }

    private fun result(
        source: String,
        content: String,
        url: String?,
    ): TrackLyricsResult? {
        val synced = Lrc.isSynced(content)
        val lines = if (synced) Lrc.parse(content) else emptyList()
        val text = Lrc.plain(content)
        return if (text.isBlank()) null else TrackLyricsResult(source, synced, lines, text, url)
    }

    private fun decode(bytes: ByteArray): String {
        val utf8 =
            runCatching {
                Charsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString()
            }.getOrElse { if (it is CharacterCodingException) null else throw it }
        return (utf8 ?: String(bytes, Charset.forName("windows-1250"))).removePrefix("\uFEFF")
    }

    private companion object {
        const val MAX_BYTES = 512L * 1024
        const val PROBE_SECONDS = 10L
        const val MS = 1000
    }
}

/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.live

import cz.klucon.lumaframe.server.extensions.ExtensionPoint
import cz.klucon.lumaframe.server.extensions.ExtensionRegistry
import cz.klucon.lumaframe.server.extensions.ServerOptions
import cz.klucon.lumaframe.server.extensions.external.AddonEndpoint
import cz.klucon.lumaframe.server.extensions.external.AddonProviderFailure
import cz.klucon.lumaframe.server.storage.EventText
import cz.klucon.lumaframe.server.storage.LiveAudio
import cz.klucon.lumaframe.server.storage.LiveChannel
import cz.klucon.lumaframe.server.storage.LiveChannelSource
import cz.klucon.lumaframe.server.storage.LiveProgramme
import cz.klucon.lumaframe.server.storage.LiveRenumbering
import cz.klucon.lumaframe.server.storage.LiveTvStore
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/** A channel stream for the server (the address contains credentials – never to the client or the log). */
class LiveSource(
    val url: String,
    val maxConnections: Int?,
    /** The User-Agent the provider requires (some CDNs refuse FFmpeg's default); null = default. */
    val userAgent: String? = null,
    /** ts / hls / dash (DASH only when the client asked for it and the add-on offered it). */
    val protocol: String = "hls",
)

/** A live TV add-on (id, name). */
data class LiveAddon(
    val id: String,
    val name: String,
)

/**
 * Live TV: categories and channels from enabled add-ons with the `live-tv` point. Channels are synchronised only
 * in categories the administrator enabled (providers often have tens of thousands of channels).
 */
class LiveTvService(
    private val registry: ExtensionRegistry,
    val store: LiveTvStore,
) {
    /**
     * Enabled live TV add-ons; [installed] = disabled ones too (provider swap – the old one is often disabled).
     * [radio] = the internet radio add-ons instead (the Radio library); live TV never sees them.
     */
    fun addons(
        installed: Boolean = false,
        radio: Boolean = false,
    ): List<LiveAddon> =
        registry.liveAddons(installed).filter { it.manifest.radio == radio }.map { LiveAddon(it.manifest.id, it.manifest.name) }

    // The add-on's own administration (categories, channel sync) serves live TV and radio add-ons alike.
    private fun addon(id: String): String =
        requireNotNull(registry.liveAddons(false).firstOrNull { it.manifest.id == id }) { "The live TV add-on is not allowed" }.manifest.id

    /** Loads the category list from the provider; returns their count. */
    fun syncCategories(addonId: String): Int {
        val id = addon(addonId)
        val result = registry.invokeExternal(id, "categories", JsonObject(emptyMap())) as? JsonArray ?: invalid()
        val categories =
            result.mapNotNull { entry ->
                val o = entry as? JsonObject
                val categoryId = o?.text("id")?.takeIf { it.length in 1..MAX_ID }
                val name = o?.text("name")?.trim()?.take(MAX_NAME)
                if (categoryId == null || name.isNullOrEmpty()) null else categoryId to name
            }
        store.renumber(id, categories)?.let { registry.note(id, renumberedText(it), error = true) }
        store.upsertCategories(id, categories)
        return categories.size
    }

    /** A message for the administrator in the add-on log. */
    private fun renumberedText(change: LiveRenumbering): EventText =
        if (change.lost.isEmpty()) {
            EventText.of(
                "live.renumbered",
                "Live TV: the provider renumbered categories. Enabled ones carried over: {kept}. Reload the channels.",
                "kept" to change.kept.size,
            )
        } else {
            EventText.of(
                "live.renumbered-lost",
                "Live TV: the provider renumbered categories. Enabled ones carried over: {kept}. Disabled because they no longer " +
                    "exist: {lost}. Enable the categories again and reload the channels.",
                "kept" to change.kept.size,
                "lost" to change.lost.take(MAX_LOST).joinToString(", ") + if (change.lost.size > MAX_LOST) " …" else "",
            )
        }

    /** Channels of enabled categories; missing ones are marked. Returns the number of channels. */
    fun syncChannels(addonId: String): Int {
        val id = addon(addonId)
        // Database time, not JVM time: seen_at is filled by now() in PostgreSQL and a clock skew would mark fresh channels as missing.
        val started = store.databaseNow()
        val categories = store.enabledCategories(id)
        var count = 0
        categories.forEach { category ->
            var offset = 0
            do {
                val page =
                    registry.invokeExternal(id, "channels", request("categoryId" to category, "offset" to offset, "limit" to PAGE))
                        as? JsonObject ?: invalid()
                val items = (page["items"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.source(category) }
                store.upsertChannels(id, items)
                count += items.size
                offset += PAGE
                val total = (page["total"] as? JsonPrimitive)?.intOrNull ?: 0
            } while (offset < total.coerceAtMost(MAX_PER_CATEGORY) && items.isNotEmpty())
        }
        if (categories.isNotEmpty()) store.markMissing(id, categories, started)
        return count
    }

    /** The last connection limit the add-on gave with a stream. */
    private val limits = ConcurrentHashMap<String, Int>()

    /** How many of the add-on's channels may run at once: the administrator's option, otherwise the add-on's last value; null = unknown. */
    fun connectionLimit(addonId: String): Int? =
        registry.serverOption(addonId, ServerOptions.LIVE_CONNECTIONS)?.toIntOrNull()?.takeIf { it > 0 } ?: limits[addonId]

    /** The add-on's channels may be recorded; the administrator turns it off at the add-on. */
    fun recordingAllowed(addonId: String): Boolean = registry.serverOption(addonId, ServerOptions.LIVE_RECORDING) != "false"

    /** The channel stream address; only from a confirmed server address of the add-on. */
    fun stream(
        channel: LiveChannel,
        dash: Boolean = false,
    ): LiveSource {
        val id = addon(channel.addonId)
        // the client supports DASH (subtitles, audio description directly from the manifest) – `accept` only for add-ons with `liveDash`
        // in the manifest (the others reject unknown fields in the request).
        val body =
            if (dash && registry.external(id)?.liveDash == true) {
                JsonObject(
                    mapOf(
                        "id" to JsonPrimitive(channel.channelId),
                        "accept" to JsonArray(listOf(JsonPrimitive("dash"), JsonPrimitive("hls"), JsonPrimitive("ts"))),
                    ),
                )
            } else {
                request("id" to channel.channelId)
            }
        val result = registry.invokeExternal(id, "stream", body) as? JsonObject ?: invalid()
        val protocol = result.text("protocol")?.takeIf { it in PROTOCOLS || (dash && it == "dash") }
        val url =
            confirmedUrl(id, result.text("url")?.takeIf { protocol != null })
                ?: throw AddonProviderFailure("stream-unavailable")
        val userAgent = result.text("userAgent")?.takeIf { USER_AGENT.matches(it) }
        // adaptive HLS – the add-on can ask for the highest quality (otherwise FFmpeg takes the first, lowest);
        // the administrator can force the highest quality for each add-on.
        val highest = result.text("variant") == "highest" || registry.serverOption(id, ServerOptions.LIVE_QUALITY) == "highest"
        val stream = if (result.text("protocol") == "hls" && highest) HlsVariants.resolve(url, userAgent) else url
        (result["maxConnections"] as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 }?.let { limits[id] = it } ?: limits.remove(id)
        return LiveSource(stream, connectionLimit(id), userAgent, protocol ?: "hls")
    }

    /**
     * Addresses of the whole guide (XMLTV) from the add-on: `url`, or several addresses in `urls`; empty = the add-on provides
     * no guide. Only confirmed addresses (the same as streams).
     */
    fun guideSources(addonId: String): List<String> {
        val id = addon(addonId)
        val result =
            runCatching { registry.invokeExternal(id, "guide-source", JsonObject(emptyMap())) as? JsonObject }
                .getOrNull()
                ?.takeIf { it.text("format") == "xmltv" } ?: return emptyList()
        val more = (result["urls"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        val urls = listOfNotNull(result.text("url")) + more
        // a guide from a file on the server – the add-on returns a sandbox path, the server reads its own copy.
        return urls.take(MAX_GUIDES).mapNotNull { u -> registry.externalFile(id, u)?.toString() ?: confirmedUrl(id, u) }.distinct()
    }

    /**
     * The guide an add-on with `liveGuide` provides itself (the `guide` action, [GUIDE_PAGE] channels at a time): programmes in the window
     * [from]–[to] and channel names (guide ID → name). An add-on without `liveGuide` = nothing.
     */
    fun guide(
        addonId: String,
        from: Instant,
        to: Instant,
    ): Pair<List<LiveProgramme>, Map<String, String>> {
        val id = addon(addonId)
        if (!ownGuide(id)) return emptyList<LiveProgramme>() to emptyMap()
        val programmes = mutableListOf<LiveProgramme>()
        val names = linkedMapOf<String, String>()
        var offset = 0
        do {
            val page =
                registry.invokeExternal(
                    id,
                    "guide",
                    request("offset" to offset, "limit" to GUIDE_PAGE, "from" to from.toString(), "to" to to.toString()),
                ) as? JsonObject ?: invalid()
            val channels = (page["channels"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().take(GUIDE_PAGE)
            channels.forEach { channel ->
                val epgId = channel.text("epgId")?.take(MAX_NAME)?.ifEmpty { null } ?: return@forEach
                channel
                    .text("name")
                    ?.trim()
                    ?.take(MAX_NAME)
                    ?.ifEmpty { null }
                    ?.let { names.putIfAbsent(epgId, it) }
                (channel["programmes"] as? JsonArray)
                    .orEmpty()
                    .filterIsInstance<JsonObject>()
                    .take(MAX_PROGRAMMES)
                    .mapNotNullTo(programmes) { guideProgramme(it, epgId, from, to) }
            }
            offset += GUIDE_PAGE
            val total = (page["total"] as? JsonPrimitive)?.intOrNull ?: 0
        } while (offset < total.coerceAtMost(MAX_GUIDE_CHANNELS) && channels.isNotEmpty())
        return programmes to names
    }

    /** The add-on provides the guide itself (`liveGuide` in the manifest). */
    fun ownGuide(addonId: String): Boolean = registry.external(addonId)?.liveGuide == true

    /**
     * An address from the add-on (stream, guide) only on a confirmed server address – the server goes nowhere else. An add-on
     * with the `publicStreams` permission (M3U playlist) may reach any public server, but not the local network.
     * A stream may also be on an HTTPS domain from the add-on's signed manifest (the provider's CDN).
     */
    private fun confirmedUrl(
        addonId: String,
        url: String?,
    ): String? =
        url?.takeIf { u ->
            val manifest = registry.get(addonId)?.manifest
            AddonEndpoint.of(stripPath(u.substringBefore('?'))) in registry.externalEndpoints(addonId) ||
                (manifest?.publicStreams == true && u.length <= MAX_STREAM_URL && PublicAddress.isPublicUrl(u)) ||
                (manifest != null && u.length <= MAX_STREAM_URL && onManifestDomain(u, manifest.domains))
        }

    private fun JsonObject.source(category: String): LiveChannelSource? {
        val channelId = text("id")?.takeIf { it.length in 1..MAX_ID }
        val name = text("name")?.trim()?.take(MAX_NAME)?.ifEmpty { null }
        return if (channelId == null || name == null) {
            null
        } else {
            LiveChannelSource(
                channelId,
                name,
                (this["number"] as? JsonPrimitive)?.intOrNull,
                text("categoryId")?.take(MAX_ID) ?: category,
                text("logo")?.takeIf { it.startsWith("http://") || it.startsWith("https://") }?.take(MAX_URL),
                text("epgId")?.take(MAX_NAME),
                StationKeys.separator(name),
                audio(),
            )
        }
    }

    private fun request(vararg values: Pair<String, Any>) =
        JsonObject(values.associate { (k, v) -> k to if (v is Int) JsonPrimitive(v) else JsonPrimitive(v.toString()) })

    private fun invalid(): Nothing = throw AddonProviderFailure("provider-error")

    private companion object {
        const val MAX_LOST = 10
        const val PAGE = 500
        const val MAX_PER_CATEGORY = 5_000
        const val MAX_ID = 64
        const val MAX_NAME = 200
        const val MAX_URL = 1_000
        const val MAX_STREAM_URL = 2_000
        const val MAX_GUIDES = 10
        const val GUIDE_PAGE = 10
        const val MAX_GUIDE_CHANNELS = 2_000
        const val MAX_PROGRAMMES = 2_000
        val USER_AGENT = Regex("^[\\x20-\\x7E]{1,200}$")
        val PROTOCOLS = setOf("ts", "hls", "file")
        private val CODEC = Regex("[a-z0-9+.-]{1,16}")
        private const val MAX_BITRATE = 20_000

        /** Radio (big test 28. 12.): `codec` and `bitrate` (kb/s) of a channel, when the add-on knows them. */
        private fun JsonObject.audio(): LiveAudio? {
            val codec = text("codec")?.lowercase()?.takeIf { CODEC.matches(it) }
            val bitrate = (this["bitrate"] as? JsonPrimitive)?.intOrNull?.takeIf { it in 1..MAX_BITRATE }
            return if (codec == null && bitrate == null) null else LiveAudio(codec, bitrate)
        }

        fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

        /** `scheme://host:port/path` → `scheme://host:port` (for comparison with the confirmed server address). */
        fun stripPath(url: String): String {
            val start = url.indexOf("://")
            val end = if (start < 0) -1 else url.indexOf('/', start + 3)
            return if (end < 0) url else url.substring(0, end)
        }
    }
}

/** Live TV and radio add-ons; [installed] = disabled ones too. */
private fun ExtensionRegistry.liveAddons(installed: Boolean) =
    list()
        .filter { ExtensionPoint.LIVE_TV in it.manifest.points }
        .filter { installed || (it.enabled && external(it.manifest.id) != null) }

/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.live

import cz.klucon.lumaframe.server.storage.LiveProgramme
import java.io.InputStream
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import javax.xml.stream.XMLInputFactory
import javax.xml.stream.XMLStreamConstants
import javax.xml.stream.XMLStreamReader

/**
 * Streaming XMLTV reading: provider files are often tens of MB with hundreds of thousands of programmes, so they are not
 * read into memory whole and only programmes of the channels [wanted] in the window [from]–[to] are kept.
 * Without DTD and external entities.
 */
object Xmltv {
    private val TIME = DateTimeFormatter.ofPattern("yyyyMMddHHmmss Z")
    private const val MAX_TITLE = 300
    private const val MAX_DESCRIPTION = 2_000
    private val TEXTS = setOf("title", "desc", "sub-title", "category", "date")
    private const val EPISODE = "episode-num"
    private val YEAR = Regex("^(\\d{4})")
    private val XMLTV_NS = Regex("^\\s*(\\d*)\\s*(?:/\\s*\\d+)?\\s*\\.\\s*(\\d*)\\s*(?:/\\s*\\d+)?\\s*\\.")
    private const val MAX_SHORT = 120
    private const val MAX_NAMES = 10

    fun programmes(
        input: InputStream,
        wanted: Set<String>,
        from: Instant,
        to: Instant,
    ): List<LiveProgramme> = programmes(input, { id, _ -> if (id in wanted) setOf(id) else emptySet() }, from, to)

    /** Programmes of channels to which [resolve] assigns channel EPG IDs (one channel may belong to several stations). */
    fun programmes(
        input: InputStream,
        resolve: (String, List<String>) -> Set<String>,
        from: Instant,
        to: Instant,
    ): List<LiveProgramme> {
        val factory =
            XMLInputFactory.newFactory().apply {
                setProperty(XMLInputFactory.SUPPORT_DTD, false)
                setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false)
            }
        // Encoding by the file header (default UTF-8), not forced – sources in ISO-8859-2 and the like
        val reader = factory.createXMLStreamReader(input)
        val result = mutableListOf<LiveProgramme>()
        val names = mutableMapOf<String, List<String>>()
        try {
            while (reader.hasNext()) {
                if (reader.next() != XMLStreamConstants.START_ELEMENT) continue
                when (reader.localName) {
                    "channel" -> reader.getAttributeValue(null, "id")?.let { names[it] = reader.displayNames() }
                    "programme" ->
                        reader
                            .programme { id -> resolve(id, names[id].orEmpty()) }
                            .filter { it.stop > from && it.start < to }
                            .let(result::addAll)
                }
            }
        } finally {
            reader.close()
        }
        return withoutOverlaps(result)
    }

    /**
     * Providers merge guides from several sources and programmes then overlap. On each channel the programme that starts
     * first stays; a programme starting before the end of the previous one is skipped.
     */
    internal fun withoutOverlaps(programmes: List<LiveProgramme>): List<LiveProgramme> =
        programmes.groupBy { it.epgId }.values.flatMap { list ->
            val kept = mutableListOf<LiveProgramme>()
            list.sortedWith(compareBy({ it.start }, { it.stop })).forEach { p ->
                val last = kept.lastOrNull()
                if (last == null || !p.start.isBefore(last.stop)) kept += p
            }
            kept
        }

    private fun XMLStreamReader.programme(resolve: (String) -> Set<String>): List<LiveProgramme> {
        val ids = getAttributeValue(null, "channel")?.let(resolve).orEmpty()
        if (ids.isEmpty()) {
            skipElement()
            return emptyList()
        }
        return parsed(ids.first())?.let { p -> ids.map { p.copy(epgId = it) } }.orEmpty()
    }

    private fun XMLStreamReader.parsed(channel: String): LiveProgramme? {
        val start = time(getAttributeValue(null, "start"))
        val stop = time(getAttributeValue(null, "stop"))
        val texts = texts()
        val title = texts["title"]?.take(MAX_TITLE)?.ifEmpty { null }
        return if (start == null || stop == null || title == null) {
            null
        } else {
            LiveProgramme(
                channel,
                start,
                stop,
                title,
                texts["desc"]?.take(MAX_DESCRIPTION)?.ifEmpty { null },
                subtitle = texts["sub-title"]?.take(MAX_TITLE)?.ifEmpty { null },
                category = texts["category"]?.take(MAX_SHORT)?.ifEmpty { null },
                episode = episode(texts),
                year =
                    texts["date"]?.let {
                        YEAR
                            .find(it)
                            ?.groupValues
                            ?.get(1)
                            ?.toInt()
                    },
            )
        }
    }

    /** Source channels: ID → the first name (`display-name`). */
    fun channels(input: InputStream): Map<String, String> {
        val factory =
            XMLInputFactory.newFactory().apply {
                setProperty(XMLInputFactory.SUPPORT_DTD, false)
                setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false)
            }
        // Encoding by the file header (default UTF-8), not forced – sources in ISO-8859-2 and the like
        val reader = factory.createXMLStreamReader(input)
        val result = linkedMapOf<String, String>()
        try {
            while (reader.hasNext()) {
                if (reader.next() == XMLStreamConstants.START_ELEMENT && reader.localName == "channel") {
                    val id = reader.getAttributeValue(null, "id")?.take(MAX_TITLE)
                    val name = reader.displayNames().firstOrNull()?.take(MAX_TITLE)
                    if (!id.isNullOrBlank()) result.putIfAbsent(id, name ?: id)
                }
            }
        } finally {
            reader.close()
        }
        return result
    }

    /** Channel names (`display-name`) inside the `channel` element. */
    private fun XMLStreamReader.displayNames(): List<String> {
        val names = mutableListOf<String>()
        var depth = 1
        while (depth > 0 && hasNext()) {
            when (next()) {
                XMLStreamConstants.START_ELEMENT ->
                    if (localName == "display-name") names += elementText.trim() else depth++
                XMLStreamConstants.END_ELEMENT -> depth--
            }
        }
        return names.filter { it.isNotEmpty() }.take(MAX_NAMES)
    }

    /**
     * Episode number: the provider's `onscreen` text, otherwise `xmltv_ns` (season and episode from zero) as "S2E5".
     */
    internal fun episode(texts: Map<String, String>): String? =
        texts["$EPISODE:onscreen"]?.take(MAX_SHORT)?.ifEmpty { null }
            ?: texts["$EPISODE:xmltv_ns"]?.let { XMLTV_NS.find(it) }?.let { match ->
                val season = match.groupValues[1].toIntOrNull()?.plus(1)
                val number = match.groupValues[2].toIntOrNull()?.plus(1)
                listOfNotNull(season?.let { "S$it" }, number?.let { "E$it" }).joinToString("").ifEmpty { null }
            }

    /** The first title, desc, sub-title, category, date and episode-num (by system) inside the element; others are skipped. */
    private fun XMLStreamReader.texts(): Map<String, String> {
        val texts = mutableMapOf<String, String>()
        var depth = 1
        while (depth > 0 && hasNext()) {
            when (next()) {
                XMLStreamConstants.START_ELEMENT ->
                    if (localName == EPISODE) {
                        val key = "$EPISODE:" + getAttributeValue(null, "system").orEmpty()
                        val text = elementText.trim()
                        if (key !in texts) texts[key] = text
                    } else if (localName in TEXTS && localName !in texts) {
                        texts[localName] = elementText.trim()
                    } else {
                        depth++
                    }
                XMLStreamConstants.END_ELEMENT -> depth--
            }
        }
        return texts
    }

    private fun XMLStreamReader.skipElement() {
        var depth = 1
        while (depth > 0 && hasNext()) {
            when (next()) {
                XMLStreamConstants.START_ELEMENT -> depth++
                XMLStreamConstants.END_ELEMENT -> depth--
            }
        }
    }

    private fun time(value: String?): Instant? =
        value?.let { runCatching { OffsetDateTime.parse(it.trim(), TIME).toInstant() }.getOrNull() }
}

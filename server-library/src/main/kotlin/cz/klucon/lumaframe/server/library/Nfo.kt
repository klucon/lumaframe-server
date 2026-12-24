/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library

import org.w3c.dom.Element
import java.nio.file.Files
import java.nio.file.Path
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/** NFO data (Kodi / tinyMediaManager): `movie`, `tvshow` or `episodedetails`. */
data class NfoData(
    val kind: String,
    val title: String?,
    val originalTitle: String?,
    val year: Int?,
    val plot: String?,
    val season: Int?,
    val episode: Int?,
    /** tmdb, imdb, tvdb … (keys in lower case). */
    val ids: Map<String, String>,
    val extra: NfoExtra = NfoExtra(),
)

/** A person from the NFO: actor (with role and order), director, writer. [thumb] is a URL or a path from the NFO. */
data class NfoPerson(
    val kind: String,
    val name: String,
    val role: String? = null,
    val thumb: String? = null,
)

/** Further NFO fields. Lists are without duplicates, in NFO order. */
data class NfoExtra(
    val genres: List<String> = emptyList(),
    val tags: List<String> = emptyList(),
    val studios: List<String> = emptyList(),
    val countries: List<String> = emptyList(),
    val tagline: String? = null,
    val runtimeMinutes: Int? = null,
    val certification: String? = null,
    val premiered: String? = null,
    val collection: String? = null,
    /** rating source → value (0–10); [rating] is the default. */
    val ratings: Map<String, Double> = emptyMap(),
    val rating: Double? = null,
    val people: List<NfoPerson> = emptyList(),
    /** The text looks like UTF-8 read in another encoding ("Å¡" instead of "š"). */
    val mojibake: Boolean = false,
)

/**
 * NFO reading. The files are foreign input: XML is read without DTD and external entities (protection against XXE).
 * Tolerant of common defects: text after the root element (a URL on the next line) is cut off, an NFO consisting only
 * of an IMDb link gives at least the ID.
 */
object Nfo {
    private const val MAX_BYTES = 2 * 1024 * 1024
    private const val BOM = "\uFEFF"
    private val IMDB = Regex("tt\\d{5,10}")
    private val YEAR = Regex("^(\\d{4})")
    private val ROOTS = setOf("movie", "tvshow", "episodedetails")
    private val DATE = Regex("^\\d{4}-\\d{2}-\\d{2}$")
    private const val TEN = 10.0
    private const val ORDER_BASE = 1000

    /** UTF-8 read as Windows-1252/Latin-1: "Ã¡" (á), "Å¡" (š), "Ä\u008d" (č), "Å™" (ř) … */
    private val MOJIBAKE = Regex("[ÃÄÅ][\\uFFFD\\u0080-\\u00BF\\u0152-\\u0178\\u02C6\\u02DC\\u2013-\\u203A]")

    private val factory =
        DocumentBuilderFactory.newInstance().apply {
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            isXIncludeAware = false
            isExpandEntityReferences = false
            isNamespaceAware = false
        }

    fun read(path: Path): NfoData? =
        runCatching { if (Files.size(path) > MAX_BYTES) null else NfoText.decode(Files.readAllBytes(path)) }
            .getOrNull()
            ?.let(::parse)

    fun parse(raw: String): NfoData? {
        val text = raw.removePrefix(BOM).trimStart()
        val root = ROOTS.firstOrNull { text.contains("<$it") }
        // an NFO without XML, only with a link (for example https://www.imdb.com/title/tt0111161/), gives at least the ID
        return if (root == null) {
            IMDB.find(text)?.let { NfoData("link", null, null, null, null, null, null, mapOf("imdb" to it.value)) }
        } else {
            xml(text, root)
        }
    }

    private fun xml(
        text: String,
        root: String,
    ): NfoData? {
        val end = text.lastIndexOf("</$root>")
        val xml = if (end >= 0) text.substring(0, end + root.length + 3) else text
        // Character input: the text is already decoded, the encoding declaration in the header is not applied again
        val source = org.xml.sax.InputSource(java.io.StringReader(xml))
        val el = runCatching { factory.newDocumentBuilder().parse(source) }.getOrNull()?.documentElement ?: return null
        return NfoData(
            kind = el.tagName,
            title = el.child("title"),
            originalTitle = el.child("originaltitle"),
            year = el.child("year")?.toIntOrNull() ?: (el.child("premiered") ?: el.child("aired"))?.let { YEAR.find(it)?.value?.toInt() },
            plot = el.child("plot") ?: el.child("outline"),
            season = el.child("season")?.toIntOrNull(),
            episode = el.child("episode")?.toIntOrNull(),
            ids = ids(el),
            extra = extra(el, text),
        )
    }

    private fun extra(
        el: Element,
        raw: String,
    ): NfoExtra {
        val ratings = ratings(el)
        return NfoExtra(
            genres =
                el
                    .children("genre")
                    .flatMap { it.split(" / ", "/", ",") }
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .distinct(),
            tags = el.children("tag").distinct(),
            studios = el.children("studio").distinct(),
            countries = el.children("country").distinct(),
            tagline = el.child("tagline"),
            runtimeMinutes = el.child("runtime")?.toIntOrNull()?.takeIf { it > 0 },
            certification = el.child("mpaa") ?: el.child("certification"),
            premiered = (el.child("premiered") ?: el.child("aired"))?.takeIf { DATE.matches(it) },
            collection = el.childElement("set")?.let { set -> set.child("name") ?: set.textContent.trim().takeIf { it.isNotEmpty() } },
            ratings = ratings.first,
            rating = ratings.second,
            people = people(el),
            mojibake = MOJIBAKE.containsMatchIn(raw),
        )
    }

    /** Rating from `<ratings><rating name="…" default="true"><value>` or the older `<rating>` (converted to 0–10). */
    private fun ratings(el: Element): Pair<Map<String, Double>, Double?> {
        val parsed =
            el
                .childElement("ratings")
                ?.elements("rating")
                ?.mapNotNull { r ->
                    val value = r.child("value")?.replace(',', '.')?.toDoubleOrNull() ?: return@mapNotNull null
                    val max = r.getAttribute("max").toDoubleOrNull()?.takeIf { it > 0 } ?: TEN
                    Triple(r.getAttribute("name").lowercase().ifEmpty { "default" }, value * TEN / max, r.getAttribute("default") == "true")
                }.orEmpty()
        val map = parsed.associate { it.first to it.second }
        val legacy = el.child("rating")?.replace(',', '.')?.toDoubleOrNull()
        return map to (parsed.firstOrNull { it.third }?.second ?: parsed.firstOrNull()?.second ?: legacy)
    }

    private fun Element.elements(name: String): List<Element> {
        val out = mutableListOf<Element>()
        var node = firstChild
        while (node != null) {
            if (node is Element && node.tagName == name) out += node
            node = node.nextSibling
        }
        return out
    }

    private fun people(el: Element): List<NfoPerson> {
        val out = mutableListOf<NfoPerson>()
        val actors = mutableListOf<Pair<Int, NfoPerson>>()
        var node = el.firstChild
        while (node != null) {
            if (node is Element) {
                when (node.tagName) {
                    "actor" ->
                        node.child("name")?.let { name ->
                            val order = node.child("order")?.toIntOrNull() ?: (actors.size + ORDER_BASE)
                            actors += order to NfoPerson("actor", name, node.child("role"), node.child("thumb"))
                        }
                    "director" ->
                        node.textContent
                            .trim()
                            .takeIf { it.isNotEmpty() }
                            ?.let { out += NfoPerson("director", it) }
                    "credits", "writer" ->
                        node.textContent
                            .trim()
                            .takeIf { it.isNotEmpty() }
                            ?.let { out += NfoPerson("writer", it) }
                }
            }
            node = node.nextSibling
        }
        return actors.sortedBy { it.first }.map { it.second } + out.distinctBy { it.kind to it.name }
    }

    private fun ids(el: Element): Map<String, String> {
        val ids = linkedMapOf<String, String>()
        val unique = el.getElementsByTagName("uniqueid")
        for (i in 0 until unique.length) {
            val u = unique.item(i) as Element
            if (u.parentNode != el) continue
            val type = u.getAttribute("type").lowercase().ifEmpty { "unknown" }
            u.textContent
                .trim()
                .takeIf { it.isNotEmpty() }
                ?.let { ids.putIfAbsent(type, it) }
        }
        el.child("imdbid")?.let { ids.putIfAbsent("imdb", it) }
        el.child("tmdbid")?.let { ids.putIfAbsent("tmdb", it) }
        el.child("tvdbid")?.let { ids.putIfAbsent("tvdb", it) }
        // the older <id>: IMDb (tt…) for movies, TVDB (a number) for series
        el.child("id")?.let { id ->
            if (IMDB.matches(id)) {
                ids.putIfAbsent("imdb", id)
            } else if (el.tagName ==
                "tvshow"
            ) {
                ids.putIfAbsent("tvdb", id)
            }
        }
        ids.remove("unknown")
        return ids
    }

    private fun Element.childElement(name: String): Element? {
        var node = firstChild
        while (node != null) {
            if (node is Element && node.tagName == name) return node
            node = node.nextSibling
        }
        return null
    }

    /** Texts of all direct children with the given name (for example several <genre>). */
    private fun Element.children(name: String): List<String> {
        val out = mutableListOf<String>()
        var node = firstChild
        while (node != null) {
            if (node is Element && node.tagName == name) {
                node.textContent
                    .trim()
                    .takeIf { it.isNotEmpty() }
                    ?.let { out += it }
            }
            node = node.nextSibling
        }
        return out
    }

    /** Text of a direct child (not of nested elements, for example an actor's <title> in <actor>). */
    private fun Element.child(name: String): String? {
        var node = firstChild
        while (node != null) {
            if (node is Element && node.tagName == name) return node.textContent.trim().takeIf { it.isNotEmpty() }
            node = node.nextSibling
        }
        return null
    }
}

/**
 * NFO only with the right root: movie `<movie>`, `tvshow.nfo` `<tvshow>`, episode `<episodedetails>`.
 * Another root (for example tvshow.nfo with episode metadata) is not used – title and data then come from the folder and file –
 * and an `nfo-wrong-kind` finding is returned for the library check.
 */
fun readNfoOfKind(
    file: Path?,
    expected: String,
): Pair<NfoData?, Map<String, String>> {
    val nfo = file?.let(Nfo::read) ?: return null to emptyMap()
    return if (nfo.kind == expected) {
        nfo to emptyMap()
    } else {
        null to mapOf("nfo-wrong-kind" to "${file.fileName} has the root <${nfo.kind}>, expected <$expected>")
    }
}

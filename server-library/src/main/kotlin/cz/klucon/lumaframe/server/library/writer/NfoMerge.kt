/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library.writer

import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.StringWriter
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult

/** Herec pro NFO. */
data class NfoActor(
    val name: String,
    val role: String?,
)

/** Values the server writes to the NFO (null / empty = the field does not change). */
data class NfoValues(
    val title: String? = null,
    val originalTitle: String? = null,
    val year: Int? = null,
    val plot: String? = null,
    val tagline: String? = null,
    val runtime: Int? = null,
    val certification: String? = null,
    val premiered: String? = null,
    val genres: List<String> = emptyList(),
    val studios: List<String> = emptyList(),
    val countries: List<String> = emptyList(),
    val collection: String? = null,
    /** ID kolekce u TMDB. */
    val collectionId: String? = null,
    val rating: Double? = null,
    /** type → value (tmdb, imdb …) */
    val ids: Map<String, String> = emptyMap(),
    val actors: List<NfoActor> = emptyList(),
    val directors: List<String> = emptyList(),
    val writers: List<String> = emptyList(),
    val season: Int? = null,
    val episode: Int? = null,
)

/** Merge result: the new text and the changed fields. */
data class NfoMergeResult(
    val text: String,
    val changes: List<String>,
)

/**
 * Writing NFO files for Kodi / Jellyfin / Emby. An existing NFO is not overwritten as a whole: only managed fields
 * that differ change; the rest (technical data, other ratings, tags …) stays. Lists of actors, directors and
 * writers are filled in only where the NFO lacks them. Returns null when nothing changes.
 */
object NfoMerge {
    private const val BOM = '\uFEFF'
    private val factory =
        DocumentBuilderFactory.newInstance().apply {
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            isXIncludeAware = false
            isExpandEntityReferences = false
        }

    /** [existing] null = a new NFO; [root] movie | tvshow | episodedetails. An invalid existing NFO = an exception. */
    fun merge(
        existing: String?,
        root: String,
        v: NfoValues,
    ): NfoMergeResult? {
        val doc =
            existing?.let { parse(it, root) } ?: factory.newDocumentBuilder().newDocument().also { it.appendChild(it.createElement(root)) }
        val el = doc.documentElement
        val changes = texts(el, root, v)
        val other =
            mapOf(
                "genres" to { setList(el, "genre", v.genres) },
                "studios" to { setList(el, "studio", v.studios) },
                "countries" to { setList(el, "country", v.countries) },
                "collection" to { (v.collection != null || v.collectionId != null) && setCollection(el, v.collection, v.collectionId) },
                "rating" to { v.rating != null && addRating(el, v.rating) },
                "ids" to { NfoIds.add(el, v.ids) },
                "people" to { addPeople(el, v) },
            )
        other.forEach { (name, apply) -> if (apply()) changes += name }
        if (changes.isEmpty()) return null
        NfoXml.stamp(doc, if (existing == null) "created" else "updated")
        return NfoMergeResult(NfoXml.serialize(doc), changes)
    }

    /** Simple text fields; returns the changed ones. */
    private fun texts(
        el: Element,
        root: String,
        v: NfoValues,
    ): MutableList<String> {
        val fields =
            listOf(
                Triple("title", "title", v.title),
                Triple("originalTitle", "originaltitle", v.originalTitle),
                Triple("year", "year", v.year?.toString()),
                Triple("plot", "plot", v.plot),
                Triple("tagline", "tagline", v.tagline),
                Triple("runtime", "runtime", v.runtime?.toString()),
                Triple("certification", "mpaa", v.certification),
                Triple("premiered", if (root == "episodedetails") "aired" else "premiered", v.premiered),
                Triple("season", "season", v.season?.toString()),
                Triple("episode", "episode", v.episode?.toString()),
            )
        return fields.filter { (_, tag, value) -> value != null && setText(el, tag, value) }.map { it.first }.toMutableList()
    }

    private fun parse(
        text: String,
        root: String,
    ): Document {
        // Older NFO files often have a web link after the root – it is cut off just like when reading (Nfo.kt).
        val end = text.lastIndexOf("</$root>")
        val xml = if (end >= 0) text.substring(0, end + root.length + 3) else text
        val doc = factory.newDocumentBuilder().parse(xml.trimStart(BOM).byteInputStream())
        require(doc.documentElement.tagName == root) { "The NFO has the root <${doc.documentElement.tagName}>, expected <$root>" }
        return doc
    }

    private fun children(
        el: Element,
        tag: String,
    ): List<Element> =
        (0 until el.childNodes.length).map { el.childNodes.item(it) }.filterIsInstance<Element>().filter { it.tagName == tag }

    private fun setText(
        el: Element,
        tag: String,
        value: String,
    ): Boolean {
        val clean = value.trim()
        val current = children(el, tag).firstOrNull()
        if (clean.isEmpty() || current?.textContent?.trim() == clean) return false
        (current ?: el.appendChild(el.ownerDocument.createElement(tag)) as Element).textContent = clean
        return true
    }

    private fun setList(
        el: Element,
        tag: String,
        values: List<String>,
    ): Boolean {
        val clean = values.map(String::trim).filter(String::isNotEmpty).distinct()
        val current = children(el, tag)
        if (clean.isEmpty() || current.map { it.textContent.trim() }.toSet() == clean.toSet()) return false
        val anchor = current.lastOrNull()?.nextSibling
        current.forEach(el::removeChild)
        clean.forEach { el.insertBefore(el.ownerDocument.createElement(tag).also { e -> e.textContent = it }, anchor) }
        return true
    }

    /**
     * Collection: `<set><name>` and the collection ID in all common ways – the `tmdbcolid` attribute (Jellyfin),
     * `<collectionnumber>` (Emby, tinyMediaManager); `<uniqueid type="tmdbset">` is added by [addIds].
     */
    private fun setCollection(
        el: Element,
        name: String?,
        id: String?,
    ): Boolean {
        var changed = false
        val set = children(el, "set").firstOrNull() ?: el.ownerDocument.createElement("set").also { el.appendChild(it) }
        val nameEl = children(set, "name").firstOrNull()
        val current = (nameEl?.textContent ?: set.textContent)?.trim()
        if (name != null && current != name.trim()) {
            if (nameEl == null) {
                while (set.firstChild != null) set.removeChild(set.firstChild)
                set.appendChild(el.ownerDocument.createElement("name"))
            }
            children(set, "name").first().textContent = name.trim()
            changed = true
        }
        if (id != null && set.getAttribute("tmdbcolid") != id) {
            set.setAttribute("tmdbcolid", id)
            changed = true
        }
        if (id != null && setText(el, "collectionnumber", id)) changed = true
        if (!set.hasChildNodes() && !set.hasAttributes()) el.removeChild(set)
        return changed
    }

    /** Rating only into an NFO without a rating (existing ratings from other sources do not change). */
    private fun addRating(
        el: Element,
        value: Double,
    ): Boolean {
        if (children(el, "ratings").isNotEmpty() || children(el, "rating").isNotEmpty()) return false
        val ratings = el.ownerDocument.createElement("ratings")
        val rating = element(el, "rating", "value" to "%.1f".format(java.util.Locale.ROOT, value))
        rating.setAttribute("name", "themoviedb")
        rating.setAttribute("max", "10")
        rating.setAttribute("default", "true")
        ratings.appendChild(rating)
        el.appendChild(ratings)
        return true
    }

    /** Actors, directors and writers only into an NFO that does not have them. */
    private fun addPeople(
        el: Element,
        v: NfoValues,
    ): Boolean {
        var changed = false
        if (children(el, "actor").isEmpty() && v.actors.isNotEmpty()) {
            v.actors.forEachIndexed { i, a ->
                el.appendChild(element(el, "actor", "name" to a.name, "role" to a.role, "order" to i.toString()))
            }
            changed = true
        }
        if (children(el, "director").isEmpty() && v.directors.isNotEmpty()) {
            v.directors.distinct().forEach { el.appendChild(el.ownerDocument.createElement("director").also { d -> d.textContent = it }) }
            changed = true
        }
        if (children(el, "credits").isEmpty() && children(el, "writer").isEmpty() && v.writers.isNotEmpty()) {
            v.writers.distinct().forEach { el.appendChild(el.ownerDocument.createElement("credits").also { d -> d.textContent = it }) }
            changed = true
        }
        return changed
    }

    private fun element(
        parent: Element,
        tag: String,
        vararg kids: Pair<String, String?>,
    ): Element {
        val e = parent.ownerDocument.createElement(tag)
        kids.filter { it.second != null }.forEach { (k, value) ->
            e.appendChild(
                parent.ownerDocument.createElement(k).also {
                    it.textContent =
                        value
                },
            )
        }
        return e
    }
}

/** Writing the NFO XML document. */
internal object NfoXml {
    private val GENERATOR = Regex("""(created|updated) on .+ by """)

    /**
     * Comment about the file's origin: a previous "created/updated on … by …" (for example from tinyMediaManager) is replaced
     * by a Lumaframe Server note, so the file does not name a tool that was not the last to write it.
     */
    fun stamp(
        doc: Document,
        verb: String,
    ) {
        val nodes =
            (0 until doc.childNodes.length).map { doc.childNodes.item(it) } +
                (0 until doc.documentElement.childNodes.length).map { doc.documentElement.childNodes.item(it) }
        nodes
            .filter {
                it.nodeType == Node.COMMENT_NODE &&
                    GENERATOR.containsMatchIn(
                        it.textContent,
                    )
            }.forEach { it.parentNode.removeChild(it) }
        val time =
            java.time.LocalDateTime
                .now()
                .withNano(0)
                .toString()
                .replace('T', ' ')
        doc.insertBefore(doc.createComment("$verb on $time by Lumaframe Server"), doc.documentElement)
    }

    /** Indented XML in UTF-8; empty text nodes of the original indentation are removed first (otherwise they would double). */
    fun serialize(doc: Document): String {
        stripWhitespace(doc.documentElement)
        val t =
            TransformerFactory.newInstance().apply { setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }.newTransformer().apply {
                setOutputProperty(OutputKeys.ENCODING, "UTF-8")
                setOutputProperty(OutputKeys.INDENT, "yes")
                setOutputProperty(OutputKeys.STANDALONE, "yes")
                setOutputProperty("{http://xml.apache.org/xslt}indent-amount", "2")
            }
        doc.xmlStandalone = true
        return StringWriter().also { t.transform(DOMSource(doc), StreamResult(it)) }.toString()
    }

    private fun stripWhitespace(node: Node) {
        val list = (0 until node.childNodes.length).map { node.childNodes.item(it) }
        for (child in list) {
            if (child.nodeType == Node.TEXT_NODE && child.textContent.isBlank()) node.removeChild(child) else stripWhitespace(child)
        }
    }
}

/** IDs in the NFO: `<uniqueid>` and the default title ID. */
internal object NfoIds {
    private val TITLE_IDS = listOf("tmdb", "imdb", "tvdb")

    private fun children(
        el: Element,
        tag: String,
    ): List<Element> =
        (0 until el.childNodes.length).map { el.childNodes.item(it) }.filterIsInstance<Element>().filter { it.tagName == tag }

    /**
     * IDs as `<uniqueid>` (Kodi) – even when the NFO has them in an older notation (`<tmdbid>`, `<id>`); the default is always
     * a title ID (tmdb, imdb, tvdb), never the collection ID (tmdbset).
     */
    fun add(
        el: Element,
        ids: Map<String, String>,
    ): Boolean {
        val present = children(el, "uniqueid").map { it.getAttribute("type").lowercase() }.toSet()
        val missing = ids.filterKeys { it.lowercase() !in present }.filterValues { it.isNotBlank() }
        missing.forEach { (type, value) ->
            val u = el.ownerDocument.createElement("uniqueid")
            u.setAttribute("type", type)
            u.textContent = value
            el.appendChild(u)
        }
        return fixDefault(el) || missing.isNotEmpty()
    }

    /** Exactly one default ID and always a title ID; returns true when the flag changed. */
    private fun fixDefault(el: Element): Boolean {
        val ids = children(el, "uniqueid")
        val titles = ids.filter { it.getAttribute("type").lowercase() in TITLE_IDS }
        val current = ids.filter { it.getAttribute("default").equals("true", ignoreCase = true) }
        val wanted =
            current.firstOrNull { it in titles }
                ?: TITLE_IDS.firstNotNullOfOrNull { t -> titles.firstOrNull { it.getAttribute("type").lowercase() == t } }
                ?: return false
        var changed = false
        for (u in ids) {
            val isDefault = u.getAttribute("default").equals("true", ignoreCase = true)
            if (u === wanted && !isDefault) {
                u.setAttribute("default", "true")
                changed = true
            } else if (u !== wanted && isDefault) {
                u.setAttribute("default", "false") // default="false" is kept, only a wrong "true" is removed
                changed = true
            }
        }
        return changed
    }
}

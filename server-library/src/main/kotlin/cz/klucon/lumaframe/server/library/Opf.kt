/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library

import org.w3c.dom.Element
import java.nio.file.Path
import java.util.zip.ZipFile
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/** Book metadata from OPF (Calibre `metadata.opf` next to the book or the OPF inside an EPUB). */
data class OpfData(
    val title: String?,
    val authors: List<String>,
    val description: String?,
    val year: Int?,
    val language: String?,
    val series: String?,
    val seriesIndex: Double?,
    val publisher: String?,
    val subjects: List<String>,
    val ids: Map<String, String>,
    /** Cover inside the EPUB (path in the archive), only for an OPF from an EPUB. */
    val coverEntry: String? = null,
)

/** Reading OPF 2/3: Dublin Core, Calibre series (`calibre:series`) and EPUB 3 (`belongs-to-collection`). */
object Opf {
    private val factory =
        DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
        }
    private val YEAR = Regex("^(\\d{4})")
    private val ISBN = Regex("^(?:urn:isbn:|isbn:)?([0-9Xx-]{10,17})$")
    private const val MAX_ENTRY = 20_000_000
    private const val NO_DATE = 101

    fun parse(xml: ByteArray): OpfData? {
        val root = runCatching { factory.newDocumentBuilder().parse(xml.inputStream()) }.getOrNull()?.documentElement ?: return null
        return root.all("metadata").firstOrNull()?.let { metadata(root, it) }
    }

    private fun metadata(
        root: Element,
        meta: Element,
    ): OpfData {
        val metas = meta.all("meta")

        fun named(name: String) =
            metas
                .firstOrNull { it.getAttribute("name") == name }
                ?.getAttribute("content")
                ?.trim()
                ?.ifEmpty { null }

        fun property(name: String) =
            metas
                .firstOrNull { it.getAttribute("property") == name }
                ?.textContent
                ?.trim()
                ?.ifEmpty { null }
        val creators = meta.all("creator")
        val authors =
            creators
                .filter { it.role().let { r -> r.isEmpty() || r == "aut" } }
                .ifEmpty { creators }
                .mapNotNull { authorName(unescapeUtf16(it.textContent)) }
                .distinct()
        return OpfData(
            title = meta.text("title"),
            authors = authors,
            description = meta.text("description")?.let(::plainText),
            year = meta.all("date").firstNotNullOfOrNull { YEAR.find(it.textContent.trim())?.value?.toInt() }?.takeIf { it > NO_DATE },
            language = meta.text("language")?.lowercase()?.substringBefore('-'),
            series = named("calibre:series") ?: property("belongs-to-collection"),
            seriesIndex = (named("calibre:series_index") ?: property("group-position"))?.toDoubleOrNull(),
            publisher = meta.text("publisher"),
            subjects = meta.all("subject").mapNotNull { it.textContent.trim().ifEmpty { null } }.distinct(),
            ids = ids(meta.all("identifier")),
            coverEntry = cover(root, metas),
        )
    }

    /** The OPF inside an EPUB (`META-INF/container.xml` → rootfile); the cover as a path in the archive. */
    fun fromEpub(epub: Path): OpfData? =
        runCatching {
            ZipFile(epub.toFile()).use { zip ->
                val container = zip.read("META-INF/container.xml") ?: return null
                val doc = factory.newDocumentBuilder().parse(container.inputStream()).documentElement
                val opfPath =
                    doc
                        .all("rootfile")
                        .firstOrNull()
                        ?.getAttribute("full-path")
                        ?.ifEmpty { null } ?: return null
                val opf = parse(zip.read(opfPath) ?: return null) ?: return null
                val base = opfPath.substringBeforeLast('/', "")
                opf.copy(coverEntry = opf.coverEntry?.let { resolve(base, it) }?.takeIf { zip.getEntry(it) != null })
            }
        }.getOrNull()

    /** Cover bytes from the EPUB (for extraction into the cache). */
    fun coverBytes(epub: Path): ByteArray? =
        runCatching {
            val entry = fromEpub(epub)?.coverEntry ?: return null
            ZipFile(epub.toFile()).use { it.read(entry) }
        }.getOrNull()

    private fun ZipFile.read(name: String): ByteArray? {
        val e = getEntry(name)?.takeIf { it.size <= MAX_ENTRY } ?: return null
        return getInputStream(e).use { it.readNBytes(MAX_ENTRY) }
    }

    private fun resolve(
        base: String,
        href: String,
    ): String {
        val parts = ArrayDeque<String>()
        for (p in (if (base.isEmpty()) href else "$base/$href").split('/')) {
            when (p) {
                "", "." -> Unit
                ".." -> parts.removeLastOrNull()
                else -> parts.addLast(java.net.URLDecoder.decode(p, Charsets.UTF_8))
            }
        }
        return parts.joinToString("/")
    }

    /** Cover from the manifest: EPUB 3 `properties="cover-image"`, EPUB 2 `<meta name="cover" content="id">`. */
    private fun cover(
        root: Element,
        metas: List<Element>,
    ): String? {
        val items = root.all("item")
        val byProperty = items.firstOrNull { "cover-image" in it.getAttribute("properties").split(' ') }
        val id = metas.firstOrNull { it.getAttribute("name") == "cover" }?.getAttribute("content")
        val byId = id?.let { i -> items.firstOrNull { it.getAttribute("id") == i } }
        val item = byProperty ?: byId?.takeIf { it.getAttribute("media-type").startsWith("image/") }
        return item?.getAttribute("href")?.ifEmpty { null }
    }

    private fun ids(identifiers: List<Element>): Map<String, String> =
        buildMap {
            for (el in identifiers) {
                val scheme = (el.getAttributeNS(OPF_NS, "scheme").ifEmpty { el.getAttribute("opf:scheme") }).lowercase()
                val value = el.textContent.trim()
                when {
                    scheme == "isbn" || ISBN.matches(value) && scheme.isEmpty() ->
                        ISBN
                            .find(value)
                            ?.groupValues
                            ?.get(1)
                            ?.replace("-", "")
                            ?.let { putIfAbsent("isbn", it) }
                    scheme == "goodreads" || scheme == "google" || scheme == "amazon" -> putIfAbsent(scheme, value)
                }
            }
        }

    private fun Element.role() = (getAttributeNS(OPF_NS, "role").ifEmpty { getAttribute("opf:role") }).lowercase()

    private fun Element.all(local: String): List<Element> {
        val nodes = getElementsByTagNameNS("*", local)
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }

    private fun Element.text(local: String) =
        all(local)
            .firstOrNull()
            ?.textContent
            ?.let(::unescapeUtf16)
            ?.trim()
            ?.ifEmpty { null }

    private const val OPF_NS = "http://www.idpf.org/2007/opf"
}

/** The description is often HTML (Calibre); plain text is enough for display. */
private fun plainText(html: String): String =
    html
        .replace(Regex("(?i)<br\\s*/?>|</p>"), "\n")
        .replace(Regex("<[^>]+>"), "")
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .lines()
        .joinToString("\n") { it.trim() }
        .replace(Regex("\n{3,}"), "\n\n")
        .trim()
        .take(MAX_DESCRIPTION)

private const val MAX_DESCRIPTION = 4000

/** Placeholders for an unknown author (Calibre "Unknown", "Neznámý") are not used – the author then comes from the file name. */
private val UNKNOWN_AUTHORS = setOf("unknown", "unknownauthor", "neznamy", "neznamyautor", "anonymous", "anonym")

/** Author name for display: "Last, First" → "First Last"; a placeholder for an unknown author → null. */
internal fun authorName(raw: String): String? {
    // Edge characters from damaged metadata (".;Name", "( R. A. Knaak)") go away; a year, a number or the book title is not an author.
    val name =
        raw
            .replace(Regex("\\s+"), " ")
            .trim()
            .trim { !it.isLetter() && it != '.' }
            .trimStart('.')
            .replace(TRAILING_NOTE, "")
            .trim()
    val parts = name.split(',').map { it.trim() }
    val display = if (parts.size == 2 && parts.all { it.isNotEmpty() }) "${parts[1]} ${parts[0]}" else name
    val bogus = display.any { it.isDigit() || it == ';' || it == '(' || it == ')' } || " - " in display || garbled(display)
    return display.takeIf { it.any(Char::isLetter) && !bogus && matchKey(it) !in UNKNOWN_AUTHORS }
}

/** A note in brackets at the end of the name ("Pargeter E. (Ellis Peters" after the bracket was cut off). */
private val TRAILING_NOTE = Regex("\\s*\\([^)]*\\)?\\s*$")

private val OCTAL = Regex("\\\\([0-7]{3})")

/**
 * Text from a PDF converted by Calibre as octal UTF-16 escape sequences (`\\376\\377\\000W\\000a…`): back to text.
 * Other text is returned unchanged.
 */
internal fun unescapeUtf16(text: String): String {
    val bigEndian = text.startsWith("\\376\\377")
    if (!bigEndian && !text.startsWith("\\377\\376")) return text
    val bytes = java.io.ByteArrayOutputStream()
    var i = 0
    while (i < text.length) {
        val octal = OCTAL.matchAt(text, i)
        if (octal != null) {
            bytes.write(octal.groupValues[1].toInt(OCTAL_RADIX))
            i += octal.value.length
        } else {
            bytes.write(text[i].code and BYTE_MASK)
            i++
        }
    }
    return runCatching {
        String(bytes.toByteArray(), if (bigEndian) Charsets.UTF_16BE else Charsets.UTF_16LE).removePrefix("\uFEFF")
    }.getOrDefault(text)
}

private const val OCTAL_RADIX = 8
private const val BYTE_MASK = 0xFF
private val GARBLED = Regex("\\p{L}\\?\\p{L}|(^|\\s)\\?\\p{L}|\\?\\?|\\p{L}_|_\\p{L}|\\\\[0-7]{3}")

/** Text damaged by lost diacritics (`Vol?n? kuka?ky`, `_ern_ v_`, `Chase_ James`). */
internal fun garbled(text: String): Boolean = GARBLED.containsMatchIn(text)

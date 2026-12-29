/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library

import org.w3c.dom.Element
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/** What the reader needs to open a book: EPUB chapters in reading order, comic pages, or a PDF as a whole. */
data class BookContents(
    /** epub | cbz | pdf */
    val format: String,
    /** EPUB: chapter files (paths in the archive) in reading order. */
    val chapters: List<String> = emptyList(),
    /** CBZ: number of pages. */
    val pages: Int = 0,
    /** EPUB 3 `page-progression-direction` = rtl (manga, Arabic, Hebrew). */
    val rightToLeft: Boolean = false,
    /** EPUB: the table of contents of the book (EPUB 3 nav or EPUB 2 NCX), empty when the book has none. */
    val toc: List<TocEntry> = emptyList(),
)

/** A table of contents entry (big test 27. 12.): [chapter] = index in [BookContents.chapters], [anchor] within it. */
data class TocEntry(
    val title: String,
    val chapter: Int,
    val anchor: String?,
    val level: Int,
)

/** One file from inside a book for the reader. */
class BookPart(
    val bytes: ByteArray,
    val contentType: String,
)

/**
 * Reading e-books and comics in the client without unpacking them to disk: the server reads EPUB chapters,
 * their pictures and styles and CBZ pages straight from the archive. Only entries that exist in the archive
 * are returned, at most [MAX_PART] each.
 */
object BookReader {
    const val MAX_PART = 50_000_000
    private val IMAGES = setOf("jpg", "jpeg", "png", "webp", "gif", "avif")
    internal val factory =
        DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
        }

    fun readable(path: String) = MediaNames.extension(path) in setOf("epub", "cbz", "pdf")

    fun contents(book: Path): BookContents? =
        when (MediaNames.extension(book.fileName.toString())) {
            "pdf" -> BookContents("pdf")
            "cbz" -> runCatching { ZipFile(book.toFile()).use { BookContents("cbz", pages = pages(it).size) } }.getOrNull()
            "epub" -> runCatching { ZipFile(book.toFile()).use(::epub) }.getOrNull()
            else -> null
        }

    /** A file from an EPUB by its path in the archive (chapter, picture, style, font). */
    fun epubPart(
        book: Path,
        name: String,
    ): BookPart? {
        if (name.split('/').any { it == ".." } || name.startsWith("/")) return null
        return runCatching {
            ZipFile(book.toFile()).use { zip -> zip.getEntry(name)?.let { zip.part(it) } }
        }.getOrNull()
    }

    /** A comic page, counted from 0 in natural order of names (2.jpg before 10.jpg). */
    fun cbzPage(
        book: Path,
        page: Int,
    ): BookPart? =
        runCatching {
            ZipFile(book.toFile()).use { zip -> pages(zip).getOrNull(page)?.let { zip.part(it) } }
        }.getOrNull()

    private fun ZipFile.part(entry: ZipEntry): BookPart? {
        if (entry.isDirectory || entry.size > MAX_PART) return null
        val bytes = getInputStream(entry).use { it.readNBytes(MAX_PART + 1) }
        return if (bytes.size > MAX_PART) null else BookPart(bytes, type(entry.name))
    }

    private fun pages(zip: ZipFile): List<ZipEntry> =
        zip
            .entries()
            .asSequence()
            .filter {
                !it.isDirectory &&
                    MediaNames.extension(it.name) in IMAGES &&
                    !it.name.split('/').any { p -> p.startsWith(".") || p == "__MACOSX" }
            }.sortedWith(compareBy(NaturalOrder) { it.name.lowercase() })
            .toList()

    private fun epub(zip: ZipFile): BookContents? {
        val rootfile =
            zip
                .xml("META-INF/container.xml")
                ?.all("rootfile")
                ?.firstOrNull()
                ?.getAttribute("full-path")
                ?.ifEmpty { null }
        val opf = rootfile?.let { zip.xml(it) }
        val spine = opf?.all("spine")?.firstOrNull()
        val items = opf?.all("item")?.associate { it.getAttribute("id") to it.getAttribute("href") }.orEmpty()
        val base = rootfile?.substringBeforeLast('/', "").orEmpty()
        val chapters =
            spine
                ?.all("itemref")
                ?.filter { it.getAttribute("linear") != "no" }
                ?.mapNotNull { items[it.getAttribute("idref")]?.let { href -> resolve(base, href) } }
                ?.filter { zip.getEntry(it) != null }
                .orEmpty()
        val rtl = spine?.getAttribute("page-progression-direction") == "rtl"
        if (chapters.isEmpty()) return null
        val toc = opf?.let { runCatching { BookToc.read(zip, it, base, chapters) }.getOrNull() }.orEmpty()
        return BookContents("epub", chapters, rightToLeft = rtl, toc = toc)
    }

    private fun ZipFile.xml(name: String): Element? =
        getEntry(name)?.takeIf { it.size <= MAX_PART }?.let { e ->
            getInputStream(e).use { factory.newDocumentBuilder().parse(it) }.documentElement
        }

    internal fun resolve(
        base: String,
        href: String,
    ): String {
        val parts = ArrayDeque<String>()
        for (p in (if (base.isEmpty()) href else "$base/$href").substringBefore('#').split('/')) {
            when (p) {
                "", "." -> Unit
                ".." -> parts.removeLastOrNull()
                else -> parts.addLast(java.net.URLDecoder.decode(p.replace("+", "%2B"), Charsets.UTF_8))
            }
        }
        return parts.joinToString("/")
    }

    private val TYPES =
        mapOf(
            "xhtml" to "application/xhtml+xml",
            "xht" to "application/xhtml+xml",
            "html" to "text/html",
            "htm" to "text/html",
            "css" to "text/css",
            "jpg" to "image/jpeg",
            "jpeg" to "image/jpeg",
            "png" to "image/png",
            "webp" to "image/webp",
            "gif" to "image/gif",
            "avif" to "image/avif",
            "svg" to "image/svg+xml",
            "otf" to "font/otf",
            "ttf" to "font/ttf",
            "woff" to "font/woff",
            "woff2" to "font/woff2",
        )

    private fun type(name: String): String = TYPES[MediaNames.extension(name)] ?: "application/octet-stream"

    internal fun Element.all(local: String): List<Element> {
        val nodes = getElementsByTagNameNS("*", local)
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }

    /** Natural order: digit runs compare as numbers. */
    private object NaturalOrder : Comparator<String> {
        private val CHUNK = Regex("\\d+|\\D+")

        override fun compare(
            a: String,
            b: String,
        ): Int {
            val x = CHUNK.findAll(a).map { it.value }.toList()
            val y = CHUNK.findAll(b).map { it.value }.toList()
            for (i in 0 until minOf(x.size, y.size)) {
                val (p, q) = x[i] to y[i]
                val c =
                    if (p[0].isDigit() && q[0].isDigit()) {
                        compareValuesBy(p, q, { it.trimStart('0').length }, { it.trimStart('0') })
                    } else {
                        p.compareTo(q)
                    }
                if (c != 0) return c
            }
            return x.size - y.size
        }
    }
}

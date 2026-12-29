/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library

import cz.klucon.lumaframe.server.library.BookReader.all
import org.w3c.dom.Element
import java.util.zip.ZipFile

/**
 * The table of contents of an EPUB (big test 27. 12.): EPUB 3 has it in the navigation document (`nav epub:type="toc"`),
 * EPUB 2 in the NCX file (`navMap`). Entries point to chapters of the spine; an entry outside the spine is left out.
 */
internal object BookToc {
    private const val OPS = "http://www.idpf.org/2007/ops"
    private const val MAX_ENTRIES = 2000

    fun read(
        zip: ZipFile,
        opf: Element,
        base: String,
        chapters: List<String>,
    ): List<TocEntry> {
        val manifest = opf.all("item")
        val nav = manifest.firstOrNull { "nav" in it.getAttribute("properties").split(' ') }?.getAttribute("href")
        val fromNav = nav?.let { href -> navEntries(zip, BookReader.resolve(base, href), chapters) }.orEmpty()
        if (fromNav.isNotEmpty()) return fromNav
        val tocId = opf.all("spine").firstOrNull()?.getAttribute("toc")
        val ncx =
            manifest.firstOrNull { it.getAttribute("id") == tocId }?.getAttribute("href")
                ?: manifest.firstOrNull { it.getAttribute("media-type") == "application/x-dtbncx+xml" }?.getAttribute("href")
        return ncx?.let { href -> ncxEntries(zip, BookReader.resolve(base, href), chapters) }.orEmpty()
    }

    private fun navEntries(
        zip: ZipFile,
        path: String,
        chapters: List<String>,
    ): List<TocEntry> {
        val navs =
            zip
                .text(path)
                ?.let(::parse)
                ?.all("nav")
                .orEmpty()
        val toc = navs.firstOrNull { it.getAttributeNS(OPS, "type").split(' ').contains("toc") } ?: navs.firstOrNull()
        val list = toc?.children("ol")?.firstOrNull() ?: return emptyList()
        return buildList { walkNav(list, 0, path.substringBeforeLast('/', ""), chapters, this) }
    }

    private fun walkNav(
        ol: Element,
        level: Int,
        dir: String,
        chapters: List<String>,
        out: MutableList<TocEntry>,
    ) {
        for (li in ol.children("li")) {
            if (out.size >= MAX_ENTRIES) return
            val link = li.children("a").firstOrNull() ?: li.children("span").firstOrNull()
            val title =
                link
                    ?.textContent
                    ?.replace(Regex("\\s+"), " ")
                    ?.trim()
                    .orEmpty()
            val href = link?.getAttribute("href").orEmpty()
            entry(title, href, dir, level, chapters)?.let(out::add)
            li.children("ol").firstOrNull()?.let { walkNav(it, level + 1, dir, chapters, out) }
        }
    }

    private fun ncxEntries(
        zip: ZipFile,
        path: String,
        chapters: List<String>,
    ): List<TocEntry> {
        val map =
            zip
                .text(path)
                ?.let(::parse)
                ?.all("navMap")
                ?.firstOrNull() ?: return emptyList()
        return buildList { walkNcx(map, 0, path.substringBeforeLast('/', ""), chapters, this) }
    }

    private fun walkNcx(
        parent: Element,
        level: Int,
        dir: String,
        chapters: List<String>,
        out: MutableList<TocEntry>,
    ) {
        for (point in parent.children("navPoint")) {
            if (out.size >= MAX_ENTRIES) return
            val title =
                point
                    .children("navLabel")
                    .firstOrNull()
                    ?.textContent
                    ?.replace(Regex("\\s+"), " ")
                    ?.trim()
                    .orEmpty()
            val src =
                point
                    .children("content")
                    .firstOrNull()
                    ?.getAttribute("src")
                    .orEmpty()
            entry(title, src, dir, level, chapters)?.let(out::add)
            walkNcx(point, level + 1, dir, chapters, out)
        }
    }

    private fun entry(
        title: String,
        href: String,
        dir: String,
        level: Int,
        chapters: List<String>,
    ): TocEntry? {
        val chapter = if (title.isEmpty() || href.isEmpty() || "://" in href) -1 else chapters.indexOf(BookReader.resolve(dir, href))
        val anchor = href.substringAfter('#', "").ifEmpty { null }
        return if (chapter < 0) null else TocEntry(title.take(MAX_TITLE), chapter, anchor, level)
    }

    private const val MAX_TITLE = 300

    private fun ZipFile.text(name: String): String? =
        getEntry(name)?.takeIf { it.size <= BookReader.MAX_PART }?.let { e ->
            getInputStream(e).use { it.readBytes().toString(Charsets.UTF_8) }
        }

    /** XML without a DOCTYPE (XHTML nav documents have one; DTDs are not loaded) and with HTML entities as spaces. */
    private fun parse(text: String): Element =
        BookReader.factory
            .newDocumentBuilder()
            .parse(
                text
                    .replace(Regex("<!DOCTYPE[^>]*>", RegexOption.IGNORE_CASE), "")
                    .replace(Regex("&(?!(amp|lt|gt|quot|apos|#\\d+|#x[0-9a-fA-F]+);)[a-zA-Z0-9]+;"), " ")
                    .byteInputStream(),
            ).documentElement

    private fun Element.children(local: String): List<Element> {
        val nodes = childNodes
        return (0 until nodes.length).mapNotNull { nodes.item(it) as? Element }.filter { (it.localName ?: it.nodeName) == local }
    }
}

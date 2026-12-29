/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library

import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Reading books in the client. */
class BookReaderTest {
    private val dir = Files.createTempDirectory("books")

    private fun zip(
        name: String,
        entries: Map<String, String>,
    ): Path =
        dir.resolve(name).also { path ->
            ZipOutputStream(Files.newOutputStream(path)).use { out ->
                entries.forEach { (entry, content) ->
                    out.putNextEntry(ZipEntry(entry))
                    out.write(content.toByteArray())
                    out.closeEntry()
                }
            }
        }

    @Test
    fun epubChaptersInReadingOrder() {
        val book =
            zip(
                "kniha.epub",
                mapOf(
                    "META-INF/container.xml" to
                        """<container xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles>""" +
                        """<rootfile full-path="OEBPS/content.opf"/></rootfiles></container>""",
                    "OEBPS/content.opf" to
                        """<package xmlns="http://www.idpf.org/2007/opf"><manifest>""" +
                        """<item id="c2" href="text/kapitola%202.xhtml"/><item id="c1" href="text/c1.xhtml"/>""" +
                        """<item id="n" href="nav.xhtml"/>""" +
                        """<item id="gone" href="missing.xhtml"/></manifest>""" +
                        """<spine page-progression-direction="rtl"><itemref idref="n" linear="no"/><itemref idref="c1"/>""" +
                        """<itemref idref="c2"/><itemref idref="gone"/></spine></package>""",
                    "OEBPS/text/c1.xhtml" to "<html>1</html>",
                    "OEBPS/text/kapitola 2.xhtml" to "<html>2</html>",
                    "OEBPS/nav.xhtml" to "<html>nav</html>",
                    "OEBPS/img/a.png" to "png",
                ),
            )
        val contents = BookReader.contents(book)!!
        assertEquals(listOf("OEBPS/text/c1.xhtml", "OEBPS/text/kapitola 2.xhtml"), contents.chapters)
        assertTrue(contents.rightToLeft)
        val chapter = BookReader.epubPart(book, "OEBPS/text/c1.xhtml")!!
        assertEquals("application/xhtml+xml", chapter.contentType)
        assertContentEquals("<html>1</html>".toByteArray(), chapter.bytes)
        assertEquals("image/png", BookReader.epubPart(book, "OEBPS/img/a.png")!!.contentType)
        assertNull(BookReader.epubPart(book, "OEBPS/../META-INF/container.xml"), "no escaping out of a path")
        assertNull(BookReader.epubPart(book, "OEBPS/none.xhtml"))
    }

    @Test
    fun comicPagesInNaturalOrder() {
        val comic =
            zip(
                "komiks.cbz",
                mapOf(
                    "10.jpg" to "ten",
                    "2.jpg" to "two",
                    "1.png" to "one",
                    "__MACOSX/._1.png" to "x",
                    "info.txt" to "t",
                ),
            )
        assertEquals(BookContents("cbz", pages = 3), BookReader.contents(comic))
        assertEquals(listOf("one", "two", "ten"), (0..2).map { String(BookReader.cbzPage(comic, it)!!.bytes) })
        assertEquals("image/jpeg", BookReader.cbzPage(comic, 1)!!.contentType)
        assertNull(BookReader.cbzPage(comic, 3))
    }

    @Test
    fun otherFormats() {
        assertEquals("pdf", BookReader.contents(dir.resolve("a.pdf"))?.format)
        assertNull(BookReader.contents(zip("broken.epub", mapOf("x" to "y"))))
        assertTrue(BookReader.readable("/k/a.CBZ"))
        assertTrue(!BookReader.readable("/k/a.mobi"))
    }
}

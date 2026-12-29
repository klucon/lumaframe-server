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
import kotlin.test.assertEquals

/** The table of contents of an EPUB (big test 27. 12.): EPUB 3 nav and EPUB 2 NCX. */
class BookTocTest {
    private val dir = Files.createTempDirectory("toc")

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

    private val container =
        """<container xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles>""" +
            """<rootfile full-path="OEBPS/content.opf"/></rootfiles></container>"""

    @Test
    fun epub3Navigation() {
        val book =
            zip(
                "nav.epub",
                mapOf(
                    "META-INF/container.xml" to container,
                    "OEBPS/content.opf" to
                        """<package xmlns="http://www.idpf.org/2007/opf"><manifest>""" +
                        """<item id="n" href="nav.xhtml" properties="nav"/><item id="c1" href="text/c1.xhtml"/>""" +
                        """<item id="c2" href="text/c2.xhtml"/></manifest>""" +
                        """<spine><itemref idref="c1"/><itemref idref="c2"/></spine></package>""",
                    "OEBPS/nav.xhtml" to
                        """<?xml version="1.0"?><!DOCTYPE html><html xmlns="http://www.w3.org/1999/xhtml" """ +
                        """xmlns:epub="http://www.idpf.org/2007/ops"><body>""" +
                        """<nav epub:type="landmarks"><ol><li><a href="text/c2.xhtml">X</a></li></ol></nav>""" +
                        """<nav epub:type="toc"><ol><li><a href="text/c1.xhtml">První&nbsp;kapitola</a>""" +
                        """<ol><li><a href="text/c1.xhtml#cast2">Část 2</a></li></ol></li>""" +
                        """<li><a href="text/c2.xhtml">Druhá</a></li><li><a href="http://example.com">Web</a></li>""" +
                        """</ol></nav></body></html>""",
                    "OEBPS/text/c1.xhtml" to "<html>1</html>",
                    "OEBPS/text/c2.xhtml" to "<html>2</html>",
                ),
            )
        assertEquals(
            listOf(TocEntry("První kapitola", 0, null, 0), TocEntry("Část 2", 0, "cast2", 1), TocEntry("Druhá", 1, null, 0)),
            BookReader.contents(book)!!.toc,
        )
    }

    @Test
    fun epub2Ncx() {
        val book =
            zip(
                "ncx.epub",
                mapOf(
                    "META-INF/container.xml" to container,
                    "OEBPS/content.opf" to
                        """<package xmlns="http://www.idpf.org/2007/opf"><manifest><item id="ncx" href="toc.ncx" """ +
                        """media-type="application/x-dtbncx+xml"/>""" +
                        """<item id="c1" href="c1.html"/><item id="c2" href="c2.html"/></manifest>""" +
                        """<spine toc="ncx"><itemref idref="c1"/><itemref idref="c2"/></spine></package>""",
                    "OEBPS/toc.ncx" to
                        """<ncx xmlns="http://www.daisy.org/z3986/2005/ncx/"><navMap>""" +
                        """<navPoint id="a"><navLabel><text>Úvod</text></navLabel><content src="c1.html"/>""" +
                        """<navPoint id="b"><navLabel><text> Podkapitola </text></navLabel><content src="c2.html#p"/>""" +
                        """</navPoint></navPoint>""" +
                        """</navMap></ncx>""",
                    "OEBPS/c1.html" to "<html>1</html>",
                    "OEBPS/c2.html" to "<html>2</html>",
                ),
            )
        assertEquals(listOf(TocEntry("Úvod", 0, null, 0), TocEntry("Podkapitola", 1, "p", 1)), BookReader.contents(book)!!.toc)
    }
}

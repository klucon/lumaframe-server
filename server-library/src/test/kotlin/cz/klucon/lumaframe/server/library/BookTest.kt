/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library

import cz.klucon.lumaframe.server.domain.LibraryType
import cz.klucon.lumaframe.server.storage.BookQueries
import cz.klucon.lumaframe.server.storage.CatalogStore
import cz.klucon.lumaframe.server.storage.Database
import cz.klucon.lumaframe.server.storage.ScanStore
import cz.klucon.lumaframe.server.storage.SetupStore
import cz.klucon.lumaframe.server.storage.TestDatabase
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** E-books: OPF next to the book and inside EPUB, formats of one book, covers, title from the file name. */
class BookTest {
    private val root: Path = createTempDirectory("lumaframe-books")
    private lateinit var db: Database

    @AfterTest
    fun cleanUp() {
        if (::db.isInitialized) db.close()
        root.toFile().deleteRecursively() // only the test's own temporary folder
    }

    @Test
    fun corruptMetadata() {
        // Text from a PDF as octal UTF-16 escapes (Calibre), lost diacritics and garbage in the author field
        val escaped =
            "\\376\\377" +
                "Žena".flatMap { c -> listOf(c.code shr 8, c.code and 0xFF) }.joinToString("") { "\\" + it.toString(8).padStart(3, '0') }
        assertEquals("Žena", unescapeUtf16(escaped))
        assertEquals("Wa", unescapeUtf16("\\376\\377\\000W\\000a"))
        assertEquals("Běžný text", unescapeUtf16("Běžný text"))
        listOf("Vol?n? kuka?ky", "?ena v kleci", "_ern_ v_", "Chase_ James Hadley - A co b_").forEach { assertTrue(garbled(it), it) }
        listOf("Už mě vidíš?", "Konec Point Of?", "Černá věž").forEach { assertFalse(garbled(it), it) }
        assertEquals("R. A. Knaak", authorName("( R. A. Knaak)"))
        assertEquals("Jussi Adler-Olsen", authorName("Adler-Olsen, Jussi"))
        assertNull(authorName("(2012)"))
        assertNull(authorName(".;Poslední šance 2 - Thorpe;Gav - Komando smrti"))
        assertNull(authorName("Chase_ James"))
        assertEquals("Pargeter E.", authorName("Pargeter E. (Ellis Peters)"))
        assertNull(authorName("12 Jordan, Robert; Sanderson, Brandon"))
    }

    @Test
    fun opfFromEpubIncludingSeriesAndCover() {
        val epub = root.resolve("Kniha.epub")
        epub(epub, opf(title = "Zaklínač: Krev elfů", author = "Andrzej Sapkowski", series = "Zaklínač", index = "3"))
        val opf = Opf.fromEpub(epub)!!
        assertEquals("Zaklínač: Krev elfů", opf.title)
        assertEquals(listOf("Andrzej Sapkowski"), opf.authors)
        assertEquals("Zaklínač", opf.series)
        assertEquals(3.0, opf.seriesIndex)
        assertEquals(1994, opf.year)
        assertEquals("cs", opf.language)
        assertEquals(mapOf("isbn" to "9788074771234"), opf.ids)
        assertEquals("Popis\nknihy", opf.description)
        assertEquals("OEBPS/images/obal.jpg", opf.coverEntry)
        assertContentEquals(COVER, Opf.coverBytes(epub))
    }

    @Test
    fun calibreOpfWithoutPublicationDate() {
        val xml =
            """
            <package xmlns="http://www.idpf.org/2007/opf"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/"
              xmlns:opf="http://www.idpf.org/2007/opf"><dc:title>Černý dům</dc:title>
              <dc:creator opf:role="aut">Stephen King</dc:creator><dc:creator opf:role="aut">Peter Straub</dc:creator>
              <dc:contributor opf:role="bkp">calibre</dc:contributor><dc:date>0101-01-01T00:00:00+00:00</dc:date>
            </metadata></package>
            """.trimIndent()
        val opf = Opf.parse(xml.toByteArray())!!
        assertEquals(listOf("Stephen King", "Peter Straub"), opf.authors)
        assertNull(opf.year, "Calibre stores the year 0101 without a publication date")
        assertEquals("Georges Jean Arnaud", authorName("Arnaud, Georges Jean"))
        assertNull(authorName("Unknown"), "Calibre placeholder")
        assertNull(authorName(" Neznámý "))
    }

    @Test
    fun libraryScan() {
        // Calibre: a folder with a single book, metadata.opf and cover.jpg, two formats
        val calibre = root.resolve("knihy/King, Stephen/Cerny dum (4302)")
        write(calibre.resolve("Cerny dum - Stephen King.mobi"))
        write(calibre.resolve("Cerny dum - Stephen King.epub"))
        write(calibre.resolve("cover.jpg"))
        Files.writeString(calibre.resolve("metadata.opf"), opf(title = "Černý dům", author = "Stephen King", series = null, index = null))
        // a loose EPUB with an inner OPF and a cover + a book without metadata with the author name in the folder
        val chase = root.resolve("knihy/Detektivky/Chase James Hadley")
        epub(
            chase.resolve("Kdo je Mallory - Chase.epub"),
            opf(title = "Kdo je Mallory?", author = "Chase, James Hadley", series = "Mallory", index = "2"),
        )
        write(chase.resolve("Spěte sladce - Chase.pdf"))
        write(chase.resolve("poznamka.txt"))
        val (catalog, setup, scanner) = setup()
        val lib = setup.createLibrary("Knihy", LibraryType.BOOKS, listOf(root.resolve("knihy").toString())).id
        val (scan, _) = ScanStore(db.dataSource).requestScan(lib)
        scanner.scan(lib, scan)
        assertEquals(3, catalog.counts().getValue(lib).books)
        assertEquals(
            "EPUB,MOBI",
            query(
                "SELECT string_agg(f.version, ',' ORDER BY f.id)" +
                    " FROM media_file f JOIN item i ON i.id = f.item_id WHERE i.title = 'Černý dům'",
            ),
        )
        assertEquals("Stephen King", query("SELECT p.name FROM item_person p JOIN item i ON i.id = p.item_id WHERE i.title = 'Černý dům'"))
        assertEquals(
            "cover.jpg",
            query(
                "SELECT substring(im.path from '[^/]+$')" +
                    " FROM item_image im JOIN item i ON i.id = im.item_id WHERE i.title = 'Černý dům'",
            ),
        )
        assertEquals(
            "embedded",
            query(
                "SELECT substring(im.path from '^[a-z]+')" +
                    " FROM item_image im JOIN item i ON i.id = im.item_id WHERE i.title = 'Kdo je Mallory?'",
            ),
        )
        assertEquals(
            "Chase",
            query("SELECT p.name FROM item_person p JOIN item i ON i.id = p.item_id WHERE i.title = 'Spěte sladce'"),
            "author from the name according to the folder",
        )
        assertEquals("0", query("SELECT count(*)::text FROM media_file WHERE path LIKE '%.txt'"))
        val books = BookQueries(db.dataSource)
        assertEquals(listOf("Chase", "James Hadley Chase", "Stephen King"), books.authors(lib).map { it.name })
        assertEquals(listOf("Mallory" to 1), books.series(lib).map { it.name to it.count })
        assertEquals(listOf("Kdo je Mallory?"), books.bySeries(lib, "Mallory").map { it.title })
        assertEquals(listOf("Černý dům"), books.byAuthor(lib, "Stephen King").map { it.title })
        assertNotNull(books.authors(lib).single { it.name == "Stephen King" }.coverItemId, "author tile cover")
    }

    private fun opf(
        title: String,
        author: String,
        series: String?,
        index: String?,
    ) = """
        <?xml version="1.0" encoding="utf-8"?>
        <package xmlns="http://www.idpf.org/2007/opf" version="2.0">
          <metadata xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:opf="http://www.idpf.org/2007/opf">
            <dc:title>$title</dc:title>
            <dc:creator opf:role="aut" opf:file-as="X">$author</dc:creator>
            <dc:date>1994-01-01</dc:date>
            <dc:language>cs-CZ</dc:language>
            <dc:identifier opf:scheme="ISBN">978-80-7477-123-4</dc:identifier>
            <dc:description>&lt;p&gt;Popis&lt;/p&gt;&lt;p&gt;knihy&lt;/p&gt;</dc:description>
            ${series?.let { "<meta name=\"calibre:series\" content=\"$it\"/>" }.orEmpty()}
            ${index?.let { "<meta name=\"calibre:series_index\" content=\"$it\"/>" }.orEmpty()}
            <meta name="cover" content="obal"/>
          </metadata>
          <manifest><item id="obal" href="images/obal.jpg" media-type="image/jpeg"/></manifest>
        </package>
        """.trimIndent()

    private fun epub(
        path: Path,
        opf: String,
    ) {
        Files.createDirectories(path.parent)
        ZipOutputStream(Files.newOutputStream(path)).use { zip ->
            fun put(
                name: String,
                bytes: ByteArray,
            ) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
            put("mimetype", "application/epub+zip".toByteArray())
            put(
                "META-INF/container.xml",
                (
                    "<container xmlns=\"urn:oasis:names:tc:opendocument:xmlns:container\" version=\"1.0\"><rootfiles>" +
                        "<rootfile full-path=\"OEBPS/content.opf\" media-type=\"application/oebps-package+xml\"/></rootfiles></container>"
                ).toByteArray(),
            )
            put("OEBPS/content.opf", opf.toByteArray())
            put("OEBPS/images/obal.jpg", COVER)
        }
    }

    private fun write(path: Path) {
        Files.createDirectories(path.parent)
        Files.writeString(path, "x")
    }

    private fun setup(): Triple<CatalogStore, SetupStore, LibraryScanner> {
        db = TestDatabase.fresh()
        return Triple(
            CatalogStore(db.dataSource),
            SetupStore(db.dataSource),
            LibraryScanner(CatalogStore(db.dataSource), ScanStore(db.dataSource), SetupStore(db.dataSource)),
        )
    }

    private fun query(sql: String): String? =
        db.dataSource.connection.use { c ->
            c.prepareStatement(sql).use { st -> st.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null } }
        }

    private companion object {
        val COVER = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3)
    }
}

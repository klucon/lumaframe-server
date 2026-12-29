/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library

import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale

/**
 * E-books: book = e-book files with the same base name in one folder (`Book.epub` + `Book.mobi`
 * are two formats of one book). Metadata from OPF: `Book.opf` next to the book, `metadata.opf` in a folder with a single
 * book (Calibre library), otherwise the OPF inside the EPUB. Cover: `Book.jpg`, `cover.jpg` in a folder with a single book,
 * otherwise the cover from the EPUB. Without metadata the title comes from the file name (`Title - Author` according to the author folder).
 * Fields from OPF have the source `tag` (metadata stored with the file).
 */
class BookWalker(
    private val stats: WalkStats = WalkStats(),
) {
    fun walk(root: Path): Sequence<ScannedItem> = folder(root, root, recurse = true)

    /** One top-level entry (incremental scan): a folder, or a loose file in the root. */
    fun walkTop(
        root: Path,
        top: Path,
    ): Sequence<ScannedItem> =
        when {
            !Files.exists(top) -> emptySequence()
            Files.isDirectory(top) -> folder(root, top, recurse = true)
            else -> folder(root, root, recurse = false).filter { item -> item.files.any { it.path == top } }
        }

    private fun folder(
        root: Path,
        dir: Path,
        recurse: Boolean,
    ): Sequence<ScannedItem> =
        sequence {
            if (dir != root && MediaNames.ignoredFolder(dir.fileName.toString())) return@sequence
            val entries = runCatching { Files.list(dir).use { s -> s.toList() } }.getOrDefault(emptyList())
            val files = entries.filter { Files.isRegularFile(it) }
            val books =
                files
                    .filter { MediaNames.extension(it.fileName.toString()) in EXTENSIONS }
                    .groupBy { MediaNames.baseName(it.fileName.toString()).lowercase(Locale.ROOT) }
                    .toSortedMap()
            for (group in books.values) book(dir, group, files, single = books.size == 1)?.let { yield(it) }
            if (recurse) {
                for (sub in entries
                    .filter {
                        Files.isDirectory(
                            it,
                        ) &&
                            FolderLoops.enter(dir, it)
                    }.sorted()) {
                    yieldAll(folder(root, sub, recurse = true))
                }
            }
        }

    private fun book(
        dir: Path,
        group: List<Path>,
        files: List<Path>,
        single: Boolean,
    ): ScannedItem? {
        val formats = group.sortedBy { FORMAT_ORDER.indexOf(MediaNames.extension(it.fileName.toString())) }
        val scanned = formats.mapNotNull(::scannedFile)
        if (scanned.isEmpty()) return null
        stats.filesSeen += scanned.size
        val base = MediaNames.baseName(formats.first().fileName.toString())
        val epub = formats.firstOrNull { MediaNames.extension(it.fileName.toString()) == "epub" }
        val byName = files.associateBy { it.fileName.toString().lowercase(Locale.ROOT) }

        fun sidecar(vararg names: String) = names.firstNotNullOfOrNull { byName[it.lowercase(Locale.ROOT)] }
        val opfFile = sidecar("$base.opf") ?: if (single) sidecar("metadata.opf") else null
        val inner by lazy { epub?.let(Opf::fromEpub) }
        val opf = opfFile?.let { f -> runCatching { Opf.parse(Files.readAllBytes(f)) }.getOrNull() } ?: inner
        val image =
            sidecar(*IMAGE_EXTENSIONS.map { "$base.$it" }.toTypedArray())
                ?: (if (single) sidecar(*COVERS) else null)
        val comic = formats.firstOrNull { MediaNames.extension(it.fileName.toString()) == "cbz" }
        val cover =
            image?.toString() ?: epub?.takeIf { inner?.coverEntry != null }?.let(EmbeddedCovers::of) ?: comic?.let(EmbeddedCovers::of)
        val (fileTitle, fileAuthor) = fromName(base, dir)
        // A damaged title from the metadata (lost diacritics) is replaced by the title from the file name.
        val opfTitle = opf?.title?.takeUnless(::garbled)
        val title = opfTitle ?: fileTitle
        val authors = opf?.authors?.ifEmpty { null } ?: listOfNotNull(fileAuthor)
        return ScannedItem(
            kind = KIND,
            path = dir.resolve(base).toString(),
            title = title,
            year = opf?.year,
            plot = opf?.description,
            ids = opf?.ids.orEmpty(),
            people = authors.map { ScannedPerson("author", it, null, null) },
            images = cover?.let { mapOf("poster" to it) }.orEmpty(),
            files = scanned,
            fields = fields(opf, title, opfTitle != null),
        )
    }

    private fun fields(
        opf: OpfData?,
        title: String,
        fromOpf: Boolean,
    ): Map<String, FieldValue> =
        buildMap {
            val source = if (fromOpf) "tag" else "filename"
            put("title", FieldValue(json(title), source))
            opf?.year?.let { put("year", FieldValue(it.toString(), "tag")) }
            opf?.description?.let { put("plot", FieldValue(json(it), "tag")) }
            opf?.series?.let { put("collection", FieldValue(json(it), "tag")) }
            opf?.seriesIndex?.let { put("collectionIndex", FieldValue(formatIndex(it), "tag")) }
            opf?.language?.let { Languages.normalize(it) ?: it }?.let { put("language", FieldValue(json(it), "tag")) }
            opf?.publisher?.let { put("studios", FieldValue("[${json(it)}]", "tag")) }
            opf?.subjects?.takeIf { it.isNotEmpty() }?.let { s ->
                put("tags", FieldValue(s.joinToString(",", "[", "]") { json(it) }, "tag"))
            }
        }

    private fun scannedFile(path: Path): ScannedFile? =
        runCatching {
            ScannedFile(
                path,
                Files.size(path),
                Files.getLastModifiedTime(path).toInstant(),
                version = MediaNames.extension(path.fileName.toString()).uppercase(Locale.ROOT),
            )
        }.getOrNull()

    /**
     * Title and author from a file name without metadata: `Title - Author` or `Author - Title`; the author is the part that
     * shares a word with the author folder (`Detektivky/Chase James Hadley/Spěte sladce - Chase.epub`).
     */
    private fun fromName(
        base: String,
        dir: Path,
    ): Pair<String, String?> {
        val clean = base.replace('_', ' ').replace(SPACES, " ").trim()
        val parts = clean.split(SEPARATOR, limit = 2).map { it.trim() }
        if (parts.size != 2 || parts.any { it.isEmpty() }) return clean to null
        // The author folder is usually right above the book, or one level higher (author / series / book).
        val folders = listOfNotNull(dir.fileName, dir.parent?.fileName).map { words(it.toString()) }
        val (a, b) = parts
        val author =
            folders.firstNotNullOfOrNull { folder ->
                when {
                    words(b).any { it in folder } -> authorName(b)?.let { a to it }
                    words(a).any { it in folder } -> authorName(a)?.let { b to it }
                    else -> null
                }
            }
        return author ?: (clean to null)
    }

    private fun words(text: String) =
        text
            .split(NON_WORD)
            .map(::matchKey)
            .filter { it.length >= MIN_WORD && it.any(Char::isLetter) }
            .toSet()

    private fun formatIndex(index: Double) = if (index % 1.0 == 0.0) index.toLong().toString() else index.toString()

    private fun json(text: String) =
        kotlinx.serialization.json
            .JsonPrimitive(text)
            .toString()

    companion object {
        const val KIND = "book"

        /** Order of formats: the first is the default download. */
        val FORMAT_ORDER = listOf("epub", "azw3", "mobi", "pdf", "fb2", "djvu", "azw", "cbz")
        val EXTENSIONS = FORMAT_ORDER.toSet()
        private val IMAGE_EXTENSIONS = listOf("jpg", "jpeg", "png", "webp")
        private val COVERS = arrayOf("cover.jpg", "cover.jpeg", "cover.png", "folder.jpg")
        private val SEPARATOR = Regex("\\s+[-–]\\s+")
        private val SPACES = Regex("\\s{2,}")
        private val NON_WORD = Regex("[^\\p{L}\\p{N}]+")
        private const val MIN_WORD = 3
    }
}

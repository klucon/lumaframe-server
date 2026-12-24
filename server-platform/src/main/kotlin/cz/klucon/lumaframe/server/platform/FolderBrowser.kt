/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.platform

import java.nio.file.Files
import java.nio.file.Path

/** A folder offered when choosing library folders. */
data class FolderEntry(
    val name: String,
    val path: String,
    val readable: Boolean,
)

/**
 * Contents of the browsed folder; [path] null = the roots (mounted folders).
 * [total] = number of subfolders matching the search; at most the limit of them is returned ([folders]), sorted by locale.
 */
data class FolderListing(
    val path: String?,
    val parent: String?,
    val folders: List<FolderEntry>,
    val total: Int = folders.size,
)

/** A path outside the mounted folders (or one that does not exist). */
class FolderNotAllowedException(
    message: String,
    /** Path for translating the message in the client. */
    val path: String = "",
) : IllegalArgumentException(message)

/**
 * Folder selection for libraries. The roots are the mounted file systems from /proc/self/mountinfo:
 * in Docker the volumes from compose.yaml (for example /media/movies), on a bare system the mounted disks (for example /mnt/media).
 * Browsing is allowed only inside the roots; system folders and the server's own folders (/config, /cache) are not offered.
 */
class FolderBrowser(
    private val excluded: List<Path>,
    private val systemPrefixes: List<String> = SYSTEM_PREFIXES,
    private val mountInfo: () -> String = { Files.readString(Path.of("/proc/self/mountinfo")) },
) {
    fun roots(): List<Path> =
        parseMounts(mountInfo())
            .asSequence()
            .filter { (point, type) -> type in REAL_FILESYSTEMS || type.startsWith("fuse.") }
            .map { it.first }
            .filter { point -> point != "/" && systemPrefixes.none { point == it || point.startsWith("$it/") } }
            .map { Path.of(it).normalize() }
            .filter { Files.isDirectory(it) }
            .filter { point -> excluded.none { ex -> point == ex.normalize() } }
            .distinct()
            .sorted()
            .toList()

    /**
     * Subfolders of [path] (without hidden and excluded ones). [query] filters by name ignoring letter case
     * and diacritics; at most [limit] entries are returned so that a folder with 100,000 movies does not flood the server or browser.
     */
    fun list(
        path: String?,
        query: String? = null,
        limit: Int = DEFAULT_LIMIT,
    ): FolderListing {
        val roots = roots()
        if (path.isNullOrBlank()) return FolderListing(null, null, roots.map { entry(it, it.toString()) })
        val dir = runCatching { Path.of(path).normalize() }.getOrNull()
        val root = dir?.let { d -> roots.firstOrNull { inside(d, it) } }
        // Not even an explicit path may lead into an excluded folder (configuration, cache, add-ons) below a mounted disk.
        val allowed = dir != null && root != null && excluded.none { ex -> under(dir, ex.normalize()) }
        if (!allowed || !Files.isDirectory(dir)) {
            throw FolderNotAllowedException("Folder '$path' is not in the server's mounted folders", path)
        }
        val needle = query?.trim()?.takeIf { it.isNotEmpty() }?.let(::fold)
        val excludedDirs = excluded.map { it.normalize() }
        // Names first (a fast directory read), then the "is a folder" check and the sort key in parallel:
        // for a folder with 100,000 movies that is hundreds of thousands of system calls and comparisons.
        val names =
            runCatching { Files.newDirectoryStream(dir).use { stream -> stream.map { it.fileName.toString() } } }
                .getOrDefault(emptyList())
        val keyed =
            names
                .parallelStream()
                .filter { name -> !name.startsWith(".") && (needle == null || needle in fold(name)) }
                .map { dir.resolve(it) }
                .filter { child -> Files.isDirectory(child) && child.normalize() !in excludedDirs }
                .map { it to localCollator.get().getCollationKey(it.fileName.toString()) }
                .toList()
        val shown = keyed.sortedBy { it.second }.take(limit.coerceIn(1, MAX_LIMIT)).map { entry(it.first, it.first.fileName.toString()) }
        val parent = if (dir == root) null else dir.parent?.toString()
        return FolderListing(dir.toString(), parent, shown, keyed.size)
    }

    /** Search text: lower case without diacritics ("Žluťoučký" → "zlutoucky"). */
    private fun fold(text: String): String =
        java.text.Normalizer
            .normalize(text.lowercase(), java.text.Normalizer.Form.NFD)
            .replace(DIACRITICS, "")

    /** Is [dir] inside the excluded folder [ex], by path or after resolving links? */
    private fun under(
        dir: Path,
        ex: Path,
    ): Boolean = dir.startsWith(ex) || runCatching { dir.toRealPath().startsWith(ex.toRealPath()) }.getOrDefault(false)

    /** Is [dir] inside [root]? Also compares real paths so that a symbolic link cannot lead out of the root. */
    private fun inside(
        dir: Path,
        root: Path,
    ): Boolean {
        val real = runCatching { dir.toRealPath() }.getOrNull()
        val realRoot = runCatching { root.toRealPath() }.getOrNull()
        return dir.startsWith(root) && real != null && realRoot != null && real.startsWith(realRoot)
    }

    private fun entry(
        dir: Path,
        name: String,
    ) = FolderEntry(name, dir.toString(), Files.isReadable(dir) && Files.isExecutable(dir))

    companion object {
        private val collator = java.text.Collator.getInstance(java.util.Locale.forLanguageTag("cs"))

        // Collator is not thread-safe – each thread has its own copy (keys are comparable across copies).
        private val localCollator: ThreadLocal<java.text.Collator> = ThreadLocal.withInitial { collator.clone() as java.text.Collator }
        private val DIACRITICS = Regex("\\p{Mn}+")

        /** Default and maximum number of returned folders. */
        const val DEFAULT_LIMIT = 500
        const val MAX_LIMIT = 2000

        private val REAL_FILESYSTEMS =
            setOf(
                "ext2",
                "ext3",
                "ext4",
                "xfs",
                "btrfs",
                "zfs",
                "f2fs",
                "jfs",
                "reiserfs",
                "ntfs",
                "ntfs3",
                "exfat",
                "vfat",
                "fuseblk",
                "nfs",
                "nfs4",
                "cifs",
                "smb3",
                "9p",
                "virtiofs",
            )

        // /var contains system data (logs, Docker, cache) – even when mounted from another disk, it is not media.
        val SYSTEM_PREFIXES =
            listOf(
                "/proc",
                "/sys",
                "/dev",
                "/run",
                "/boot",
                "/etc",
                "/var",
                "/snap",
                "/tmp",
                "/usr",
                "/lib",
            )

        /** Pairs (mount point, file system type) from the /proc/self/mountinfo format. */
        fun parseMounts(text: String): List<Pair<String, String>> =
            text
                .lineSequence()
                .mapNotNull { line ->
                    val fields = line.split(' ')
                    val separator = fields.indexOf("-")
                    if (separator < 0 || fields.size < separator + 2 || fields.size < 5) {
                        null
                    } else {
                        unescape(fields[4]) to fields[separator + 1]
                    }
                }.toList()

        // Spaces and other characters are written in octal in mountinfo (\040 = space).
        private fun unescape(value: String): String =
            Regex("""\\([0-7]{3})""").replace(value) {
                it.groupValues[1]
                    .toInt(8)
                    .toChar()
                    .toString()
            }
    }
}

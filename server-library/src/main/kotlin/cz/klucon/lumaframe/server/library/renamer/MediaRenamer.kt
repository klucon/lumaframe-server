/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library.renamer

import cz.klucon.lumaframe.server.storage.RenameEpisode
import cz.klucon.lumaframe.server.storage.RenameFile
import cz.klucon.lumaframe.server.storage.RenameOp
import cz.klucon.lumaframe.server.storage.RenamePlanStore
import cz.klucon.lumaframe.server.storage.RenameTitle
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Duration
import kotlin.math.abs

/**
 * Renaming according to templates:
 * - movie: folder `Title (year) {tmdb-ID}`, file `Title (year) {tmdb-ID} - 2160p.mkv` (parts ` part1`),
 * - series: folder `Title (year) {tmdb-ID}`, seasons `Season 01` (specials `Season 00`),
 *   episode `Series - S01E01 - Episode title.mkv` (range `S01E02-E03`),
 * - companion files with the same name prefix (NFO, images, subtitles `.en.forced.srt`) go with the media.
 *
 * The plan shows every rename before → after with a reason; collisions (the target exists, two files for one name) block
 * the whole title. Applied only on the administrator's command: only renames on the same disk (rename, no copying), a file
 * changed since planning is skipped, every step is written to the log right away. Undo goes step by step backwards.
 * Empty original folders are not deleted.
 */
class MediaRenamer(
    private val store: RenamePlanStore,
    /** After applying or undoing: rescan the library. */
    private val onChanged: (Long) -> Unit = {},
) {
    /** Creates a plan for the library; returns the plan id (an empty plan = everything already matches the template). */
    fun plan(libraryId: Long): Long = store.create(libraryId, ops(libraryId))

    /**
     * Media check (scheduled task): new proposals for all libraries. Unapplied proposals of older automatic plans
     * become stale; a rejected title with the same proposal is not offered again. Returns the number of titles with a proposal.
     */
    fun checkAll(onProgress: (Int, Int) -> Unit = { _, _ -> }): Int {
        val libraries = store.proposals.checkedLibraries()
        return libraries.withIndex().sumOf { (i, lib) ->
            onProgress(i, libraries.size)
            check(lib)
        }
    }

    /**
     * Inbox (scheduled task): libraries whose identified titles in the inbox changed since the last check get new
     * proposals (filing can be accepted in the Media manager). Returns the number of titles with a proposal.
     */
    fun checkInboxes(): Int =
        store.proposals.checkedLibraries().sumOf { lib ->
            val inbox = store.libraryInbox(lib)
            val state =
                inbox?.let { dir ->
                    store
                        .titles(
                            lib,
                        ).filter { it.path.startsWith(dir.trimEnd('/') + "/") }
                        .joinToString("\n") { "${it.itemId} ${it.tmdb} ${it.path}" }
                }
            if (state.isNullOrEmpty() || inboxState[lib] == state) {
                0
            } else {
                inboxState[lib] = state
                check(lib)
            }
        }

    /** The last checked inbox state per library – without a change, no new proposals are created. */
    private val inboxState = java.util.concurrent.ConcurrentHashMap<Long, String>()

    fun check(libraryId: Long): Int {
        store.proposals.autoPlans(libraryId).forEach { old ->
            store.setOpStatus(old, null, "planned", "stale")
            store.setOpStatus(old, null, "rejected", "stale")
            updateStatus(old)
        }
        val ops = ops(libraryId)
        if (ops.isEmpty()) return 0
        val id = store.create(libraryId, ops, auto = true)
        val rejected = store.proposals.rejections()
        val byItem = ops.filter { it.status == "planned" && it.itemId != null }.groupBy { it.itemId!! }
        byItem.forEach { (item, own) -> if (rejected[item] == fingerprint(own)) store.setOpStatus(id, listOf(item), "planned", "rejected") }
        updateStatus(id)
        return byItem.size - byItem.keys.count { rejected[it] == fingerprint(byItem.getValue(it)) }
    }

    /** Rejects the proposals of titles (remembers the fingerprint), or offers them again ([restore]). */
    fun reject(
        planId: Long,
        items: Set<Long>,
        restore: Boolean = false,
    ) {
        val ops = store.ops(planId).filter { it.itemId in items }
        items.forEach { item ->
            val own = ops.filter { it.itemId == item && it.status == if (restore) "rejected" else "planned" }
            if (own.isNotEmpty()) store.proposals.setRejection(item, if (restore) null else fingerprint(own))
        }
        store.setOpStatus(planId, items, if (restore) "rejected" else "planned", if (restore) "planned" else "rejected")
        updateStatus(planId)
    }

    private fun ops(libraryId: Long): List<RenameOp> {
        val ops = mutableListOf<RenameOp>()
        val claimed = mutableSetOf<String>()
        val roots = store.libraryFolders(libraryId).map { Path.of(it).normalize() }.toSet()
        val inbox = store.libraryInbox(libraryId)?.let { Path.of(it).normalize() }
        val titles = store.titles(libraryId)
        val incoming = { t: RenameTitle -> inbox != null && Path.of(t.path).normalize().startsWith(inbox) }
        // Titles already in the library – inbox files with the same TMDB ID are filed with them.
        val placed = titles.filterNot(incoming).associateBy { it.kind to it.tmdb }
        for (title in titles) {
            // Without a year the template does not work; files no longer on disk (renamed, the scan has not run yet) are skipped.
            val missing = (title.files + title.episodes.flatMap { it.files }).any { !Files.exists(Path.of(it.path)) }
            if (title.year == null || missing) continue
            val own =
                runCatching {
                    when {
                        incoming(title) -> intake(title, placed[title.kind to title.tmdb], roots, inbox!!)
                        title.kind == "movie" -> movie(title, roots)
                        else -> series(title)
                    }
                }.getOrDefault(emptyList())
            val problem =
                own.firstNotNullOfOrNull { op ->
                    if (!inside(op.target, roots + listOfNotNull(inbox))) "Target outside library" else collision(op, claimed, own)
                }
            own.forEach { op ->
                val final = if (problem != null) op.copy(status = "blocked", message = problem) else op
                if (problem == null) claimed += op.target
                ops += final.copy(n = ops.size + 1)
            }
        }
        return ops
    }

    // ---- film -----------------------------------------------------------------------------------------------

    private fun movie(
        t: RenameTitle,
        roots: Set<Path>,
    ): List<RenameOp> {
        val root = Path.of(t.path)
        val folder = if (Files.isDirectory(root)) root else root.parent
        val base = RenameTemplates.movieBase(t.title, t.year!!, t.tmdb)
        val parts =
            t.files
                .map { it.part }
                .distinct()
                .size > 1
        val ops = mutableListOf<RenameOp>()
        for (file in t.files) {
            val path = Path.of(file.path)
            if (path.parent != folder) continue
            val name = base + RenameTemplates.versionSuffix(file) + (if (parts) " part${file.part}" else "")
            ops += fileOps(t, path, name, "movie-template")
        }
        // The movie's own folder (not the library root, no other video in the folder) gets a name according to the template.
        val own = t.files.map { Path.of(it.path) }.toSet()
        val others =
            runCatching {
                Files.list(folder).use { s ->
                    s.anyMatch { p ->
                        p !in own &&
                            cz.klucon.lumaframe.server.library.MediaNames
                                .isVideo(p.fileName.toString())
                    }
                }
            }.getOrDefault(true)
        if (folder.normalize() !in roots && !others) folderOp(t, folder, base)?.let { ops += it }
        return ops
    }

    // ---- inbox ----------------------------------------------------------------------------------------------

    /**
     * A title from the "inbox" folder: moved into the library according to the template. If a title with the same TMDB ID is already
     * in the library, the files go into its folder (episodes into the season folder); otherwise the title's own folder from the inbox
     * is renamed and moved as a whole into the first library root (with images and NFO). Loose files in the inbox root get a new folder.
     */
    private fun intake(
        t: RenameTitle,
        existing: RenameTitle?,
        roots: Set<Path>,
        inbox: Path,
    ): List<RenameOp> {
        val root = roots.minOrNull() ?: return emptyList()
        val base = RenameTemplates.movieBase(t.title, t.year!!, t.tmdb)
        val start = Path.of(t.path)
        val home = existing?.let { e -> Path.of(e.path).let { if (Files.isDirectory(it)) it else it.parent } }
        val folder = (if (Files.isDirectory(start)) start else start.parent).takeIf { it != inbox && it.parent != null }
        val moveFolder = home == null && folder != null && (t.kind != "movie" || onlyOwnVideos(folder, t))
        return if (moveFolder) {
            val inPlace = if (t.kind == "movie") movie(t, roots + inbox) else series(t)
            inPlace.filterNot { it.kind == "folder" && it.source == folder.toString() } +
                folderRename(t, folder, root.resolve(base), "inbox")
        } else {
            intakeFiles(t, base, home ?: root.resolve(base))
        }
    }

    /** Files of an inbox title (with companions) into the folder [target] – a new one or that of a title already in the library. */
    private fun intakeFiles(
        t: RenameTitle,
        base: String,
        target: Path,
    ): List<RenameOp> {
        if (t.kind == "movie") {
            val parts =
                t.files
                    .map { it.part }
                    .distinct()
                    .size > 1
            return t.files.flatMap { f ->
                val name = base + RenameTemplates.versionSuffix(f) + (if (parts) " part${f.part}" else "")
                fileOps(t, Path.of(f.path), name, "inbox", target)
            }
        }
        val seriesName = RenameTemplates.clean(t.title)
        return t.episodes.flatMap { ep ->
            ep.files.flatMap { f ->
                val path = Path.of(f.path)
                val name =
                    RenameTemplates.episodeName(seriesName, ep.copy(title = episodeTitle(ep, path))) + RenameTemplates.episodeVersion(f)
                fileOps(t, path, name, "inbox", seasonDir(target, ep.season))
            }
        }
    }

    // ---- series ---------------------------------------------------------------------------------------------

    private fun series(t: RenameTitle): List<RenameOp> {
        val dir = Path.of(t.path)
        if (!Files.isDirectory(dir)) return emptyList()
        val seriesName = RenameTemplates.clean(t.title)
        val ops = mutableListOf<RenameOp>()
        val seasonDirs = mutableMapOf<Path, Int>()
        val homes = seasonHomes(t, dir)
        for (ep in t.episodes) {
            for (file in ep.files) {
                val path = Path.of(file.path)
                val name =
                    RenameTemplates.episodeName(seriesName, ep.copy(title = episodeTitle(ep, path))) + RenameTemplates.episodeVersion(file)
                val parent = path.parent
                val inSeasonFolder = parent.parent == dir && !ep.mapped
                if (inSeasonFolder) seasonDirs.merge(parent, ep.season) { a, b -> if (a == b) a else -1 }
                // An episode directly in the series folder and a manually assigned episode go into their season folder (created on apply).
                val home = homes[ep.season].takeIf { ep.mapped }
                val targetDir = if (inSeasonFolder) parent else home ?: dir.resolve(RenameTemplates.seasonFolder(ep.season))
                ops += fileOps(t, path, name, "episode-template", targetDir)
            }
        }
        for ((folder, season) in seasonDirs) {
            if (season < 0) continue // seasons mixed in one folder – the folder is not renamed
            val wanted = folder.resolveSibling(RenameTemplates.seasonFolder(season))
            if (folder != wanted) ops += folderRename(t, folder, wanted, "season-folder")
        }
        folderOp(t, dir, RenameTemplates.movieBase(t.title, t.year!!, t.tmdb))?.let { ops += it }
        return ops
    }

    // ---- common ---------------------------------------------------------------------------------------------

    /** A media file and its companion files (same name prefix) into [targetDir] under the new base name [base]. */
    private fun fileOps(
        t: RenameTitle,
        path: Path,
        base: String,
        reason: String,
        targetDir: Path = path.parent,
    ): List<RenameOp> {
        val oldBase = path.fileName.toString().substringBeforeLast('.')
        val ext = path.fileName.toString().substringAfterLast('.', "")
        val main = targetDir.resolve(if (ext.isEmpty()) base else "$base.$ext")
        val ops = mutableListOf<RenameOp>()
        if (main != path) ops += fileOp(t, path, main, reason)
        sidecars(path, oldBase).forEach { side ->
            val target = targetDir.resolve(base + side.fileName.toString().substring(oldBase.length))
            if (target != side) ops += fileOp(t, side, target, "sidecar")
        }
        return ops
    }

    // ---- apply and undo --------------------------------------------------------------------------------------

    /**
     * Applies the plan, or only the titles [items] (one movie at a time); returns the number of applied operations. A title
     * whose step fails is not renamed any further. The plan stays open while it has unapplied titles.
     * Plans are applied and undone one at a time – concurrency would overwrite the state of a finished operation. */
    @Synchronized
    fun apply(
        planId: Long,
        items: Set<Long>? = null,
    ): Int {
        val plan = store.plan(planId)?.takeIf { it.status == "planned" } ?: return 0
        val folders =
            (store.libraryFolders(plan.libraryId) + listOfNotNull(store.libraryInbox(plan.libraryId))).map { Path.of(it).normalize() }
        val failed = mutableSetOf<Long?>()
        var done = 0
        for (op in store.ops(planId).filter { it.status == "planned" && (items == null || it.itemId in items) }) {
            val refused = refusal(op, failed, folders)
            if (refused != null) {
                store.opResult(planId, op.n, refused.first, refused.second)
                failed += op.itemId
                continue
            }
            val created = missingDirs(Path.of(op.target).parent)
            val (status, message) = move(op, Path.of(op.source), Path.of(op.target), checkChange = true)
            if (status != "done") created.asReversed().forEach(::removeIfEmpty)
            store.opResult(planId, op.n, status, message, if (status == "done") created.map { it.toString() } else emptyList())
            if (status == "done") done++ else failed += op.itemId
        }
        updateStatus(planId)
        onChanged(plan.libraryId)
        return done
    }

    /** Undoes applied operations (of the whole plan, or only of the titles [items]) in reverse order; returns how many. */
    @Synchronized
    fun undo(
        planId: Long,
        items: Set<Long>? = null,
    ): Int {
        val plan = store.plan(planId)?.takeIf { it.status != "discarded" } ?: return 0
        var undone = 0
        val failed = mutableSetOf<Long?>()
        for (op in store.ops(planId).filter { it.status == "done" && (items == null || it.itemId in items) }.asReversed()) {
            // After a step of a title that was not undone, its earlier steps stay applied – the undo can be repeated.
            if (op.itemId in failed) continue
            val (status, message) = move(op, Path.of(op.target), Path.of(op.source), checkChange = false)
            if (status != "done") failed += op.itemId
            val left = if (status == "done") emptyList() else op.createdDirs
            store.opResult(planId, op.n, if (status == "done") "undone" else "done", message ?: "undone", left)
            if (status == "done") {
                undone++
                op.createdDirs.asReversed().forEach { removeIfEmpty(Path.of(it)) }
            }
        }
        updateStatus(planId)
        onChanged(plan.libraryId)
        return undone
    }

    /**
     * Plan state from its operations: something left to apply → planned; nothing applied and something undone → undone;
     * everything applied without errors → applied; otherwise partial.
     */
    private fun updateStatus(planId: Long) {
        val states = store.ops(planId).map { it.status }.filter { it !in setOf("blocked", "rejected", "stale") }
        val status =
            when {
                states.isEmpty() -> if (store.ops(planId).any { it.status == "rejected" }) "planned" else "discarded"
                "planned" in states -> "planned"
                "done" !in states && "undone" in states -> "undone"
                states.all { it == "done" } -> "applied"
                else -> "partial"
            }
        store.setStatus(planId, status)
    }

    private fun move(
        op: RenameOp,
        from: Path,
        to: Path,
        checkChange: Boolean,
    ): Pair<String, String?> =
        when {
            !Files.exists(from) -> "failed" to "The source no longer exists"
            checkChange && op.kind == "file" && changed(op, from) -> "skipped" to "The file changed since planning"
            Files.exists(to) && !sameFile(from, to) -> "skipped" to "The target already exists"
            else ->
                try {
                    Files.createDirectories(to.parent)
                    // Only renames within one disk – a move between disks (EXDEV) is refused, no copying.
                    Files.move(from, to, StandardCopyOption.ATOMIC_MOVE)
                    "done" to null
                } catch (_: AtomicMoveNotSupportedException) {
                    "failed" to "The target is on another disk – no moves between disks"
                } catch (e: IOException) {
                    "failed" to (e.message ?: e.javaClass.simpleName).take(MAX_MESSAGE)
                }
        }

    private companion object {
        const val MAX_MESSAGE = 300
    }
}

/**
 * Episode title only from our own data: a manual edit, the NFO, or the file name. The title from TMDB is not used – the
 * provider's episode numbering may not match (Bakaláři according to ČSFD), and files would get wrong titles.
 */
private fun episodeTitle(
    ep: RenameEpisode,
    path: Path,
): String {
    if (ep.titleSource != "provider") return ep.title
    val base = path.fileName.toString().substringBeforeLast('.')
    return (
        cz.klucon.lumaframe.server.library.EpisodeNames
            .place(base, ep.season)
            ?.title
    ).orEmpty()
}

/** Season folders by episodes numbered from the file – manually assigned episodes belong there too. */
private fun seasonHomes(
    t: RenameTitle,
    dir: Path,
): Map<Int, Path> =
    t.episodes
        .filterNot { it.mapped }
        .flatMap { ep -> ep.files.map { ep.season to Path.of(it.path).parent } }
        .filter { (_, folder) -> folder.parent == dir }
        .toMap()

/** Separator after the base name of a companion file (`Movie.nfo`, `Movie-poster.jpg`, `Movie.en.srt`). */
private val SEPARATORS = setOf('.', '-', '_', ' ')

private fun collision(
    op: RenameOp,
    claimed: Set<String>,
    own: List<RenameOp>,
): String? {
    val target = Path.of(op.target)
    val movedAway = own.any { it.source == op.target }
    return when {
        op.target in claimed || own.count { it.target == op.target } > 1 -> "Two files would get the same name"
        Files.exists(target) && !movedAway && !sameFile(Path.of(op.source), target) -> "The target already exists: ${target.fileName}"
        else -> null
    }
}

/** Files in the same folder whose name starts with the media base name followed by a separator (`.`, `-`, `_`, space). */
private fun sidecars(
    media: Path,
    base: String,
): List<Path> =
    runCatching {
        Files.list(media.parent).use { s ->
            s
                .filter { p ->
                    val n = p.fileName.toString()
                    p != media &&
                        Files.isRegularFile(p) &&
                        n.length > base.length &&
                        n.startsWith(base) &&
                        n[base.length] in SEPARATORS &&
                        !cz.klucon.lumaframe.server.library.MediaNames
                            .isVideo(n)
                }.sorted()
                .toList()
        }
    }.getOrDefault(emptyList())

private fun fileOp(
    t: RenameTitle,
    source: Path,
    target: Path,
    reason: String,
) = RenameOp(
    0,
    t.itemId,
    t.title,
    "file",
    source.toString(),
    target.toString(),
    reason,
    runCatching { Files.size(source) }.getOrNull(),
    runCatching { Files.getLastModifiedTime(source).toInstant() }.getOrNull(),
)

private fun folderOp(
    t: RenameTitle,
    folder: Path,
    name: String,
): RenameOp? = folder.resolveSibling(name).takeIf { it != folder }?.let { folderRename(t, folder, it, "folder-template") }

private fun folderRename(
    t: RenameTitle,
    source: Path,
    target: Path,
    reason: String,
) = RenameOp(0, t.itemId, t.title, "folder", source.toString(), target.toString(), reason)

/** Fingerprint of a title proposal: sources and targets of its operations – the same proposal = the same fingerprint. */
private fun fingerprint(ops: List<RenameOp>): String {
    val text = ops.sortedBy { it.source }.joinToString("\n") { it.source + ">" + it.target }
    return java.security.MessageDigest
        .getInstance("SHA-256")
        .digest(text.toByteArray())
        .joinToString("") { "%02x".format(it) }
}

private fun sameFile(
    a: Path,
    b: Path,
) = runCatching { Files.isSameFile(a, b) }.getOrDefault(false)

private fun changed(
    op: RenameOp,
    path: Path,
): Boolean =
    runCatching {
        (op.size != null && Files.size(path) != op.size) ||
            // The database rounds time to microseconds – the same file = a difference below 1 ms.
            op.modified?.let { abs(Duration.between(it, Files.getLastModifiedTime(path).toInstant()).toMillis()) >= 1 } == true
    }.getOrDefault(true)

/** Name templates. */
object RenameTemplates {
    /** Fallback episode title from the file number; for a manually assigned episode the number does not apply. */
    private val PLACEHOLDER = Regex("Episode \\d+", RegexOption.IGNORE_CASE)

    private val TMDB_ID = Regex("\\d{1,12}")
    private val INVALID = Regex("[\\\\/*?\"<>|\\p{Cntrl}]")
    private val SPACES = Regex("\\s{2,}")
    private const val MAX_NAME = 180
    private const val UHD = 3200
    private const val FULL_HD = 1700
    private const val HD = 1100

    /** Text safe as a file name: `:` → ` -`, forbidden characters removed, no dots or spaces at the end. */
    fun clean(text: String): String =
        text
            .replace(Regex("\\s*:\\s*"), " - ")
            .replace(INVALID, "")
            .replace(SPACES, " ")
            .trim()
            .trimEnd('.', ' ')
            .take(MAX_NAME)

    /** The TMDB ID is a number; anything else (for example a forged NFO with `../`) never gets into the path. */
    fun movieBase(
        title: String,
        year: Int,
        tmdb: String,
    ): String {
        require(TMDB_ID.matches(tmdb)) { "Invalid TMDB ID" }
        return "${clean(title)} ($year) {tmdb-$tmdb}"
    }

    fun seasonFolder(season: Int) = "Season %02d".format(season)

    /** ` - 2160p`: the version from the file, otherwise the resolution by picture width; unknown = nothing. */
    fun versionSuffix(file: RenameFile): String {
        val label =
            file.version?.let(::clean)?.ifEmpty { null } ?: file.width?.let {
                when {
                    it >= UHD -> "2160p"
                    it >= FULL_HD -> "1080p"
                    it >= HD -> "720p"
                    else -> "SD"
                }
            }
        return label?.let { " - $it" }.orEmpty()
    }

    /** For an episode only a version given in the file name (episodes usually have no versions). */
    fun episodeVersion(file: RenameFile): String =
        file.version
            ?.let(::clean)
            ?.ifEmpty { null }
            ?.let { " - $it" }
            .orEmpty()

    fun episodeName(
        series: String,
        ep: RenameEpisode,
    ): String {
        val number = "S%02dE%02d".format(ep.season, ep.episode) + (ep.episodeEnd?.let { "-E%02d".format(it) }.orEmpty())
        val title =
            clean(ep.title).takeUnless {
                it.isEmpty() ||
                    it.equals("Episode ${ep.episode}", true) ||
                    (ep.mapped && it.matches(PLACEHOLDER))
            }
        return listOfNotNull(series, number, title).joinToString(" - ")
    }
}

/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.library.writer.NfoMerge
import cz.klucon.lumaframe.server.library.writer.NfoValues
import cz.klucon.lumaframe.server.playback.RecordingFiles
import cz.klucon.lumaframe.server.storage.Recording
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Recording files: `Show/Show - 2026-12-14 20-15 - Channel.mkv`, next to it an NFO and a thumbnail. Partial data is in a hidden
 * folder on the same disk, so the library does not see it and the finished file is only renamed.
 */
internal class RecordingOutput(
    private val tools: RecordingFiles,
    private val zone: ZoneId = ZoneId.systemDefault(),
) {
    fun work(
        folder: Path,
        id: Long,
    ): Path = folder.resolve(WORK).resolve(id.toString())

    fun parts(work: Path): List<Path> =
        if (Files.isDirectory(work)) {
            Files.list(work).use { files ->
                files.filter { it.fileName.toString().endsWith(".ts") && Files.size(it) > 0 }.sorted().toList()
            }
        } else {
            emptyList()
        }

    fun nextPart(work: Path): Path {
        Files.createDirectories(work)
        val last = Files.list(work).use { files -> files.filter { it.fileName.toString().endsWith(".ts") }.count() }
        return work.resolve("part-%04d.ts".format(last + 1))
    }

    /** Saves the recording to [folder]; returns the file and its duration, null = joining failed (the parts stay). */
    fun save(
        r: Recording,
        folder: Path,
        before: Duration,
    ): Pair<Path, Double?>? {
        val work = work(folder, r.id)
        val target = target(r, folder)
        if (!tools.join(parts(work), work, target)) return null
        val base = target.fileName.toString().removeSuffix(".mkv")
        NfoMerge.merge(null, "movie", nfo(r))?.let { Files.writeString(target.resolveSibling("$base.nfo"), it.text) }
        val seconds = tools.seconds(target)
        val at = before.plus(Duration.between(r.start, r.stop).dividedBy(THUMB_AT)).seconds
        tools.thumbnail(target, target.resolveSibling("$base-thumb.jpg"), if (seconds != null && at > seconds) 0 else at)
        clean(work)
        return target to seconds
    }

    /** Deletes the recording file with the NFO and thumbnail and after the last recording also the empty show folder. */
    fun delete(file: Path) {
        val base = file.fileName.toString().removeSuffix(".mkv")
        listOf(file, file.resolveSibling("$base.nfo"), file.resolveSibling("$base-thumb.jpg")).forEach(Files::deleteIfExists)
        val parent = file.parent
        if (Files.isDirectory(parent) && Files.list(parent).use { it.findAny().isEmpty }) Files.deleteIfExists(parent)
    }

    /** The working folder of one recording: only files the server created itself. */
    fun clean(work: Path) {
        if (!Files.isDirectory(work)) return
        Files
            .list(work)
            .use { files -> files.toList() }
            .filter { Files.isRegularFile(it) }
            .forEach(Files::deleteIfExists)
        runCatching { Files.deleteIfExists(work) }
    }

    private fun target(
        r: Recording,
        folder: Path,
    ): Path {
        val show = RecordingFiles.safeName(r.programme.title)
        val name = "$show - ${FILE_TIME.format(r.start.atZone(zone))} - ${RecordingFiles.safeName(r.stationName)}"
        val dir = folder.resolve(show)
        return generateSequence(1) { it + 1 }
            .map { dir.resolve(if (it == 1) "$name.mkv" else "$name ($it).mkv") }
            .first { !Files.exists(it) }
    }

    private fun nfo(r: Recording): NfoValues {
        val p = r.programme
        val day = r.start.atZone(zone)
        val detail = listOfNotNull(p.episode, p.subtitle).joinToString(" ").ifEmpty { null }
        return NfoValues(
            title = listOfNotNull(p.title, detail).joinToString(" – ") + " (" + TITLE_DAY.format(day) + ")",
            year = day.year,
            plot = p.description,
            premiered = day.toLocalDate().toString(),
            genres = listOfNotNull(p.category),
            studios = listOf(r.stationName),
        )
    }

    private companion object {
        const val WORK = ".lumaframe-recording"
        const val THUMB_AT = 4L
        val FILE_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH-mm")
        val TITLE_DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("d. M. yyyy")
    }
}

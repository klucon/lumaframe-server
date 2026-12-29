/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.ProfileService
import cz.klucon.lumaframe.server.storage.ExportedItem
import cz.klucon.lumaframe.server.storage.LibraryExportQueries
import io.ktor.http.ContentDisposition
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.time.Instant
import java.time.LocalDate

/** A library catalogue export: titles, metadata and my watch state, no media files. */
@Serializable
data class LibraryExportResponse(
    val format: String = "lumaframe.library",
    val version: Int = 1,
    val exportedAt: String,
    val library: LibraryExportLibrary,
    val items: List<LibraryExportItem>,
)

@Serializable
data class LibraryExportLibrary(
    val id: Long,
    val name: String,
    val type: String,
)

@Serializable
data class LibraryExportItem(
    val id: Long,
    val kind: String,
    val title: String,
    val originalTitle: String?,
    val year: Int?,
    val plot: String?,
    val addedAt: String,
    val genres: List<String>,
    val externalIds: Map<String, String>,
    val episodes: Int?,
    val watchedEpisodes: Int?,
    val played: Boolean,
    val playCount: Int,
    val lastPlayedAt: String?,
    val positionMs: Long,
)

private val exportJson =
    Json {
        prettyPrint = true
        encodeDefaults = true
    }

internal fun Route.libraryExportRoutes(
    queries: LibraryExportQueries,
    profiles: ProfileService,
    auth: AuthService,
) {
    get("/api/v1/libraries/{id}/export") {
        val session =
            auth.sessionOf(call)
                ?: return@get call.respondProblem(HttpStatusCode.Unauthorized, "unauthorized", "You are not signed in")
        val id = call.parameters["id"]?.toLongOrNull()
        val library =
            profiles.visibleLibraries(session).firstOrNull { it.id == id }
                ?: return@get call.respondProblem(HttpStatusCode.NotFound, "not-found", "The library does not exist", "library")
        val csv = call.request.queryParameters["format"] == "csv"
        val items = withContext(Dispatchers.IO) { queries.export(library.id, session.user.id, session.profileId) }
        val name = "${library.name.fileName()}-${LocalDate.now()}.${if (csv) "csv" else "json"}"
        call.response.header(
            HttpHeaders.ContentDisposition,
            ContentDisposition.Attachment.withParameter(ContentDisposition.Parameters.FileName, name).toString(),
        )
        if (csv) {
            call.respondText(items.toCsv(), ContentType.Text.CSV.withParameter("charset", "utf-8"))
        } else {
            val body =
                LibraryExportResponse(
                    exportedAt = Instant.now().toString(),
                    library = LibraryExportLibrary(library.id, library.name, library.type.code),
                    items = items.map { it.toResponse() },
                )
            call.respondText(exportJson.encodeToString(LibraryExportResponse.serializer(), body), ContentType.Application.Json)
        }
    }
}

private fun ExportedItem.toResponse() =
    LibraryExportItem(
        id,
        kind,
        title,
        originalTitle,
        year,
        plot,
        addedAt.toString(),
        genres,
        externalIds,
        episodes,
        watchedEpisodes,
        played,
        playCount,
        lastPlayedAt?.toString(),
        positionMs,
    )

/** A file name safe on every system; letters with diacritics stay. */
private fun String.fileName() = replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]+"), "_").trim().ifEmpty { "library" }.take(MAX_EXPORT_NAME)

/** CSV (RFC 4180) with a BOM so spreadsheets open UTF-8 correctly; lists are separated by "; ". */
internal fun List<ExportedItem>.toCsv(): String =
    buildString {
        append('\uFEFF')
        appendLine(CSV_HEADER.joinToString(","))
        for (i in this@toCsv) {
            val cells =
                listOf(
                    i.id.toString(),
                    i.kind,
                    i.title,
                    i.originalTitle.orEmpty(),
                    i.year?.toString().orEmpty(),
                    i.genres.joinToString("; "),
                    i.externalIds.entries.joinToString("; ") { "${it.key}=${it.value}" },
                    i.episodes?.toString().orEmpty(),
                    i.watchedEpisodes?.toString().orEmpty(),
                    i.played.toString(),
                    i.playCount.toString(),
                    i.lastPlayedAt?.toString().orEmpty(),
                    i.addedAt.toString(),
                )
            appendLine(cells.joinToString(",") { it.csvCell() })
        }
    }

private fun String.csvCell(): String {
    // A leading =, +, - or @ would run as a formula in spreadsheets (CSV injection).
    val safe = if (isNotEmpty() && first() in "=+-@") "'$this" else this
    return if (safe.any { it in ",\"\r\n" }) "\"" + safe.replace("\"", "\"\"") + "\"" else safe
}

private val CSV_HEADER =
    listOf(
        "id",
        "kind",
        "title",
        "originalTitle",
        "year",
        "genres",
        "externalIds",
        "episodes",
        "watchedEpisodes",
        "played",
        "playCount",
        "lastPlayedAt",
        "addedAt",
    )

private const val MAX_EXPORT_NAME = 80

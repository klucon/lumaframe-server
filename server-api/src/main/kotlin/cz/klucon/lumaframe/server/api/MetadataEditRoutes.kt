/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.library.Genres
import cz.klucon.lumaframe.server.storage.ItemDetail
import cz.klucon.lumaframe.server.storage.OverrideStore
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull

@Serializable
data class EditableFieldResponse(
    val name: String,
    /** text | longtext | int | number | date | list | genres */
    val type: String,
    /** The current value as JSON (null = no value). */
    val value: String?,
    /** The origin of the current value: user | nfo | provider | filename | tag (null = no value). */
    val source: String?,
    /** The field is edited manually (can be reverted). */
    val overridden: Boolean,
    /** The field is locked: scans and add-ons do not change it; reverting unlocks it. */
    val locked: Boolean = false,
)

@Serializable
data class MetadataEditResponse(
    val itemId: Long,
    val kind: String,
    val fields: List<EditableFieldResponse>,
    /** Canonical genres for selection. */
    val genreChoices: List<GenreResponse>,
)

@Serializable
data class MetadataEditRequest(
    /** field → value as JSON (string, number, array of strings). */
    val fields: Map<String, String>,
)

/** Fields to lock with their current values; empty = all fields that have a value. */
@Serializable
data class MetadataLockRequest(
    val fields: List<String> = emptyList(),
)

/** Editable fields and their type. */
internal val EDITABLE =
    linkedMapOf(
        "title" to "text",
        "originalTitle" to "text",
        "year" to "int",
        "plot" to "longtext",
        "tagline" to "text",
        "genres" to "genres",
        "rating" to "number",
        "certification" to "text",
        "runtime" to "int",
        "premiered" to "date",
        "studios" to "list",
        "countries" to "list",
        "collection" to "text",
    )

private val DATE = Regex("""^\d{4}-\d{2}-\d{2}$""")
private const val MAX_RATING = 10.0
private const val MAX_TEXT = 20000

/** The Media manager: manual editing of title metadata, taking priority over the NFO and add-ons. */
internal fun Route.metadataEditRoutes(
    catalog: CatalogContext,
    overrides: OverrideStore,
    auth: AuthService,
) {
    get("/api/v1/admin/items/{id}/metadata") {
        auth.requireAdmin(call, csrf = false) ?: return@get
        val detail = call.parameters["id"]?.toLongOrNull()?.let(catalog.queries::detail)
        if (detail == null) return@get call.respondProblem(HttpStatusCode.NotFound, "not-found", "The item does not exist", "item")
        val manual = overrides.get(detail.summary.id)
        val locked = overrides.locked(detail.summary.id)
        call.respond(
            MetadataEditResponse(
                detail.summary.id,
                detail.summary.kind,
                EDITABLE.map { (name, type) -> editable(detail, name, type, name in manual).copy(locked = name in locked) },
                Genres.CANONICAL.keys.map { GenreResponse(it, catalog.genreName(it, it)) },
            ),
        )
    }
    put("/api/v1/admin/items/{id}/metadata") {
        val admin = auth.requireAdmin(call) ?: return@put
        val id = call.parameters["id"]?.toLongOrNull() ?: return@put call.respond(HttpStatusCode.NotFound)
        val body = call.receiveOrNull<MetadataEditRequest>() ?: return@put
        val clean = body.fields.mapValues { (name, json) -> normalize(name, json) }
        val bad = clean.filterValues { it == null }.keys
        if (bad.isNotEmpty()) {
            return@put call.respondProblem(
                HttpStatusCode.BadRequest,
                "invalid-request",
                "Invalid value of field ${bad.joinToString()}",
                "metadata-field",
                mapOf("field" to bad.joinToString()),
            )
        }
        val saved = overrides.set(id, clean.mapValues { it.value!! }, admin.user.id)
        if (saved) {
            call.respond(
                HttpStatusCode.NoContent,
            )
        } else {
            call.respondProblem(HttpStatusCode.NotFound, "not-found", "The item does not exist", "item")
        }
    }
    metadataLockRoutes(catalog, overrides, auth)
    catalog.metadataHistory?.let { metadataHistoryRoutes(it, overrides, auth) }
    delete("/api/v1/admin/items/{id}/metadata/{field}") {
        val admin = auth.requireAdmin(call) ?: return@delete
        val id = call.parameters["id"]?.toLongOrNull()
        val field = call.parameters["field"].orEmpty()
        val removed = id != null && overrides.remove(id, field, admin.user.id)
        if (removed) {
            call.respond(
                HttpStatusCode.NoContent,
            )
        } else {
            call.respondProblem(HttpStatusCode.NotFound, "not-found", "The field is not edited manually", "metadata-field")
        }
    }
}

/** Metadata lock: pin current values, unlock. */
private fun Route.metadataLockRoutes(
    catalog: CatalogContext,
    overrides: OverrideStore,
    auth: AuthService,
) {
    post("/api/v1/admin/items/{id}/metadata/lock") {
        val admin = auth.requireAdmin(call) ?: return@post
        val detail =
            call.parameters["id"]?.toLongOrNull()?.let(catalog.queries::detail)
                ?: return@post call.respondProblem(HttpStatusCode.NotFound, "not-found", "The item does not exist", "item")
        val body = call.receiveOrNull<MetadataLockRequest>() ?: return@post
        val unknown = body.fields.filterNot { it in EDITABLE }
        if (unknown.isNotEmpty()) {
            return@post call.respondProblem(
                HttpStatusCode.BadRequest,
                "invalid-request",
                "Unknown field ${unknown.joinToString()}",
                "metadata-field",
                mapOf("field" to unknown.joinToString()),
            )
        }
        val names = body.fields.ifEmpty { EDITABLE.keys.toList() }
        // Only fields with a value can be pinned; an empty field has nothing to protect.
        val values = names.mapNotNull { name -> currentValue(detail, name)?.let { name to it.toString() } }.toMap()
        overrides.lock(detail.summary.id, values, admin.user.id)
        call.respond(HttpStatusCode.NoContent)
    }
    delete("/api/v1/admin/items/{id}/metadata/{field}/lock") {
        val admin = auth.requireAdmin(call) ?: return@delete
        val id = call.parameters["id"]?.toLongOrNull()
        val field = call.parameters["field"].orEmpty()
        if (id != null && overrides.unlock(id, field, admin.user.id)) {
            call.respond(HttpStatusCode.NoContent)
        } else {
            call.respondProblem(HttpStatusCode.NotFound, "not-found", "The field is not locked", "metadata-field")
        }
    }
}

/** The current field value from the detail (after merging the scan, the add-on and manual edits). */
private fun editable(
    detail: ItemDetail,
    name: String,
    type: String,
    overridden: Boolean,
): EditableFieldResponse {
    val stored = detail.fields[name]
    val value = currentValue(detail, name)
    val source =
        when {
            overridden -> "user"
            value == null -> null
            name == "title" || name == "year" -> stored?.source ?: detail.metadataFrom
            else -> stored?.source ?: "nfo"
        }
    return EditableFieldResponse(name, type, value?.toString(), source, overridden)
}

private fun currentValue(
    detail: ItemDetail,
    name: String,
): JsonElement? =
    when (name) {
        "title" -> JsonPrimitive(detail.summary.title)
        "year" -> detail.summary.year?.let(::JsonPrimitive)
        "plot" -> detail.plot?.let(::JsonPrimitive)
        "originalTitle" -> detail.originalTitle?.let(::JsonPrimitive)
        "genres" ->
            detail.genres.keys
                .takeIf { it.isNotEmpty() }
                ?.let { keys -> JsonArray(keys.map(::JsonPrimitive)) }
        else -> detail.fields[name]?.json?.let { runCatching { Json.parseToJsonElement(it) }.getOrNull() }
    }

/** Validates and normalises the value by the field type; null = invalid. */
internal fun normalize(
    name: String,
    json: String,
): String? {
    val type = EDITABLE[name]
    val el = runCatching { Json.parseToJsonElement(json) }.getOrNull()?.takeUnless { it is JsonNull }
    return if (type == null || el == null) null else convert(type, el)?.toString()
}

private fun convert(
    type: String,
    el: JsonElement,
): JsonElement? {
    val prim = el as? JsonPrimitive
    return when (type) {
        "int" -> prim?.intOrNull?.takeIf { it >= 0 }?.let(::JsonPrimitive)
        "number" -> prim?.doubleOrNull?.takeIf { it in 0.0..MAX_RATING }?.let(::JsonPrimitive)
        "date" -> prim?.contentOrNull?.takeIf { it.matches(DATE) }?.let(::JsonPrimitive)
        "list", "genres" ->
            (el as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
                ?.takeIf { list -> type == "list" || list.all { it in Genres.CANONICAL } }
                ?.distinct()
                ?.let { list -> JsonArray(list.map(::JsonPrimitive)) }
        else ->
            prim?.takeIf { it.isString }?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_TEXT }?.let(
                ::JsonPrimitive,
            )
    }
}

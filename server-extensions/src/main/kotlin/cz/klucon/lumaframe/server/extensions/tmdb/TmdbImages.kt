/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.tmdb

import cz.klucon.lumaframe.server.extensions.RemoteImage
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Choosing images from TMDB: poster and logo in the metadata language, background without text. */
internal object TmdbImages {
    private const val IMAGES = "https://image.tmdb.org/t/p"

    fun fetch(
        client: TmdbClient,
        type: String,
        id: String,
        language: String,
    ): List<RemoteImage> {
        val root = client.obj("/3/$type/$id/images?include_image_language=$language,en,null")
        return listOfNotNull(
            best(list(root, "posters"), listOf(language, "en", null))?.let { RemoteImage("poster", "$IMAGES/w780${it.path}") },
            best(list(root, "backdrops"), listOf(null, language, "en"))?.let { RemoteImage("fanart", "$IMAGES/w1280${it.path}") },
            best(list(root, "logos"), listOf(language, "en", null))?.let { RemoteImage("logo", "$IMAGES/w500${it.path}") },
        )
    }

    /** Images from the /images response. */
    fun list(
        root: JsonObject,
        key: String,
    ): List<TmdbImage> =
        root[key]?.jsonArray.orEmpty().map { it.jsonObject }.mapNotNull { o ->
            o["file_path"]?.jsonPrimitive?.contentOrNull?.let {
                TmdbImage(it, o["iso_639_1"]?.jsonPrimitive?.contentOrNull, o["vote_average"]?.jsonPrimitive?.doubleOrNull ?: 0.0)
            }
        }

    /** The best rated image in the first language from [order] that has any image (null = no text). */
    fun best(
        images: List<TmdbImage>,
        order: List<String?>,
    ): TmdbImage? = order.firstNotNullOfOrNull { lang -> images.filter { it.language == lang }.maxByOrNull { it.votes } }
}

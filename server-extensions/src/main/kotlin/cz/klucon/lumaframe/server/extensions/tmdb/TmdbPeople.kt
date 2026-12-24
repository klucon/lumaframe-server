/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.tmdb

import cz.klucon.lumaframe.server.extensions.ExtensionContext
import cz.klucon.lumaframe.server.storage.PersonDetails
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Person details from TMDB; additions from Wikipedia come from the Wikipedia enrichment add-on. */
internal object TmdbPeople {
    /**
     * A person: biography in the metadata language, otherwise in English – language and source are stored so the web can point out
     * the English fallback. The person's Wikidata ID is passed to enrichment add-ons.
     */
    fun person(
        providerId: String,
        context: ExtensionContext,
    ): PersonDetails? {
        val id = providerId.takeIf { it.isNotEmpty() && it.all(Char::isDigit) } ?: return null
        val client = TmdbClient(context)
        val language = context.language
        val own = client.obj("/3/person/$id?language=$language&append_to_response=external_ids")
        val wikidata =
            own["external_ids"]
                ?.jsonObject
                ?.get("wikidata_id")
                ?.jsonPrimitive
                ?.contentOrNull
        val details = TmdbCredits.person(own, null)
        val english =
            if (details.biography != null || language == "en") {
                null
            } else {
                client
                    .obj("/3/person/$id?language=en")["biography"]
                    ?.jsonPrimitive
                    ?.contentOrNull
                    ?.takeIf { it.isNotBlank() }
                    ?.trim()
            }
        return details.copy(
            biography = details.biography ?: english,
            biographyLanguage = if (details.biography != null) language else english?.let { "en" },
            biographySource = (details.biography ?: english)?.let { "tmdb" },
            biographyUrl = null,
            wikidataId = wikidata,
        )
    }
}

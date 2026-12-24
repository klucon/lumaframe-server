/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.wikipedia

import cz.klucon.lumaframe.server.domain.LibraryType
import cz.klucon.lumaframe.server.extensions.ChangelogEntry
import cz.klucon.lumaframe.server.extensions.Enrichment
import cz.klucon.lumaframe.server.extensions.EnrichmentProvider
import cz.klucon.lumaframe.server.extensions.EnrichmentRequest
import cz.klucon.lumaframe.server.extensions.ExtensionContext
import cz.klucon.lumaframe.server.extensions.ExtensionManifest
import cz.klucon.lumaframe.server.extensions.ExtensionPoint

/**
 * The Wikipedia add-on: an enrichment add-on – it does not search itself. For people matched by TMDB it adds a biography and
 * birthplace, for artists and albums matched by MusicBrainz a description – from Wikipedia and Wikidata by Wikidata ID.
 * Person biographies used to be part of TMDB.
 */
class WikipediaExtension : EnrichmentProvider {
    override val manifest =
        ExtensionManifest(
            id = ID,
            name = "Wikipedie",
            version = "1.0.0",
            author = "Ondřej Klučka",
            homepage = "https://www.wikipedia.org/",
            description =
                mapOf(
                    "cs" to
                        "Životopisy a místa narození osob a popisy interpretů a alb z Wikipedie v jazyce metadat, se zdrojem. " +
                        "Rozšiřuje doplňky TMDB a MusicBrainz: pracuje jen s tím, co spárovaly.",
                    "en" to
                        "Biographies and birthplaces of people and descriptions of artists and albums from Wikipedia in the " +
                        "metadata language, with the source. Extends the TMDB and MusicBrainz add-ons: works only with what they matched.",
                ),
            points = setOf(ExtensionPoint.ENRICHMENT),
            libraryTypes = setOf(LibraryType.MOVIES, LibraryType.SHOWS, LibraryType.MIXED, LibraryType.MUSIC),
            domains = listOf("wikipedia.org", "wikidata.org"),
            icon = "globe",
            extends = listOf("tmdb", "musicbrainz"),
            inheritsStateFrom = "tmdb",
            changelog =
                listOf(
                    ChangelogEntry(
                        "1.0.0",
                        "2026-12-01",
                        mapOf(
                            "cs" to
                                listOf(
                                    "Samostatný rozšiřující doplněk (dřív součást TMDB): životopis osoby v jazyce metadat, " +
                                        "když ho TMDB nemá, a místo narození v jazyce metadat.",
                                    "Popis interpreta a alba spárovaného doplňkem MusicBrainz.",
                                ),
                            "en" to
                                listOf(
                                    "Separate extending add-on (formerly part of TMDB): person biography in the metadata " +
                                        "language when TMDB lacks it, and birthplace in the metadata language.",
                                    "Description of artists and albums matched by the MusicBrainz add-on.",
                                ),
                        ),
                    ),
                ),
        )

    override fun enrich(
        request: EnrichmentRequest,
        context: ExtensionContext,
    ): Enrichment? {
        val qid = request.ids["wikidata"] ?: return null
        val wiki = Wikipedia(context, qid)
        val article = wiki.biography(request.language)
        // Birthplace only for people and outside English (TMDB has it only in English).
        val birthplace = if (request.kind == "person" && request.language != "en") wiki.birthplace(request.language) else null
        return if (article == null && birthplace == null) {
            null
        } else {
            Enrichment(article?.text, request.language, ID, article?.url, birthplace)
        }
    }

    override fun test(context: ExtensionContext): String? =
        if (Wikipedia(context, TEST_QID).biography("en") == null) "Wikipedia did not respond" else null

    companion object {
        const val ID = "wikipedia"

        /** Douglas Adams – a stable Wikidata test record. */
        private const val TEST_QID = "Q42"
    }
}

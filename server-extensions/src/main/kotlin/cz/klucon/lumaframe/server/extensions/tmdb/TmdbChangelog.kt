/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.tmdb

import cz.klucon.lumaframe.server.extensions.ChangelogEntry

/** Changelog of the TMDB add-on (matching the official add-on catalog). */
internal object TmdbChangelog {
    val ENTRIES =
        listOf(
            ChangelogEntry(
                "1.6.0",
                "2026-12-01",
                mapOf(
                    "cs" to
                        listOf(
                            "Wikipedie je samostatný rozšiřující doplněk: životopisy a místa narození z Wikipedie doplňuje doplněk " +
                                "Wikipedie (TMDB posílá dotazy jen na themoviedb.org a tmdb.org).",
                        ),
                    "en" to
                        listOf(
                            "Wikipedia is a separate extending add-on: biographies and birthplaces from Wikipedia come from the " +
                                "Wikipedia add-on (TMDB only contacts themoviedb.org and tmdb.org).",
                        ),
                ),
            ),
            ChangelogEntry(
                "1.5.0",
                "2026-11-20",
                mapOf(
                    "cs" to listOf("Země výroby v jazyce metadat podle kódu země („Spojené státy“, „Česko“)."),
                    "en" to listOf("Production countries in the metadata language by country code."),
                ),
            ),
            ChangelogEntry(
                "1.4.0",
                "2026-11-20",
                mapOf(
                    "cs" to
                        listOf(
                            "Životopis osoby v jazyce metadat: když ho TMDB nemá, vezme se z Wikipedie (přes Wikidata) se zdrojem.",
                            "Záložní anglický životopis je označený, web na něj upozorní.",
                            "Úplná filmografie osoby včetně titulů mimo knihovnu.",
                        ),
                    "en" to
                        listOf(
                            "Person biography in the metadata language: from Wikipedia (via Wikidata) when TMDB lacks it, with the source.",
                            "Fallback English biographies are marked and the web shows a notice.",
                            "Full filmography of a person including titles outside the library.",
                        ),
                ),
            ),
            ChangelogEntry(
                "1.3.0",
                "2026-11-20",
                mapOf(
                    "cs" to
                        listOf(
                            "Kompletní obsazení a štáb filmů a seriálů; u dílů hosté a štáb.",
                            "Osoby jednou na serveru podle TMDB ID: fotka, životopis, narození a úmrtí.",
                            "Nastavení „Herci a štáb“.",
                        ),
                    "en" to
                        listOf(
                            "Full cast and crew of movies and series; guest stars and crew of episodes.",
                            "People stored once on the server by TMDB ID: photo, biography, birth and death.",
                            "“Cast and crew” setting.",
                        ),
                ),
            ),
            ChangelogEntry(
                "1.2.0",
                "2026-11-20",
                mapOf(
                    "cs" to
                        listOf(
                            "Metadata filmů a seriálů: popis, původní název, slogan, žánry, délka, " +
                                "hodnocení, věková hranice, studia.",
                            "U seriálů názvy a popisy řad a dílů; chybějící překlad doplní angličtina.",
                            "Nastavení: metadata a obrázky lze zapnout zvlášť; volba, zda přepisovat i údaje z NFO.",
                            "Hledání podle IMDb ID z NFO; při hledání podle názvu jen výsledek se shodným rokem (±1).",
                        ),
                    "en" to
                        listOf(
                            "Movie and series metadata: plot, original title, tagline, genres, runtime, " +
                                "rating, certification, studios.",
                            "Season and episode titles and plots for series; missing translations fall back to English.",
                            "Settings: metadata and images can be enabled separately; option to override NFO data.",
                            "Lookup by IMDb ID from NFO; title search only accepts a result with a matching year (±1).",
                        ),
                ),
            ),
            ChangelogEntry(
                "1.1.0",
                "2026-11-20",
                mapOf(
                    "cs" to
                        listOf(
                            "Jazyk textů na plakátech a logu se řídí jazykem metadat knihovny " +
                                "(vlastní jazyk knihovny, jinak výchozí jazyk metadat).",
                        ),
                    "en" to
                        listOf(
                            "Text on posters and logos follows the library metadata language " +
                                "(library override or default metadata language).",
                        ),
                ),
            ),
            ChangelogEntry(
                "1.0.0",
                "2026-11-19",
                mapOf(
                    "cs" to
                        listOf(
                            "Plakáty, pozadí a loga filmů a seriálů, které je nemají ve složce.",
                            "Hledání podle TMDB ID z NFO, jinak podle názvu a roku.",
                            "Texty na plakátu a logu v jazyce doplňku (cs, sk, en, de), pozadí bez textu.",
                        ),
                    "en" to
                        listOf(
                            "Posters, backdrops and logos for movies and series without them in the folder.",
                            "Lookup by the TMDB ID from NFO, otherwise by title and year.",
                            "Text on posters and logos in the add-on language (cs, sk, en, de), textless backdrops.",
                        ),
                ),
            ),
        )
}

/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.tmdb

import cz.klucon.lumaframe.server.extensions.SettingOption
import cz.klucon.lumaframe.server.extensions.SettingSection
import cz.klucon.lumaframe.server.extensions.SettingSpec
import cz.klucon.lumaframe.server.extensions.SettingType

/** Settings of the TMDB add-on with labels and help (cs, en). */
internal object TmdbSettings {
    val API_KEY =
        SettingSpec(
            "apiKey",
            SettingType.SECRET,
            required = true,
            section = SettingSection.CONNECTION,
            page = "account",
            label = mapOf("cs" to "Klíč API", "en" to "API key"),
            help =
                mapOf(
                    "cs" to "Vlastní klíč z themoviedb.org (Nastavení → API). Ukládá se šifrovaně.",
                    "en" to "Your own key from themoviedb.org (Settings → API). Stored encrypted.",
                ),
        )
    val METADATA =
        SettingSpec(
            "metadata",
            SettingType.BOOLEAN,
            default = "true",
            section = SettingSection.FEATURES,
            page = "data",
            label = mapOf("cs" to "Metadata", "en" to "Metadata"),
            help =
                mapOf(
                    "cs" to "Popis, žánry, hodnocení, věková hranice, délka; u seriálů názvy a popisy řad a dílů.",
                    "en" to "Plot, genres, rating, certification, runtime; season and episode titles and plots for series.",
                ),
        )
    val IMAGES =
        SettingSpec(
            "images",
            SettingType.BOOLEAN,
            default = "true",
            section = SettingSection.FEATURES,
            page = "data",
            label = mapOf("cs" to "Obrázky", "en" to "Images"),
            help =
                mapOf(
                    "cs" to "Plakát, pozadí a logo filmů a seriálů, které je nemají ve složce.",
                    "en" to "Poster, backdrop and logo for movies and series without them in the folder.",
                ),
        )
    val PEOPLE =
        SettingSpec(
            "people",
            SettingType.BOOLEAN,
            default = "true",
            section = SettingSection.FEATURES,
            page = "data",
            label = mapOf("cs" to "Herci a štáb", "en" to "Cast and crew"),
            help =
                mapOf(
                    "cs" to "Kompletní obsazení a štáb filmů, seriálů i jednotlivých dílů; fotky, životopisy a data narození osob.",
                    "en" to "Full cast and crew of movies, series and individual episodes; photos, biographies and birth dates.",
                ),
        )
    val OVERWRITE =
        SettingSpec(
            "overwrite",
            SettingType.CHOICE,
            default = "missing",
            section = SettingSection.RULES,
            page = "rules",
            label = mapOf("cs" to "Údaje z NFO", "en" to "NFO data"),
            help =
                mapOf(
                    "cs" to "Ruční úpravy v Lumaframe se nepřepisují nikdy.",
                    "en" to "Manual edits in Lumaframe are never overwritten.",
                ),
            options =
                listOf(
                    SettingOption(
                        "missing",
                        mapOf("cs" to "Doplnit jen chybějící", "en" to "Fill in missing only"),
                        mapOf("cs" to "NFO má přednost, z TMDB se doplní jen to, co chybí.", "en" to "NFO wins; TMDB only fills gaps."),
                    ),
                    SettingOption(
                        "nfo",
                        mapOf("cs" to "Přepsat i údaje z NFO", "en" to "Override NFO data"),
                        mapOf(
                            "cs" to "Název, popis, žánry a další údaje z TMDB nahradí údaje z NFO.",
                            "en" to "Title, plot, genres and other TMDB data replace NFO data.",
                        ),
                    ),
                ),
        )
}

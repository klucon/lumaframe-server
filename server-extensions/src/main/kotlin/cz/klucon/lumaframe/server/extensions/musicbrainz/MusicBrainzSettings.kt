/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.musicbrainz

import cz.klucon.lumaframe.server.extensions.SettingOption
import cz.klucon.lumaframe.server.extensions.SettingSection
import cz.klucon.lumaframe.server.extensions.SettingSpec
import cz.klucon.lumaframe.server.extensions.SettingType

/** Settings of the MusicBrainz add-on with labels and help (cs, en). */
internal object MusicBrainzSettings {
    private fun option(
        value: String,
        cs: String,
        en: String,
        helpCs: String? = null,
        helpEn: String? = null,
    ) = SettingOption(
        value,
        mapOf("cs" to cs, "en" to en),
        if (helpCs != null &&
            helpEn != null
        ) {
            mapOf("cs" to helpCs, "en" to helpEn)
        } else {
            emptyMap()
        },
    )

    val METADATA =
        SettingSpec(
            "metadata",
            SettingType.BOOLEAN,
            default = "true",
            section = SettingSection.FEATURES,
            page = "data",
            label = mapOf("cs" to "Metadata hudby", "en" to "Music metadata"),
            help =
                mapOf(
                    "cs" to "Země a žánry interpreta, datum vydání a žánry alba; s doplňkem Wikipedie i popis.",
                    "en" to "Artist country and genres, album release date and genres; with the Wikipedia add-on also a description.",
                ),
        )
    val SIZE =
        SettingSpec(
            "size",
            SettingType.CHOICE,
            default = "500",
            section = SettingSection.FEATURES,
            page = "data",
            label = mapOf("cs" to "Velikost obalu", "en" to "Cover size"),
            help =
                mapOf(
                    "cs" to "Větší obal je ostřejší na televizi, ale zabere víc místa.",
                    "en" to "A larger cover is sharper on TV but takes more space.",
                ),
            options =
                listOf(
                    option("250", "Malý (250 px)", "Small (250 px)"),
                    option("500", "Střední (500 px)", "Medium (500 px)", "Doporučeno", "Recommended"),
                    option("1200", "Velký (1200 px)", "Large (1200 px)"),
                ),
        )
    val MIN_SCORE =
        SettingSpec(
            "minScore",
            SettingType.CHOICE,
            default = "90",
            section = SettingSection.RULES,
            page = "rules",
            label = mapOf("cs" to "Minimální shoda alba", "en" to "Minimum album match"),
            help =
                mapOf(
                    "cs" to "Jak přesně musí album na MusicBrainz odpovídat názvu a interpretovi.",
                    "en" to "How closely the MusicBrainz album must match the title and artist.",
                ),
            options =
                listOf(
                    option("80", "80 %", "80 %", "Volnější – víc obalů, občas omyl", "Looser – more covers, occasional mistakes"),
                    option("90", "90 %", "90 %", "Doporučeno", "Recommended"),
                    option("95", "95 %", "95 %"),
                    option("100", "100 %", "100 %", "Jen přesná shoda", "Exact match only"),
                ),
        )
}

/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.opensubtitles

import cz.klucon.lumaframe.server.extensions.SettingOption
import cz.klucon.lumaframe.server.extensions.SettingSection
import cz.klucon.lumaframe.server.extensions.SettingSpec
import cz.klucon.lumaframe.server.extensions.SettingType

/** Settings of the OpenSubtitles add-on (cs, en). */
internal object OpenSubtitlesSettings {
    private fun account(
        key: String,
        type: SettingType,
        cs: String,
        en: String,
        helpCs: String,
        helpEn: String,
    ) = SettingSpec(
        key,
        type,
        required = true,
        section = SettingSection.CONNECTION,
        page = "account",
        label = mapOf("cs" to cs, "en" to en),
        help = mapOf("cs" to helpCs, "en" to helpEn),
    )

    private fun choice(
        key: String,
        default: String,
        cs: String,
        en: String,
        helpCs: String,
        helpEn: String,
    ) = SettingSpec(
        key,
        SettingType.CHOICE,
        default = default,
        options =
            listOf(
                SettingOption("exclude", mapOf("cs" to "Vynechat", "en" to "Exclude")),
                SettingOption("include", mapOf("cs" to "Nabízet i tyto", "en" to "Include")),
                SettingOption("only", mapOf("cs" to "Jen tyto", "en" to "Only these")),
            ),
        section = SettingSection.RULES,
        page = "subtitles",
        label = mapOf("cs" to cs, "en" to en),
        help = mapOf("cs" to helpCs, "en" to helpEn),
    )

    val ALL =
        listOf(
            account(
                "apiKey",
                SettingType.SECRET,
                "Klíč API",
                "API key",
                "Klíč aplikace z opensubtitles.com (Profil → API consumers). Ukládá se šifrovaně.",
                "Application key from opensubtitles.com (Profile → API consumers). Stored encrypted.",
            ),
            account(
                "username",
                SettingType.TEXT,
                "Uživatel",
                "Username",
                "Účet na opensubtitles.com – stahování vyžaduje přihlášení; denní limit podle úrovně účtu.",
                "Account on opensubtitles.com – downloads require signing in; the daily limit depends on the account level.",
            ),
            account("password", SettingType.SECRET, "Heslo", "Password", "Ukládá se šifrovaně.", "Stored encrypted."),
            SettingSpec(
                "languages",
                SettingType.TEXT,
                default = "cs,sk,en",
                section = SettingSection.RULES,
                page = "subtitles",
                label = mapOf("cs" to "Jazyky", "en" to "Languages"),
                help =
                    mapOf(
                        "cs" to "Kódy ISO 639-1 oddělené čárkou v pořadí přednosti, např. cs,sk,en.",
                        "en" to "ISO 639-1 codes separated by commas in order of preference, e.g. en,cs.",
                    ),
            ),
            choice(
                "sdh",
                "include",
                "Pro neslyšící (SDH)",
                "Hearing impaired (SDH)",
                "Titulky s popisem zvuků a hudby.",
                "Subtitles describing sounds and music.",
            ),
            choice(
                "forced",
                "include",
                "Vynucené",
                "Forced",
                "Jen cizojazyčné pasáže filmu.",
                "Only foreign-language parts of the film.",
            ),
        )
}

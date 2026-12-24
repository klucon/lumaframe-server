/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions

import cz.klucon.lumaframe.server.extensions.external.AddonEndpoint
import cz.klucon.lumaframe.server.extensions.external.AddonFiles
import java.nio.file.Path

private const val MAX_VALUE = 2_000
private const val MAX_PATH = 1_000

/** The value matches the setting type (settings of the add-on and of its items). */
fun settingValid(
    spec: SettingSpec,
    value: String,
): Boolean =
    when (spec.type) {
        SettingType.BOOLEAN -> value == "true" || value == "false"
        SettingType.NUMBER -> value.toLongOrNull() != null
        SettingType.CHOICE -> value in spec.choices
        SettingType.TEXT, SettingType.SECRET -> value.length <= MAX_VALUE
        SettingType.URL -> value.length <= MAX_VALUE && AddonEndpoint.of(value) != null
        SettingType.URLS ->
            value.length <= MAX_VALUE * AddonEndpoint.MAX_LINES &&
                // Disabled lines must be valid addresses, but their file may be missing now.
                AddonEndpoint.all(AddonEndpoint.unmarked(value)) != null &&
                AddonEndpoint.lines(AddonEndpoint.active(value).orEmpty()).filter(AddonEndpoint::isFile).all(AddonFiles::usable)
        // The download service checks that the folder is inside a library; here only the path shape.
        SettingType.FOLDER -> value.length <= MAX_PATH && cleanPath(value)
    }

private fun cleanPath(value: String): Boolean =
    runCatching { Path.of(value) }.getOrNull()?.let { it.isAbsolute && it.normalize().toString() == value } == true &&
        value.none(Char::isISOControl)

/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

/**
 * The ICU collation for sorting titles and names, by the server language: Czech rules on a Czech server ("ch" sorts
 * after "h", accented letters after their base letters), English rules otherwise. Set at startup and whenever the
 * server language is saved.
 */
object SortCollation {
    const val SERVER_LANGUAGE = "server.language"
    private const val CZECH = "\"cs-x-icu\""
    private const val ENGLISH = "\"en-x-icu\""

    @Volatile
    private var current = ENGLISH

    /** The collation as an SQL identifier, for `COLLATE …`. */
    val sql: String get() = current

    fun use(language: String?) {
        current = if (language == "cs") CZECH else ENGLISH
    }
}

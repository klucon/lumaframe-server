/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.auth

import cz.klucon.lumaframe.server.domain.Library
import cz.klucon.lumaframe.server.domain.MetadataLocale
import cz.klucon.lumaframe.server.storage.SetupStore

/** Server metadata language and country; a library can have its own language. */
class MetadataSettings(
    private val store: SetupStore,
) {
    fun language(): String = store.setting(LANGUAGE_KEY) ?: MetadataLocale.DEFAULT_LANGUAGE

    fun country(): String = store.setting(COUNTRY_KEY) ?: MetadataLocale.DEFAULT_COUNTRY

    fun set(
        language: String?,
        country: String?,
    ) {
        if (language != null && language !in MetadataLocale.LANGUAGES) {
            throw InvalidLibraryException("Unsupported language '$language'", "language-unsupported", mapOf("language" to language))
        }
        if (country != null && country !in MetadataLocale.COUNTRIES) {
            throw InvalidLibraryException("Unsupported country '$country'", "country-unsupported", mapOf("country" to country))
        }
        language?.let { store.setSetting(LANGUAGE_KEY, it) }
        country?.let { store.setSetting(COUNTRY_KEY, it) }
    }

    /** Resulting language and country for a library: the library override, otherwise the server setting. */
    fun locale(library: Library?): Pair<String, String> = (library?.metadataLanguage ?: language()) to country()

    private companion object {
        const val LANGUAGE_KEY = "metadata.language"
        const val COUNTRY_KEY = "metadata.country"
    }
}

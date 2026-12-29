/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.auth

import cz.klucon.lumaframe.server.domain.Library
import cz.klucon.lumaframe.server.domain.LibraryType
import cz.klucon.lumaframe.server.storage.SetupStore

/**
 * The Radio library (big test 28. 12.): it is created with the first internet radio add-on, so the menu of every client gets
 * a Radio item and the administrator decides who sees it like for any other library. The name follows the server language.
 */
class RadioLibrary(
    private val store: SetupStore,
) {
    @Synchronized
    fun ensure(): Library {
        val libraries = store.libraries()
        val existing = libraries.firstOrNull { it.type == LibraryType.RADIO }
        if (existing != null) return existing
        val base = if (store.setting(SERVER_LANGUAGE)?.startsWith("cs") == true) "Rádio" else "Radio"
        val taken = libraries.map { it.name.lowercase() }.toSet()
        val name = generateSequence(1) { it + 1 }.map { if (it == 1) base else "$base $it" }.first { it.lowercase() !in taken }
        return store.createLibrary(name, LibraryType.RADIO, emptyList())
    }

    private companion object {
        // the same key as the server language in AdminService
        const val SERVER_LANGUAGE = "server.language"
    }
}

/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.auth

import cz.klucon.lumaframe.server.domain.Library
import cz.klucon.lumaframe.server.platform.SetupCode
import cz.klucon.lumaframe.server.storage.SetupStore
import cz.klucon.lumaframe.server.storage.SortCollation

/** State of the setup wizard. */
data class SetupStatus(
    val completed: Boolean,
    val hasAdmin: Boolean,
    val language: String,
)

/** The wizard has already been finished, or the step is not allowed in the current state. */
class SetupClosedException(
    message: String,
    /** setup-done | admin-first | admin-exists. */
    val reason: String,
) : IllegalStateException(message)

/** Wrong or missing setup code. */
class InvalidSetupCodeException(
    val tooManyAttempts: Boolean,
) : IllegalStateException(
        if (tooManyAttempts) "Too many wrong setup code attempts, try again later" else "Invalid setup code",
    )

/**
 * Setup wizard: first administrator, language, libraries, finish.
 * Once finished, the wizard steps are closed; settings are then changed only in the administration.
 */
class SetupService(
    private val store: SetupStore,
    private val auth: AuthService,
    /** Setup code; null = no code (tests only). */
    private val setupCode: SetupCode? = null,
) {
    private val libraries = LibraryService(store)

    fun isCompleted(): Boolean = store.setting(COMPLETED) == "true"

    fun status(): SetupStatus = SetupStatus(isCompleted(), auth.hasAnyUser(), store.setting(LANGUAGE) ?: DEFAULT_LANGUAGE)

    fun setLanguage(language: String) {
        requireOpen()
        if (language !in
            LANGUAGES
        ) {
            throw InvalidLibraryException(
                "Unsupported language '$language' (supported: ${LANGUAGES.joinToString()})",
                "language-unsupported",
                mapOf(
                    "language" to language,
                ),
            )
        }
        store.setSetting(LANGUAGE, language)
    }

    /** Creates the first administrator and signs them in right away. Works only once, while no account exists. */
    fun createAdmin(
        username: String,
        displayName: String,
        password: String,
        ip: String,
        userAgent: String?,
        code: String = "",
    ): LoginResult.Success {
        requireOpen()
        val codeResult = setupCode?.let { auth.checkSetupCode(ip, it.matches(code)) } ?: SetupCodeResult.OK
        if (codeResult != SetupCodeResult.OK) throw InvalidSetupCodeException(codeResult == SetupCodeResult.TOO_MANY_ATTEMPTS)
        val admin =
            auth.createFirstAdmin(username, displayName, password)
                ?: throw SetupClosedException("An administrator already exists – sign in", "admin-exists")
        return auth.openSession(admin, ip, userAgent)
    }

    fun addLibrary(
        name: String,
        typeCode: String,
        folders: List<String>,
    ): Library {
        requireOpen()
        return libraries.add(name, typeCode, folders)
    }

    fun libraries(): List<Library> = libraries.list()

    /** Removes a library added in the wizard (only the record on the server; the files on disk stay). */
    fun removeLibrary(id: Long): Boolean {
        requireOpen()
        return libraries.remove(id)
    }

    fun complete() {
        requireOpen()
        if (!auth.hasAnyUser()) throw SetupClosedException("Create the administrator account first", "admin-first")
        store.setSetting(COMPLETED, "true")
    }

    private fun requireOpen() {
        if (isCompleted()) throw SetupClosedException("Setup is finished; settings are changed in the administration", "setup-done")
    }

    companion object {
        const val DEFAULT_LANGUAGE = "en"
        val LANGUAGES = setOf("cs", "en")
        private const val COMPLETED = "setup.completed"
        private const val LANGUAGE = SortCollation.SERVER_LANGUAGE // AdminService uses the same key
    }
}

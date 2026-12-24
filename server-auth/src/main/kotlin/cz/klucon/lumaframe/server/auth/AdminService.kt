/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.auth

import cz.klucon.lumaframe.server.domain.Library
import cz.klucon.lumaframe.server.domain.Role
import cz.klucon.lumaframe.server.domain.User
import cz.klucon.lumaframe.server.platform.PasswordHasher
import cz.klucon.lumaframe.server.storage.LoginRecord
import cz.klucon.lumaframe.server.storage.SessionSummary
import cz.klucon.lumaframe.server.storage.SetupStore
import cz.klucon.lumaframe.server.storage.UserAdminStore
import cz.klucon.lumaframe.server.storage.UserSummary

/** The change would make the administrator disable, demote or delete themselves and lose access to the administration. */
class SelfLockoutException : IllegalStateException("You cannot disable or delete your own account or remove its administrator role")

/** The current password does not match. */
class WrongPasswordException : IllegalArgumentException("The current password does not match")

/**
 * Administration after the wizard is finished: users, libraries, settings.
 * Rules: an active administrator must remain; an administrator may not disable, demote or delete themselves
 * (`actorId` = the signed-in administrator); a new password and disabling end the account's sessions.
 */
class AdminService(
    private val users: UserAdminStore,
    private val setupStore: SetupStore,
    private val auth: AuthService,
    private val hasher: PasswordHasher = PasswordHasher(),
    private val minPasswordLength: Int = AuthPolicy().minPasswordLength,
) {
    val libraries = LibraryService(setupStore)
    private val passwordFailures = java.util.concurrent.ConcurrentHashMap<Long, List<Long>>()

    fun listUsers(): List<UserSummary> = users.list()

    fun createUser(
        username: String,
        displayName: String,
        password: String,
        role: Role,
    ): User = auth.createUser(username, displayName, password, role)

    /** Change of name, role or disabling; disabling ends the account's sessions immediately. */
    fun updateUser(
        id: Long,
        displayName: String?,
        role: Role?,
        disabled: Boolean?,
        actorId: Long? = null,
    ): User? {
        val locksOut = disabled == true || (role ?: Role.ADMIN) != Role.ADMIN
        if (id == actorId && locksOut) throw SelfLockoutException()
        val name = displayName?.trim()?.takeIf { it.isNotEmpty() }
        val user = users.update(id, name, role, disabled)
        if (user != null && disabled == true) users.deleteSessions(id)
        return user
    }

    fun deleteUser(
        id: Long,
        actorId: Long? = null,
    ): Boolean {
        if (id == actorId) throw SelfLockoutException()
        return users.delete(id)
    }

    /** New password set by an administrator: ends all sessions of the account. */
    fun resetPassword(
        id: Long,
        password: String,
    ): Boolean {
        checkLength(password)
        val changed = users.setPasswordHash(id, hasher.hash(password))
        if (changed) users.deleteSessions(id)
        return changed
    }

    /** Changing one's own password: verifies the current one, ends the other sessions and keeps the current one. */
    fun changeOwnPassword(
        userId: Long,
        current: String,
        new: String,
        currentToken: String,
    ) {
        // Guessing the current password: after 5 failures in 15 minutes it is no longer verified (same response, no hint).
        val now = System.currentTimeMillis()
        val recent = passwordFailures.compute(userId) { _, list -> (list ?: emptyList()).filter { now - it < FAILURE_WINDOW_MILLIS } }!!
        val hash = users.passwordHash(userId)
        if (recent.size >= MAX_PASSWORD_FAILURES || hash == null || !hasher.verify(current, hash)) {
            passwordFailures.merge(userId, listOf(now)) { a, b -> (a + b).takeLast(MAX_PASSWORD_FAILURES) }
            throw WrongPasswordException()
        }
        passwordFailures.remove(userId)
        checkLength(new)
        users.setPasswordHash(userId, hasher.hash(new))
        users.deleteSessions(userId, keepTokenHash = AuthService.tokenHash(currentToken))
    }

    fun overview(): Map<String, Long> = users.counts()

    fun sessions(): List<SessionSummary> = users.sessions()

    fun revokeSession(id: String): Boolean = users.revokeSession(id)

    fun loginHistory(): List<LoginRecord> = users.loginHistory(HISTORY_LIMIT)

    fun language(): String = setupStore.setting(LANGUAGE_KEY) ?: SetupService.DEFAULT_LANGUAGE

    fun setLanguage(language: String) {
        if (language !in
            SetupService.LANGUAGES
        ) {
            throw InvalidLibraryException(
                "Unsupported language '$language'",
                "language-unsupported",
                mapOf(
                    "language" to language,
                ),
            )
        }
        setupStore.setSetting(LANGUAGE_KEY, language)
    }

    /** Metadata language and country. */
    val metadata = MetadataSettings(setupStore)

    fun libraryList(): List<Library> = libraries.list()

    private fun checkLength(password: String) {
        if (password.length <
            minPasswordLength
        ) {
            throw InvalidAccountException(
                "The password must have at least $minPasswordLength characters",
                "password-too-short",
                mapOf(
                    "min" to minPasswordLength.toString(),
                ),
            )
        }
    }

    private companion object {
        const val MAX_PASSWORD_FAILURES = 5
        const val FAILURE_WINDOW_MILLIS = 15 * 60_000L
        const val LANGUAGE_KEY = "server.language"
        const val HISTORY_LIMIT = 100
    }
}

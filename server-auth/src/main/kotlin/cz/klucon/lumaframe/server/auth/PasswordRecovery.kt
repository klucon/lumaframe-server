/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.auth

import cz.klucon.lumaframe.server.domain.User
import cz.klucon.lumaframe.server.platform.PasswordHasher
import cz.klucon.lumaframe.server.storage.AccountStore
import cz.klucon.lumaframe.server.storage.UserAdminStore
import java.security.SecureRandom

/**
 * Recovery of a forgotten password from the command line in the container: sets a random password, enables a disabled
 * account, ends its sessions and deletes recent failed attempts so the new password can be used right away. Only
 * whoever controls the container can run the command – the web API offers nothing like it.
 */
class PasswordRecovery(
    private val users: UserAdminStore,
    private val accounts: AccountStore,
    private val hasher: PasswordHasher = PasswordHasher(),
    private val policy: AuthPolicy = AuthPolicy(),
) {
    sealed interface Result {
        data class Reset(
            val user: User,
            val password: String,
            val wasDisabled: Boolean,
        ) : Result

        data object NotFound : Result
    }

    fun reset(username: String): Result {
        val user =
            users.list().map { it.user }.firstOrNull { it.username.equals(username.trim(), ignoreCase = true) }
                ?: return Result.NotFound
        val password = generate()
        users.setPasswordHash(user.id, hasher.hash(password))
        if (user.disabled) users.update(user.id, null, null, false)
        users.deleteSessions(user.id)
        accounts.clearRecentFailures(user.username, policy.failureWindow)
        return Result.Reset(user, password, user.disabled)
    }

    /** Usernames for a hint when the name does not match. */
    fun usernames(): List<String> = users.list().map { it.user.username }

    private fun generate(): String = (1..LENGTH).map { ALPHABET[random.nextInt(ALPHABET.length)] }.joinToString("")

    private companion object {
        const val LENGTH = 16

        // Without easily confused characters (0/O, 1/l/I) so the password can be copied safely.
        const val ALPHABET = "abcdefghijkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        val random = SecureRandom()
    }
}

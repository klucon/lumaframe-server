/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.auth

import cz.klucon.lumaframe.server.platform.PasswordHasher
import cz.klucon.lumaframe.server.storage.SetupStore
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/** The result of a vault unlock attempt. */
enum class VaultUnlock { OK, WRONG_PIN, TOO_MANY_ATTEMPTS, NO_PIN }

/**
 * Vault: libraries marked as vault stay hidden (not in libraries, search, Continue watching or recommendations)
 * until the session unlocks them with the vault PIN set by the administrator. The unlock lasts until 30 minutes of
 * inactivity or until the session locks it; it is kept only in memory (a server restart locks the vault).
 * Five wrong PINs lock the session out for five minutes.
 */
class VaultService(
    private val setup: SetupStore,
    private val hasher: PasswordHasher = PasswordHasher(),
    private val clock: Clock = Clock.systemUTC(),
) {
    private val unlocked = ConcurrentHashMap<String, Instant>()
    private val failures = ConcurrentHashMap<String, Pair<Int, Instant>>()

    fun hasPin(): Boolean = setup.vaultPinHash() != null

    /** The session sees vault libraries; each visible use extends the unlock. */
    fun isUnlocked(session: AuthenticatedSession): Boolean {
        val now = clock.instant()
        val fresh = unlocked[session.csrfToken]?.let { Duration.between(it, now) <= IDLE } == true
        if (fresh) unlocked[session.csrfToken] = now else unlocked.remove(session.csrfToken)
        return fresh
    }

    fun unlock(
        session: AuthenticatedSession,
        pin: String,
    ): VaultUnlock {
        val hash = setup.vaultPinHash()
        val key = session.csrfToken
        val now = clock.instant()
        val (count, since) = failures[key] ?: (0 to now)
        val result =
            when {
                hash == null -> VaultUnlock.NO_PIN
                count >= MAX_FAILURES && Duration.between(since, now) < LOCKOUT -> VaultUnlock.TOO_MANY_ATTEMPTS
                !hasher.verify(pin, hash) -> VaultUnlock.WRONG_PIN
                else -> VaultUnlock.OK
            }
        when (result) {
            VaultUnlock.WRONG_PIN -> failures[key] = (if (count >= MAX_FAILURES) 1 else count + 1) to now
            VaultUnlock.OK -> {
                failures.remove(key)
                unlocked[key] = now
            }
            else -> Unit
        }
        return result
    }

    fun lock(session: AuthenticatedSession) {
        unlocked.remove(session.csrfToken)
    }

    /** The administrator sets the vault PIN (4–8 digits) or removes it (null / empty) – removal locks all sessions. */
    fun setPin(pin: String?) {
        if (pin.isNullOrEmpty()) {
            setup.setVaultPinHash(null)
            unlocked.clear()
            return
        }
        if (!ProfileService.PIN.matches(pin)) throw InvalidProfileException("The PIN must have 4–8 digits", "pin-format")
        setup.setVaultPinHash(hasher.hash(pin))
        unlocked.clear()
    }

    private companion object {
        val IDLE: Duration = Duration.ofMinutes(30)
        val LOCKOUT: Duration = Duration.ofMinutes(5)
        const val MAX_FAILURES = 5
    }
}

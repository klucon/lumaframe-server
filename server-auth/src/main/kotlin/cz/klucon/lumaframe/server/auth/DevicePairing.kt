/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.auth

import cz.klucon.lumaframe.server.domain.User
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * Device pairing with a code: an app without a keyboard (TV) requests a short numeric code, the user confirms it
 * on the web in their session and the app then collects a token. The code is single-use and valid only for a few
 * minutes, so it is kept in memory only (a server restart cancels pending pairings). Confirmation attempts are limited like sign-in.
 */
class DevicePairing(
    private val auth: AuthService,
    private val clock: Clock = Clock.systemUTC(),
    val lifetime: Duration = Duration.ofMinutes(LIFETIME_MINUTES),
) {
    /** A newly created pairing: a secret code for the app and a short code for the user. */
    class Pending(
        val deviceCode: String,
        val userCode: String,
    )

    /** Pairing state as seen by the app. */
    sealed interface Poll {
        /** The user has not confirmed the code yet. */
        data object Waiting : Poll

        /** The code does not exist, has expired or has already been collected. */
        data object Expired : Poll

        /** Confirmed – a new session of the account. */
        data class Ready(
            val session: LoginResult.Success,
        ) : Poll
    }

    /** Result of the user confirming a code. */
    enum class Approval { OK, NOT_FOUND, TOO_MANY_ATTEMPTS }

    private class Entry(
        val userCode: String,
        val device: String?,
        val expiresAt: Instant,
        val ip: String = "",
    ) {
        @Volatile var user: User? = null
    }

    private val entries = ConcurrentHashMap<String, Entry>()

    /** Creates a pairing; null when there are too many pending pairings. */
    fun start(
        device: String?,
        ip: String = "",
    ): Pending? {
        purge()
        // One address must not take all slots and block pairing for everyone else.
        if (entries.size >= MAX_PENDING || ip.isNotEmpty() && entries.values.count { it.ip == ip } >= MAX_PER_IP) return null
        val deviceCode = randomToken()
        var userCode = numericCode()
        while (entries.values.any { it.userCode == userCode }) userCode = numericCode()
        entries[hash(deviceCode)] = Entry(userCode, device, clock.instant().plus(lifetime), ip)
        return Pending(deviceCode, userCode)
    }

    /** The user confirms the code shown on the device; the device gets a session of their account. */
    fun approve(
        code: String,
        user: User,
        ip: String,
    ): Approval {
        val wanted = code.filter(Char::isDigit)
        var found: Entry? = null
        val check =
            auth.limitedCheck(ip, "#pair:${user.id}") {
                // Look-up and assignment at once – two accounts cannot confirm the same code at the same time.
                synchronized(entries) {
                    found = entries.values.firstOrNull { it.userCode == wanted && it.user == null && it.expiresAt.isAfter(clock.instant()) }
                    found?.user = user
                }
                found != null
            }
        return when (check) {
            SetupCodeResult.OK -> Approval.OK
            SetupCodeResult.TOO_MANY_ATTEMPTS -> Approval.TOO_MANY_ATTEMPTS
            SetupCodeResult.INVALID -> Approval.NOT_FOUND
        }
    }

    /** The app asks whether the user has confirmed the code; a confirmed pairing hands out the token only once. */
    fun poll(
        deviceCode: String,
        ip: String,
    ): Poll {
        val key = hash(deviceCode)
        val entry = entries[key]
        val user = entry?.user
        return when {
            entry == null || !entry.expiresAt.isAfter(clock.instant()) -> {
                entries.remove(key)
                Poll.Expired
            }
            user == null -> Poll.Waiting
            entries.remove(key, entry) -> Poll.Ready(auth.openSession(user, ip, entry.device))
            else -> Poll.Expired
        }
    }

    private fun purge() {
        val now = clock.instant()
        entries.entries.removeIf { !it.value.expiresAt.isAfter(now) }
    }

    private fun numericCode(): String = (0 until CODE_DIGITS).joinToString("") { random.nextInt(DIGITS).toString() }

    private fun randomToken(): String =
        ByteArray(TOKEN_BYTES).also(random::nextBytes).let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }

    private fun hash(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    private companion object {
        const val LIFETIME_MINUTES = 10L
        const val MAX_PENDING = 200
        const val MAX_PER_IP = 5
        const val CODE_DIGITS = 8
        const val DIGITS = 10
        const val TOKEN_BYTES = 32
        val random = SecureRandom()
    }
}

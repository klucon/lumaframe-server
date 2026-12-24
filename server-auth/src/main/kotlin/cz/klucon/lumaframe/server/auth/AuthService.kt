/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.auth

import cz.klucon.lumaframe.server.domain.Role
import cz.klucon.lumaframe.server.domain.User
import cz.klucon.lumaframe.server.platform.PasswordHasher
import cz.klucon.lumaframe.server.storage.AccountStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.util.Base64

/** Sign-in rules; the defaults are reasonable for a home server and can be changed. */
data class AuthPolicy(
    /** Longest validity without use; the Session cleanup task signs out earlier according to the administrator's setting. */
    val sessionLifetime: Duration = Duration.ofDays(SESSION_DAYS),
    val failureWindow: Duration = Duration.ofMinutes(FAILURE_WINDOW_MINUTES),
    val maxFailuresPerIp: Int = 20,
    val maxFailuresPerUser: Int = 5,
    val minPasswordLength: Int = 8,
) {
    private companion object {
        const val SESSION_DAYS = 400L
        const val FAILURE_WINDOW_MINUTES = 15L
    }
}

/** Result of a sign-in attempt. */
sealed interface LoginResult {
    /** Signed in; [token] belongs in the cookie, only its hash is stored in the database. */
    data class Success(
        val user: User,
        val token: String,
        val csrfToken: String,
    ) : LoginResult

    /** Wrong name or password, or a disabled account – deliberately not distinguished. */
    data object InvalidCredentials : LoginResult

    /** Too many failed attempts; try again after [retryAfter]. */
    data class TooManyAttempts(
        val retryAfter: Duration,
    ) : LoginResult
}

enum class SetupCodeResult { OK, INVALID, TOO_MANY_ATTEMPTS }

/** Invalid details of a new account. */
class InvalidAccountException(
    message: String,
    /** Machine-readable reason for translating the message in the client. */
    val reason: String,
    val params: Map<String, String> = emptyMap(),
) : IllegalArgumentException(message)

class AuthService(
    private val store: AccountStore,
    private val policy: AuthPolicy = AuthPolicy(),
    private val hasher: PasswordHasher = PasswordHasher(),
    private val clock: Clock = Clock.systemUTC(),
    /** Until the setup wizard is finished, only an administrator may sign in. */
    private val setupCompleted: () -> Boolean = { true },
) {
    // Hash for non-existent accounts: verification takes equally long, so the response time does not reveal whether an account exists.
    private val dummyHash = hasher.hash("lumaframe-dummy-${random.nextLong()}")

    fun hasAnyUser(): Boolean = store.countUsers() > 0

    /** The first administrator (setup wizard); null if an account already exists. */
    fun createFirstAdmin(
        username: String,
        displayName: String,
        password: String,
    ): User? {
        val name = validated(username, password)
        return store.createFirstAdmin(name, displayName.trim().ifEmpty { name }, hasher.hash(password))
    }

    fun createUser(
        username: String,
        displayName: String,
        password: String,
        role: Role,
    ): User {
        val name = validated(username, password)
        return store.createUser(name, displayName.trim().ifEmpty { name }, hasher.hash(password), role)
    }

    private fun validated(
        username: String,
        password: String,
    ): String {
        val name = username.trim()
        if (!USERNAME.matches(name)) {
            throw InvalidAccountException(
                "Username: 1–64 characters, letters, digits, dot, hyphen or underscore",
                "username-invalid",
            )
        }
        if (password.length < policy.minPasswordLength) {
            throw InvalidAccountException(
                "The password must have at least ${policy.minPasswordLength} characters",
                "password-too-short",
                mapOf("min" to policy.minPasswordLength.toString()),
            )
        }
        return name
    }

    fun login(
        username: String,
        password: String,
        ip: String,
        userAgent: String?,
    ): LoginResult {
        // Attempts are counted under the same name used to look up the account (spaces do not bypass the limit).
        // Subjects starting with "#" belong to internal limits (setup code, PIN, pairing) – sign-in must not
        // fill them, otherwise a stranger's attempts would block for example unlocking a profile.
        val subject = username.trim().let { if (it.startsWith("#")) it.trimStart('#') else it }
        val (ipFailures, userFailures) = store.recentFailures(ip, subject, policy.failureWindow)
        val blocked = ipFailures >= policy.maxFailuresPerIp || userFailures >= policy.maxFailuresPerUser
        val user = if (blocked) null else verifiedUser(subject, password)
        if (!blocked) store.recordAttempt(ip, subject, success = user != null)
        return when {
            blocked -> LoginResult.TooManyAttempts(policy.failureWindow)
            user == null -> LoginResult.InvalidCredentials
            else -> startSession(user, ip, userAgent)
        }
    }

    /** Verifies name and password; a non-existent account, a disabled account and a wrong password all return null in the same time. */
    private fun verifiedUser(
        username: String,
        password: String,
    ): User? {
        val account = store.findByUsername(username.trim())
        val passwordOk = hasher.verify(password, account?.passwordHash ?: dummyHash)
        return account?.user?.takeIf { passwordOk && !it.disabled && (it.role == Role.ADMIN || setupCompleted()) }
    }

    /** Opens a session for an already verified user (for example the administrator just created in the wizard). */
    fun openSession(
        user: User,
        ip: String,
        userAgent: String?,
    ): LoginResult.Success = startSession(user, ip, userAgent)

    private fun startSession(
        user: User,
        ip: String,
        userAgent: String?,
    ): LoginResult.Success {
        store.markLogin(user.id)
        val token = randomToken()
        val csrf = randomToken()
        store.createSession(sha256(token), user.id, csrf, clock.instant().plus(policy.sessionLifetime), ip, userAgent)
        return LoginResult.Success(user, token, csrf)
    }

    /**
     * Verifies the wizard's setup code with an attempt limit (the same rules as sign-in,
     * counted under a special name, so the per-name limit applies to all sources together).
     */
    fun checkSetupCode(
        ip: String,
        ok: Boolean,
    ): SetupCodeResult = limitedCheck(ip, SETUP_CODE_SUBJECT) { ok }

    /**
     * Verification with an attempt limit (setup code, profile PIN): failures are counted under a [subject] starting with "#"
     * (not shown in the sign-in log) and also towards the IP address limit. [verify] is not called while blocked.
     */
    fun limitedCheck(
        ip: String,
        subject: String,
        verify: () -> Boolean,
    ): SetupCodeResult {
        require(subject.startsWith("#")) { "An internal attempt subject must start with '#'" }
        val (ipFailures, codeFailures) = store.recentFailures(ip, subject, policy.failureWindow)
        val blocked = ipFailures >= policy.maxFailuresPerIp || codeFailures >= policy.maxFailuresPerUser
        val ok = !blocked && verify()
        if (!blocked && !ok) store.recordAttempt(ip, subject, success = false)
        return when {
            blocked -> SetupCodeResult.TOO_MANY_ATTEMPTS
            ok -> SetupCodeResult.OK
            else -> SetupCodeResult.INVALID
        }
    }

    /** Verifies the token and extends the session; [device] overrides the device name stored at sign-in. */
    fun session(
        token: String,
        device: String? = null,
    ): AuthenticatedSession? =
        store
            .findSession(sha256(token), clock.instant().plus(policy.sessionLifetime), device)
            ?.let { AuthenticatedSession(it.user, it.csrfToken, it.profileId, it.profileName, it.device, it.ip, it.child) }

    fun logout(token: String) = store.deleteSession(sha256(token))

    companion object {
        /** Hash of the session token as stored in the database. */
        fun tokenHash(token: String): String = sha256(token)

        private const val SETUP_CODE_SUBJECT = "#setup-code"
        private const val TOKEN_BYTES = 32
        private val USERNAME = Regex("^[\\p{L}\\p{N}._-]{1,64}$")
        private val random = SecureRandom()

        private fun randomToken(): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(TOKEN_BYTES).also(random::nextBytes))

        private fun sha256(text: String): String =
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}

/** The signed-in user, the session's CSRF token and the active profile (null = the main profile, i.e. the account itself). */
data class AuthenticatedSession(
    val user: User,
    val csrfToken: String,
    val profileId: Long? = null,
    val profileName: String? = null,
    /** Device of the session (for the "now playing" overview). */
    val device: String? = null,
    /** IP address of the session (playback history). */
    val ip: String? = null,
    /** The active profile is a child profile. */
    val child: Boolean = false,
) {
    /** The main profile may manage the account; a restricted profile may not. */
    val isOwner: Boolean get() = profileId == null
}

/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.auth

import cz.klucon.lumaframe.server.domain.Library
import cz.klucon.lumaframe.server.domain.LibraryAccess
import cz.klucon.lumaframe.server.domain.LibraryType
import cz.klucon.lumaframe.server.domain.Profile
import cz.klucon.lumaframe.server.domain.Role
import cz.klucon.lumaframe.server.domain.User
import cz.klucon.lumaframe.server.platform.PasswordHasher
import cz.klucon.lumaframe.server.storage.ProfileChange
import cz.klucon.lumaframe.server.storage.ProfileStore
import cz.klucon.lumaframe.server.storage.SetupStore

/** Invalid profile details (name, PIN, libraries, count limit). */
class InvalidProfileException(
    message: String,
    /** Machine-readable reason for translating the message in the client. */
    val reason: String,
    val params: Map<String, String> = emptyMap(),
) : IllegalArgumentException(message)

enum class SwitchResult { OK, WRONG_PIN, TOO_MANY_ATTEMPTS, NOT_FOUND }

/**
 * Profiles under an account and library access.
 *
 * Rules:
 * - main profile = the account itself; only the main profile manages profiles, a profile is always restricted;
 * - the PIN (4–8 digits) protects switching to a profile on an already signed-in device, it is not a password;
 * - switching to a profile with a PIN always requires the target's PIN (even from the main profile right after sign-in);
 * - switching to a main profile with a PIN requires the PIN – even when the session is already in it after sign-in ("Who's watching?");
 * - a child profile sees only the listed libraries and leaving it always requires a PIN (the target's, otherwise the account's);
 *   the account therefore must have a PIN while it has a child profile;
 * - libraries: an administrator sees everything, an account gets them from the administrator, a profile gets a subset of the account's.
 */
class ProfileService(
    private val store: ProfileStore,
    private val setupStore: SetupStore,
    private val auth: AuthService,
    private val hasher: PasswordHasher = PasswordHasher(),
    /** Vault libraries are visible only to a session that unlocked them. */
    val vault: VaultService = VaultService(setupStore, hasher),
) {
    /** The Radio library follows the internet radio add-ons (big test 28. 12.). */
    val radio = RadioLibrary(setupStore)

    /** Playback preferences of the active profile. */
    val preferences = PreferenceService(store.preferences)

    private val children = ChildProfiles(store)

    /** Profiles of the account as seen by the session. */
    fun profiles(session: AuthenticatedSession): List<Profile> = children.seenFrom(session, store.list(session.user.id))

    fun accountHasPin(userId: Long): Boolean = store.pinHash(userId, null) != null

    fun create(
        user: User,
        name: String,
        pin: String?,
        access: LibraryAccess,
        child: Boolean = false,
    ): Profile {
        if (store.count(user.id) >=
            MAX_PROFILES
        ) {
            throw InvalidProfileException(
                "An account can have at most $MAX_PROFILES profiles",
                "profile-limit",
                mapOf(
                    "max" to MAX_PROFILES.toString(),
                ),
            )
        }
        if (child) children.checkAccess(user.id, access)
        return store.create(user.id, checkedName(name), pin?.takeIf { it.isNotEmpty() }?.let(::hashPin), checkedAccess(user, access), child)
    }

    /** [pin]: null = unchanged, "" = remove, otherwise the new PIN. */
    fun update(
        user: User,
        id: Long,
        name: String?,
        pin: String?,
        access: LibraryAccess?,
        child: Boolean? = null,
    ): Profile? {
        val before = store.find(user.id, id) ?: return null
        if (child ?: before.child) children.checkAccess(user.id, access ?: LibraryAccess(before.allLibraries, before.libraryIds))
        return store.update(
            user.id,
            id,
            ProfileChange(
                name = name?.let(::checkedName),
                pinHash = pin?.let { if (it.isEmpty()) "" else hashPin(it) },
                access = access?.let { checkedAccess(user, it) },
                child = child,
            ),
        )
    }

    fun delete(
        userId: Long,
        id: Long,
    ): Boolean = store.delete(userId, id)

    /** PIN of the main profile: "" or null removes it. */
    fun setAccountPin(
        userId: Long,
        pin: String?,
    ) {
        if (pin.isNullOrEmpty()) children.checkPinRemoval(userId)
        store.setAccountPin(userId, pin?.takeIf { it.isNotEmpty() }?.let(::hashPin))
    }

    /** Switches the session's profile according to the PIN rules; [target] null = main profile. */
    fun switch(
        session: AuthenticatedSession,
        tokenHash: String,
        target: Long?,
        pin: String?,
        ip: String,
    ): SwitchResult {
        val userId = session.user.id
        val exists = target == null || store.find(userId, target) != null
        val pinHash = if (exists) children.pinHash(session, target) else null
        val needsPin = exists && pinHash != null && (target != session.profileId || target == null)
        val check =
            if (needsPin) auth.limitedCheck(ip, "#pin:$userId") { pin != null && hasher.verify(pin, pinHash) } else SetupCodeResult.OK
        val result =
            when {
                !exists -> SwitchResult.NOT_FOUND
                check == SetupCodeResult.TOO_MANY_ATTEMPTS -> SwitchResult.TOO_MANY_ATTEMPTS
                check == SetupCodeResult.INVALID -> SwitchResult.WRONG_PIN
                else -> SwitchResult.OK
            }
        if (result == SwitchResult.OK) store.setSessionProfile(tokenHash, target)
        return result
    }

    /** Library access of the account (an administrator always has everything). */
    fun accountAccess(user: User): LibraryAccess = if (user.role == Role.ADMIN) LibraryAccess.ALL else store.accountAccess(user.id)

    fun setAccountAccess(
        userId: Long,
        access: LibraryAccess,
    ): Boolean = store.setAccountAccess(userId, access)

    fun storedAccountAccess(userId: Long): LibraryAccess = store.accountAccess(userId)

    /** Libraries visible in the session: account ∩ active profile; vault ones only once unlocked, or with [includeVault]. */
    fun visibleLibraries(
        session: AuthenticatedSession,
        includeVault: Boolean = false,
    ): List<Library> {
        val account = accountAccess(session.user)
        val profile = session.profileId?.let { store.find(session.user.id, it) }
        val access = if (profile == null) account else account.intersect(LibraryAccess(profile.allLibraries, profile.libraryIds))
        val libraries = setupStore.libraries().filter { access.allows(it.id) }
        val hide = !includeVault && libraries.any { it.vault } && !vault.isUnlocked(session)
        return if (hide) libraries.filter { !it.vault } else libraries
    }

    /** VOD is a library: access = a visible library of the VOD type. */
    fun canAccessVod(session: AuthenticatedSession): Boolean = visibleLibraries(session).any { it.type == LibraryType.VOD }

    private fun checkedName(name: String): String {
        val trimmed = name.trim()
        if (trimmed.isEmpty() ||
            trimmed.length > MAX_NAME
        ) {
            throw InvalidProfileException(
                "Profile name: 1–$MAX_NAME characters",
                "profile-name",
                mapOf(
                    "max" to MAX_NAME.toString(),
                ),
            )
        }
        return trimmed
    }

    private fun hashPin(pin: String): String {
        if (!PIN.matches(pin)) throw InvalidProfileException("The PIN must have 4–8 digits", "pin-format")
        return hasher.hash(pin)
    }

    /** A profile may only get libraries the account can see. */
    private fun checkedAccess(
        user: User,
        access: LibraryAccess,
    ): LibraryAccess {
        val account = accountAccess(user)
        if (!access.all && access.libraryIds.any { !account.allows(it) }) {
            throw InvalidProfileException("A profile may only have libraries the account can access", "profile-libraries")
        }
        return access
    }

    internal companion object {
        const val MAX_PROFILES = 10
        const val MAX_NAME = 40
        val PIN = Regex("^[0-9]{4,8}$")
    }
}

/** The session could unlock a vault: it has access to a vault library and the vault PIN is set. */
fun ProfileService.vaultAvailable(session: AuthenticatedSession): Boolean =
    visibleLibraries(session, includeVault = true).any { it.vault } && vault.hasPin()

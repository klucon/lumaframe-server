/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.auth

import cz.klucon.lumaframe.server.domain.LibraryAccess
import cz.klucon.lumaframe.server.domain.Profile
import cz.klucon.lumaframe.server.storage.ProfileStore

/** Child profile rules: it sees only the listed libraries and the only way out is the PIN. */
internal class ChildProfiles(
    private val store: ProfileStore,
) {
    /** Libraries must be listed explicitly (a new one does not appear to the child by itself) and the account must have a PIN. */
    fun checkAccess(
        userId: Long,
        access: LibraryAccess,
    ) {
        if (access.all) throw InvalidProfileException("Choose the libraries the child profile may see", "child-libraries")
        if (store.pinHash(userId, null) == null) throw InvalidProfileException("Set the main profile PIN first", "child-needs-pin")
    }

    fun checkPinRemoval(userId: Long) {
        if (store.list(userId).any { it.child }) {
            throw InvalidProfileException("While you have a child profile, the main profile must have a PIN", "child-keeps-pin")
        }
    }

    /** PIN for switching to [target] (null = main profile); from a child profile to one without its own PIN, the account PIN applies. */
    fun pinHash(
        session: AuthenticatedSession,
        target: Long?,
    ): String? {
        val own = store.pinHash(session.user.id, target)
        val leaves = own == null && target != null && session.child && store.find(session.user.id, target)?.child == false
        return if (leaves) store.pinHash(session.user.id, null) else own
    }

    /** From a child profile all non-child profiles are behind a PIN, so the client asks for it. */
    fun seenFrom(
        session: AuthenticatedSession,
        profiles: List<Profile>,
    ): List<Profile> = if (session.child) profiles.map { if (it.child) it else it.copy(hasPin = true) } else profiles
}

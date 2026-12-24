/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.domain

/** Account role: an administrator may manage the server, a user may only use the libraries. */
enum class Role(
    val code: String,
) {
    ADMIN("admin"),
    USER("user"),
    ;

    companion object {
        fun of(code: String): Role = entries.first { it.code == code }
    }
}

/** A user account (without the password hash – it never leaves the authentication layer). */
data class User(
    val id: Long,
    val username: String,
    val displayName: String,
    val role: Role,
    val disabled: Boolean,
)

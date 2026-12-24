/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/** The PostgreSQL connection derived from an address in the form `postgresql://user:password@host:port/database`. */
data class DatabaseConfig(
    val jdbcUrl: String,
    val user: String,
    val password: String,
) {
    override fun toString(): String = "DatabaseConfig(jdbcUrl=$jdbcUrl, user=$user, password=***)"

    companion object {
        private const val DEFAULT_PORT = 5432

        fun parse(url: String): DatabaseConfig {
            val uri = URI(url.trim())
            require(uri.scheme == "postgresql" || uri.scheme == "postgres") {
                "The database address must start with postgresql:// (given: ${uri.scheme}://…)"
            }
            val credentials = uri.rawUserInfo?.split(":", limit = 2).orEmpty()
            require(credentials.size == 2 && credentials[0].isNotEmpty()) { "The database address must contain a user and password" }
            val database = uri.path.trim('/')
            require(database.isNotEmpty()) { "The database address must contain the database name" }
            val port = if (uri.port > 0) uri.port else DEFAULT_PORT
            val query = uri.rawQuery?.let { "?$it" }.orEmpty()
            return DatabaseConfig(
                jdbcUrl = "jdbc:postgresql://${uri.host}:$port/$database$query",
                user = decode(credentials[0]),
                password = decode(credentials[1]),
            )
        }

        // Percent-encoding per RFC 3986: "+" in a password is a plus, not a space (URLDecoder is for forms)
        private fun decode(value: String) = URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8)
    }
}

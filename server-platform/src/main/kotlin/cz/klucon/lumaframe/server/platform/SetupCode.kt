/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.platform

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Setup code: without it the first administrator cannot be created in the wizard. It protects a fresh instance
 * reachable from the internet, so that a stranger cannot finish the wizard before the owner.
 * The code is created on first start in `/config/setup-code` (600) and the server prints it to the log.
 */
class SetupCode private constructor(
    val value: String,
) {
    fun matches(candidate: String): Boolean {
        val normalized = candidate.trim().uppercase().replace(" ", "")
        return MessageDigest.isEqual(normalized.toByteArray(), value.toByteArray())
    }

    override fun toString(): String = "SetupCode(***)"

    companion object {
        const val FILE = "setup-code"

        // Without characters that are easily confused (0/O, 1/I/L).
        private const val ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"
        private const val LENGTH = 8
        private val random = SecureRandom()

        fun openOrCreate(configDir: Path): SetupCode {
            val file = configDir.resolve(FILE)
            if (!Files.exists(file)) {
                val code = buildString { repeat(LENGTH) { append(ALPHABET[random.nextInt(ALPHABET.length)]) } }
                SecureFiles.writeNew(file, code.toByteArray(), "rw-------")
            }
            return SetupCode(Files.readString(file).trim())
        }
    }
}

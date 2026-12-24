/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.platform

import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * Passwords as Argon2id in the PHC format (`$argon2id$v=19$m=…,t=…,p=…$salt$hash`).
 * The parameters are stored in the hash, so changing them later does not break old passwords.
 * Defaults follow the OWASP recommendation (19 MiB, 2 passes) so that even a weaker NAS handles sign-in.
 */
class PasswordHasher(
    private val memoryKib: Int = 19_456,
    private val iterations: Int = 2,
    private val parallelism: Int = 1,
) {
    fun hash(password: String): String {
        val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
        val out = derive(password, salt, memoryKib, iterations, parallelism, HASH_BYTES)
        return "\$argon2id\$v=19\$m=$memoryKib,t=$iterations,p=$parallelism\$${b64(salt)}\$${b64(out)}"
    }

    /** Verifies a password; an invalid or foreign hash format means a mismatch, not an exception. */
    fun verify(
        password: String,
        encoded: String,
    ): Boolean {
        val parsed = parse(encoded) ?: return false
        val actual = derive(password, parsed.salt, parsed.memory, parsed.iterations, parsed.parallelism, parsed.hash.size)
        return MessageDigest.isEqual(actual, parsed.hash)
    }

    private class Parsed(
        val memory: Int,
        val iterations: Int,
        val parallelism: Int,
        val salt: ByteArray,
        val hash: ByteArray,
    )

    private fun parse(encoded: String): Parsed? =
        runCatching {
            val parts = encoded.split('$')
            require(parts.size == PHC_PARTS && parts[1] == "argon2id" && parts[2] == "v=19")
            val params = parts[3].split(',').associate { it.substringBefore('=') to it.substringAfter('=').toInt() }
            Parsed(params.getValue("m"), params.getValue("t"), params.getValue("p"), unb64(parts[4]), unb64(parts[5]))
        }.getOrNull()

    private fun derive(
        password: String,
        salt: ByteArray,
        memory: Int,
        iterations: Int,
        parallelism: Int,
        length: Int,
    ): ByteArray {
        val params =
            Argon2Parameters
                .Builder(Argon2Parameters.ARGON2_id)
                .withVersion(Argon2Parameters.ARGON2_VERSION_13)
                .withMemoryAsKB(memory)
                .withIterations(iterations)
                .withParallelism(parallelism)
                .withSalt(salt)
                .build()
        val out = ByteArray(length)
        Argon2BytesGenerator().apply { init(params) }.generateBytes(password.toByteArray(Charsets.UTF_8), out)
        return out
    }

    private fun b64(bytes: ByteArray) = Base64.getEncoder().withoutPadding().encodeToString(bytes)

    private fun unb64(text: String) = Base64.getDecoder().decode(text)

    private companion object {
        const val SALT_BYTES = 16
        const val HASH_BYTES = 32
        const val PHC_PARTS = 6
        val random = SecureRandom()
    }
}

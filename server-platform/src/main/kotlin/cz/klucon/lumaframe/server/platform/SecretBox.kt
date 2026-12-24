/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.platform

import java.nio.file.Files
import java.nio.file.Path
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Encryption of secrets (add-on API keys, credentials) with a key stored in the configuration folder.
 * AES-256-GCM, output `v1:` + Base64(nonce + ciphertext). The key is created on first start with mode 600.
 */
class SecretBox private constructor(
    private val key: SecretKeySpec,
) {
    fun encrypt(plain: String): String {
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, nonce))
        return PREFIX + Base64.getEncoder().encodeToString(nonce + cipher.doFinal(plain.toByteArray(Charsets.UTF_8)))
    }

    fun decrypt(sealed: String): String {
        require(sealed.startsWith(PREFIX)) { "Unknown format of the encrypted secret" }
        val data = Base64.getDecoder().decode(sealed.removePrefix(PREFIX))
        require(data.size > NONCE_BYTES) { "Corrupted encrypted secret" }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, data, 0, NONCE_BYTES))
        return String(cipher.doFinal(data, NONCE_BYTES, data.size - NONCE_BYTES), Charsets.UTF_8)
    }

    override fun toString(): String = "SecretBox(***)"

    companion object {
        const val KEY_FILE = "secrets.key"
        private const val PREFIX = "v1:"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val KEY_BYTES = 32
        private const val NONCE_BYTES = 12
        private const val TAG_BITS = 128
        private val random = SecureRandom()

        /**
         * Loads the key from [configDir], or creates it if it does not exist yet.
         * An existing key is never overwritten: losing it would mean losing all stored secrets.
         */
        fun openOrCreate(configDir: Path): SecretBox {
            val file = configDir.resolve(KEY_FILE)
            if (!Files.exists(file)) createKey(file)
            val bytes = Files.readAllBytes(file)
            check(bytes.size == KEY_BYTES) { "File $file has an invalid size (${bytes.size} B instead of $KEY_BYTES B)" }
            return SecretBox(SecretKeySpec(bytes, "AES"))
        }

        private fun createKey(file: Path) {
            SecureFiles.writeNew(file, ByteArray(KEY_BYTES).also(random::nextBytes), "rw-------")
        }
    }
}

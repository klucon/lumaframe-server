/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.platform

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Signed media addresses for clients that load images and video by address only, without a token header
 * (Streamlet). A signature is valid for one item only and only until [exp], so a leaked address gives no account access.
 * HMAC-SHA256 with a key in the configuration folder (created on first start with mode 600).
 */
class MediaSigner private constructor(
    private val key: SecretKeySpec,
) {
    /** Signature of the [resource] path (for example "files/12") valid until [exp] (Unix seconds). */
    fun sign(
        resource: String,
        exp: Long,
    ): String {
        val mac = Mac.getInstance(ALGORITHM)
        mac.init(key)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal("$resource|$exp".toByteArray()))
    }

    /** Address segment "{exp}/{signature}" valid for [seconds] from now. */
    fun path(
        resource: String,
        seconds: Long,
        now: Instant = Instant.now(),
    ): String {
        val exp = now.epochSecond + seconds
        return "$exp/${sign(resource, exp)}"
    }

    fun verify(
        resource: String,
        exp: Long,
        signature: String,
        now: Instant = Instant.now(),
    ): Boolean = exp >= now.epochSecond && MessageDigest.isEqual(sign(resource, exp).toByteArray(), signature.toByteArray())

    override fun toString(): String = "MediaSigner(***)"

    companion object {
        const val KEY_FILE = "media-signing.key"
        private const val ALGORITHM = "HmacSHA256"
        private const val KEY_BYTES = 32

        fun openOrCreate(configDir: Path): MediaSigner {
            val file = configDir.resolve(KEY_FILE)
            if (!Files.exists(file)) SecureFiles.writeNew(file, ByteArray(KEY_BYTES).also(SecureRandom()::nextBytes), "rw-------")
            return MediaSigner(SecretKeySpec(Files.readAllBytes(file), ALGORITHM))
        }
    }
}

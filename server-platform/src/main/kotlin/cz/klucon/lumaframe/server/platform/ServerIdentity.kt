/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.platform

import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec

/**
 * Identity of the server instance: an Ed25519 key pair created on first start.
 * Used to sign challenges in the federation of Lumaframe Servers. [id] is the public key fingerprint.
 */
class ServerIdentity private constructor(
    private val keyPair: KeyPair,
) {
    /** Public server identifier: the first 16 bytes of the SHA-256 of the public key as hex. */
    val id: String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(keyPair.public.encoded)
            .take(ID_BYTES)
            .joinToString("") { "%02x".format(it) }

    val publicKey: ByteArray get() = keyPair.public.encoded

    fun sign(data: ByteArray): ByteArray =
        Signature.getInstance(ALGORITHM).run {
            initSign(keyPair.private)
            update(data)
            sign()
        }

    override fun toString(): String = "ServerIdentity(id=$id)"

    companion object {
        const val PRIVATE_FILE = "server-identity.key"
        const val PUBLIC_FILE = "server-identity.pub"
        private const val ALGORITHM = "Ed25519"
        private const val ID_BYTES = 16

        fun verify(
            publicKey: ByteArray,
            data: ByteArray,
            signature: ByteArray,
        ): Boolean =
            runCatching {
                val key = KeyFactory.getInstance(ALGORITHM).generatePublic(X509EncodedKeySpec(publicKey))
                Signature.getInstance(ALGORITHM).run {
                    initVerify(key)
                    update(data)
                    verify(signature)
                }
            }.getOrDefault(false)

        /** Loads the identity from [configDir], or creates it. An existing key is never overwritten. */
        fun openOrCreate(configDir: Path): ServerIdentity {
            val private = configDir.resolve(PRIVATE_FILE)
            val public = configDir.resolve(PUBLIC_FILE)
            if (!Files.exists(private)) {
                // The private key is written last: its existence means a complete identity.
                // A public key without the private one is a leftover of an interrupted attempt and useless on its own.
                val pair = KeyPairGenerator.getInstance(ALGORITHM).generateKeyPair()
                Files.deleteIfExists(public)
                SecureFiles.writeNew(public, pair.public.encoded, "rw-r--r--")
                SecureFiles.writeNew(private, pair.private.encoded, "rw-------")
            }
            val factory = KeyFactory.getInstance(ALGORITHM)
            val pair =
                KeyPair(
                    factory.generatePublic(X509EncodedKeySpec(Files.readAllBytes(public))),
                    factory.generatePrivate(PKCS8EncodedKeySpec(Files.readAllBytes(private))),
                )
            return ServerIdentity(pair)
        }
    }
}

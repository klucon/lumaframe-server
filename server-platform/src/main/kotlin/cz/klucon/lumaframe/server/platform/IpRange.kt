/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.platform

import java.net.InetAddress

/** An IP address or CIDR range (IPv4 and IPv6). No name resolution through DNS. */
data class IpRange(
    val network: ByteArray,
    val prefix: Int,
) {
    fun contains(address: String): Boolean {
        val bytes = literalBytes(address)
        return bytes != null && bytes.size == network.size && matches(bytes)
    }

    private fun matches(bytes: ByteArray): Boolean =
        bytes.indices.all { i ->
            val bits = (prefix - i * BYTE_BITS).coerceIn(0, BYTE_BITS)
            val mask = if (bits == 0) 0 else (FULL_BYTE shl (BYTE_BITS - bits)) and FULL_BYTE
            (bytes[i].toInt() and mask) == (network[i].toInt() and mask)
        }

    override fun toString(): String = "${InetAddress.getByAddress(network).hostAddress}/$prefix"

    override fun equals(other: Any?): Boolean = other is IpRange && prefix == other.prefix && network.contentEquals(other.network)

    override fun hashCode(): Int = 31 * network.contentHashCode() + prefix

    companion object {
        private const val BYTE_BITS = 8
        private const val FULL_BYTE = 0xFF
        private val IPV4 = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
        private val IPV6 = Regex("""^[0-9a-fA-F:.]+$""")

        fun parse(raw: String): IpRange? {
            val parts = raw.trim().split('/', limit = 2)
            val bytes = literalBytes(parts[0])
            val max = (bytes?.size ?: 0) * BYTE_BITS
            val prefix = if (parts.size == 2) parts[1].toIntOrNull() else max
            return if (bytes != null && prefix != null && prefix in 0..max) IpRange(bytes, prefix) else null
        }

        /** Number of bits of a full address for a literal (32 for IPv4, 128 for IPv6), otherwise -1. */
        fun fullPrefix(raw: String): Int = literalBytes(raw)?.let { it.size * BYTE_BITS } ?: -1

        private fun literalBytes(raw: String): ByteArray? {
            val s = raw.trim().removePrefix("[").removeSuffix("]")
            // Literals only: otherwise InetAddress.getByName would resolve the name through DNS.
            val literal = (IPV4.matches(s) && s.split('.').all { it.toInt() <= FULL_BYTE }) || (':' in s && IPV6.matches(s))
            return if (literal) runCatching { InetAddress.getByName(s).address }.getOrNull() else null
        }
    }
}

/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import java.net.URI
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * Live TV over DASH: the server does not remux, it only passes on the provider's manifest and segments. A session holds the
 * manifest address and the `BaseURL` level addresses (with the provider's tokens); the client knows only random session and address IDs.
 * A viewer has at most one session; a session without a request for [idleMillis] expires.
 */
class LiveDashSessions(
    private val clock: () -> Long = System::currentTimeMillis,
    private val idleMillis: Long = IDLE_MILLIS,
) {
    class Session internal constructor(
        val id: String,
        internal val owner: String,
        val provider: String,
        val manifest: String,
        val userAgent: String?,
    ) {
        internal val bases = ConcurrentHashMap<String, String>()
        private val ids = ConcurrentHashMap<String, String>()

        /** Hosts verified as public (DNS is not checked for every segment). */
        internal val publicHosts: MutableSet<String> = ConcurrentHashMap.newKeySet()

        @Volatile internal var seen: Long = 0

        /** The source for which "broadcasting" is recorded after the first segment. */
        internal val unconfirmed = AtomicReference<Long?>()

        /** The ID of a provider address for the manifest; the same address = the same ID. */
        fun register(url: String): String =
            ids.computeIfAbsent(url) {
                if (bases.size >= MAX_BASES) error("Too many addresses in the manifest")
                (bases.size + 1).toString().also { id -> bases[id] = url }
            }

        /** The segment address at the provider: only under a registered address and on the same server; otherwise null. */
        fun target(
            base: String,
            path: String,
            query: String?,
        ): String? {
            val root = bases[base]?.let { runCatching { URI(it) }.getOrNull() }
            val resolved =
                root?.takeIf { safe(path) }?.let {
                    runCatching {
                        it.resolve(
                            path + (
                                query?.let { q ->
                                    "?$q"
                                } ?: ""
                            ),
                        )
                    }.getOrNull()
                }
            // The manifest query (token) applies to segments too when the template has none
            val full =
                if (resolved != null && inheritsToken(root.rawQuery, resolved.rawQuery)) {
                    "$resolved?${root.rawQuery}"
                } else {
                    resolved?.toString()
                }
            return full?.takeIf { root != null && sameOrigin(URI(it), root) }
        }

        private fun inheritsToken(
            base: String?,
            own: String?,
        ) = base != null && own == null

        private fun safe(path: String) = path.isNotEmpty() && path.length <= MAX_PATH && ".." !in path && !path.startsWith("/")
    }

    private val sessions = ConcurrentHashMap<String, Session>()
    private val random = SecureRandom()

    @Synchronized
    fun open(
        owner: String,
        provider: String,
        manifest: String,
        userAgent: String?,
    ): Session {
        prune()
        sessions.values.filter { it.owner == owner && owner.isNotEmpty() }.forEach { sessions.remove(it.id) }
        if (sessions.size >= MAX_SESSIONS) sessions.values.minByOrNull { it.seen }?.let { sessions.remove(it.id) }
        val id = ByteArray(ID_BYTES).also(random::nextBytes).joinToString("") { "%02x".format(it) }
        return Session(id, owner, provider, manifest, userAgent).also {
            it.seen = clock()
            sessions[id] = it
        }
    }

    /** A session by ID (that is the only authorization – players download segments without a sign-in session); refreshes presence. */
    fun get(id: String): Session? = sessions[id]?.takeIf { clock() - it.seen <= idleMillis }?.also { it.seen = clock() }

    /** The viewer switched to a stream through FFmpeg: their DASH session ends. */
    fun leave(owner: String) {
        if (owner.isNotEmpty()) sessions.values.removeIf { it.owner == owner }
    }

    fun close(id: String) {
        sessions.remove(id)
    }

    /** Running provider sessions (they count towards the connection limit). */
    fun active(
        provider: String,
        except: String = "",
    ): Int {
        prune()
        return sessions.values.count { it.provider == provider && (except.isEmpty() || it.owner != except) }
    }

    private fun prune() {
        val limit = clock() - idleMillis
        sessions.values.removeIf { it.seen < limit }
    }

    companion object {
        const val IDLE_MILLIS = 60_000L
        const val MAX_SESSIONS = 200
        const val MAX_BASES = 64
        const val MAX_PATH = 1_000
        const val ID_BYTES = 24
    }
}

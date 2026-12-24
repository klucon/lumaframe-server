/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.app

import cz.klucon.lumaframe.server.domain.ServerInfo
import org.slf4j.LoggerFactory
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import javax.jmdns.JmDNS
import javax.jmdns.ServiceInfo

/**
 * Announces the server on the local network: the DNS-SD service `_lumaframe._tcp` on every interface with an IPv4
 * address from the local network. A client (the TV setup wizard) finds the server without typing an address and
 * verifies it via `/api/v1/system/info`. In a container with a bridge network the announcement does not reach the
 * home network – there Avahi on the host announces the service (deploy/avahi/lumaframe.service).
 */
internal class Discovery private constructor() : AutoCloseable {
    private val responders = mutableListOf<JmDNS>()
    private var closed = false

    @Synchronized
    private fun add(responder: JmDNS): Boolean {
        if (closed) return false
        responders += responder
        return true
    }

    @Synchronized
    override fun close() {
        closed = true
        responders.forEach { runCatching { it.close() } }
        responders.clear()
    }

    companion object {
        const val SERVICE_TYPE = "_lumaframe._tcp.local."
        private val log = LoggerFactory.getLogger(Discovery::class.java)

        /** Starts the announcement in the background; a network error does not stop the server. */
        fun start(
            port: Int,
            info: ServerInfo,
        ): Discovery {
            val discovery = Discovery()
            Thread({
                for (address in lanAddresses()) {
                    runCatching {
                        val responder = JmDNS.create(address, hostLabel())
                        // Closed while being created: shut the new announcement down right away.
                        if (!discovery.add(responder)) return@runCatching responder.close()
                        responder.registerService(serviceInfo(port, info))
                        log.info("Announced on the network (mDNS {}): {}:{}", SERVICE_TYPE, address.hostAddress, port)
                    }.onFailure { log.warn("Network announcement on {} failed: {}", address.hostAddress, it.message) }
                }
            }, "lumaframe-discovery").apply { isDaemon = true }.start()
            return discovery
        }

        internal fun serviceInfo(
            port: Int,
            info: ServerInfo,
        ): ServiceInfo = ServiceInfo.create(SERVICE_TYPE, "Lumaframe Server (${hostLabel()})", port, 0, 0, txt(info))

        internal fun txt(info: ServerInfo): Map<String, String> =
            mapOf("id" to info.serverId, "version" to info.version, "path" to "/", "api" to "/api/v1/system/info")

        /** Interfaces of container and virtual machine networks (Docker, Podman, libvirt, LXC, CNI). */
        internal fun bridge(name: String): Boolean = BRIDGES.any { name.startsWith(it) }

        private val BRIDGES = listOf("docker", "br-", "veth", "virbr", "lxc", "lxd", "cni", "flannel", "podman", "vmnet", "vboxnet")

        private fun hostLabel(): String =
            runCatching { InetAddress.getLocalHost().hostName.substringBefore('.') }
                .getOrNull()
                ?.takeIf { it.isNotBlank() } ?: "lumaframe"

        /** IPv4 addresses of active multicast interfaces, excluding loopback and container and virtual machine networks. */
        internal fun lanAddresses(): List<InetAddress> =
            NetworkInterface
                .networkInterfaces()
                .toList()
                .filter { it.isUp && !it.isLoopback && !it.isVirtual && it.supportsMulticast() && !bridge(it.name) }
                .flatMap { it.inetAddresses.toList() }
                .filter { it is Inet4Address && it.isSiteLocalAddress }
    }
}

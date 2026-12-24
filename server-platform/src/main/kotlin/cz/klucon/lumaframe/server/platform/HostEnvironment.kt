/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.platform

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.NetworkInterface
import java.nio.file.Files
import java.nio.file.Path

/** What the server sees of its environment: network addresses and devices for hardware transcoding. */
data class HostEnvironment(
    /**
     * Addresses on which the server is reachable on the local network (without loopback). In a container the list is empty:
     * the container address is not reachable from the home network and the server does not know the host address.
     */
    val networkAddresses: List<String>,
    /** Intel/AMD GPU nodes (VAAPI/QSV), for example /dev/dri/renderD128. */
    val renderNodes: List<String>,
    /** Je k dispozici NVIDIA (NVENC/NVDEC)? */
    val nvidia: Boolean,
    /** Does the server run in a container (Docker, Podman)? Then the address and port follow the mapping in compose.yaml. */
    val inContainer: Boolean = false,
) {
    companion object {
        /** [devRoot] can be replaced with a temporary folder in tests. */
        fun detect(
            devRoot: Path = Path.of("/dev"),
            containerMarkers: List<Path> = CONTAINER_MARKERS,
        ): HostEnvironment {
            val inContainer = containerMarkers.any { Files.exists(it) }
            return HostEnvironment(
                networkAddresses = if (inContainer) emptyList() else networkAddresses(),
                renderNodes = renderNodes(devRoot.resolve("dri")),
                nvidia = Files.exists(devRoot.resolve("nvidiactl")),
                inContainer = inContainer,
            )
        }

        /** Markers created by Docker (/.dockerenv) and Podman (/run/.containerenv). */
        val CONTAINER_MARKERS: List<Path> = listOf(Path.of("/.dockerenv"), Path.of("/run/.containerenv"))

        /**
         * Addresses of physical and VPN interfaces. Virtual networks of Docker and virtualisation (docker0, br-…, veth…, virbr…)
         * are skipped: they are not reachable from the home network and the wizard would send the user there for nothing.
         */
        private fun networkAddresses(): List<String> =
            runCatching {
                NetworkInterface
                    .networkInterfaces()
                    .toList()
                    .filter { it.isUp && !it.isLoopback && !isVirtual(it.name) }
                    .flatMap { it.inetAddresses().toList() }
                    .filter { it is Inet4Address || (it is Inet6Address && !it.isLinkLocalAddress) }
                    .map { it.hostAddress.substringBefore('%') }
                    .sortedBy(::addressRank)
            }.getOrDefault(emptyList())

        /** Display order: home LAN, then VPN (for example Tailscale 100.64.0.0/10), other IPv4, IPv6 last. */
        internal fun addressRank(address: String): Int =
            RANKED_RANGES.indexOfFirst { it.contains(address) }.takeIf { it >= 0 }
                ?: if (':' in address) RANKED_RANGES.size + 1 else RANKED_RANGES.size

        private val RANKED_RANGES =
            listOf("192.168.0.0/16", "10.0.0.0/8", "172.16.0.0/12", "100.64.0.0/10").map { IpRange.parse(it)!! }

        internal fun isVirtual(name: String): Boolean = VIRTUAL_PREFIXES.any { name.startsWith(it) }

        private val VIRTUAL_PREFIXES = listOf("docker", "br-", "veth", "virbr", "vnet", "cni", "podman", "lxc", "flannel")

        private fun renderNodes(dri: Path): List<String> =
            if (!Files.isDirectory(dri)) {
                emptyList()
            } else {
                Files.list(dri).use { files ->
                    files
                        .map { it.toString() }
                        .filter { it.substringAfterLast('/').startsWith("renderD") }
                        .sorted()
                        .toList()
                }
            }
    }
}

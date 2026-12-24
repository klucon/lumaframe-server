/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.platform

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class PlatformTest {
    private val root: Path = createTempDirectory("lumaframe-platform-test")
    private val config: Path = Files.createDirectory(root.resolve("config"))
    private val cache: Path = Files.createDirectory(root.resolve("cache"))
    private val baseEnv =
        mapOf(
            "LUMAFRAME_CONFIG_DIR" to config.toString(),
            "LUMAFRAME_CACHE_DIR" to cache.toString(),
            "LUMAFRAME_DATABASE_URL" to "postgresql://u:tajne@db/m_test",
        )

    @AfterTest
    fun cleanUp() {
        // Delete only the test's own temporary folder.
        root.toFile().deleteRecursively()
    }

    @Test
    fun defaultsAndEnvironmentOverFile() {
        assertEquals(AppConfig.DEFAULT_PORT, AppConfig.load(baseEnv).port)
        config.resolve(AppConfig.CONFIG_FILE).writeText("LUMAFRAME_PORT=9100\nLUMAFRAME_LOG_LEVEL=debug\n")
        val fromFile = AppConfig.load(baseEnv)
        assertEquals(9100, fromFile.port)
        assertEquals("DEBUG", fromFile.logLevel)
        assertEquals(9200, AppConfig.load(baseEnv + ("LUMAFRAME_PORT" to "9200")).port)
        assertTrue(AppConfig.load(baseEnv).discovery)
        assertEquals(false, AppConfig.load(baseEnv + ("LUMAFRAME_DISCOVERY" to "off")).discovery)
        assertFailsWith<ConfigException> { AppConfig.load(baseEnv + ("LUMAFRAME_DISCOVERY" to "maybe")) }
    }

    @Test
    fun networkSettings() {
        val c = AppConfig.load(baseEnv)
        assertEquals("0.0.0.0", c.bindAddress, "default: all interfaces (LAN, internet through a proxy)")
        val custom =
            AppConfig.load(
                baseEnv +
                    mapOf(
                        "LUMAFRAME_BIND_ADDRESS" to "::",
                        "LUMAFRAME_PUBLIC_URL" to "https://media.example.cz/",
                        "LUMAFRAME_TRUSTED_PROXIES" to "172.18.0.1, 10.0.0.0/8",
                    ),
            )
        assertEquals("::", custom.bindAddress)
        assertEquals("https://media.example.cz", custom.publicUrl)
        assertEquals(2, custom.trustedProxies.size)
        val e =
            assertFailsWith<ConfigException> {
                AppConfig.load(
                    baseEnv +
                        mapOf(
                            "LUMAFRAME_BIND_ADDRESS" to "localhost",
                            "LUMAFRAME_PUBLIC_URL" to "media.example.cz",
                            "LUMAFRAME_TRUSTED_PROXIES" to "caddy",
                        ),
                )
            }
        assertEquals(3, e.problems.size, e.problems.joinToString())
    }

    @Test
    fun reportsAllProblemsAtOnce() {
        val e =
            assertFailsWith<ConfigException> {
                AppConfig.load(
                    mapOf(
                        "LUMAFRAME_CONFIG_DIR" to root.resolve("neexistuje").toString(),
                        "LUMAFRAME_CACHE_DIR" to cache.toString(),
                        "LUMAFRAME_PORT" to "70000",
                        "LUMAFRAME_LOG_LEVEL" to "hlasite",
                    ),
                )
            }
        assertEquals(4, e.problems.size, e.problems.joinToString())
        assertTrue(e.problems.any { "LUMAFRAME_DATABASE_URL" in it })
        assertTrue(e.problems.any { "LUMAFRAME_PORT" in it })
    }

    @Test
    fun configurationDoesNotPrintPassword() {
        assertFalse("tajne" in AppConfig.load(baseEnv).toString())
    }

    @Test
    fun secretMasking() {
        val text =
            "db postgresql://lumaframe:heslo123@db:5432/x, Authorization: Bearer abc.def, " +
                "api_key=XYZ password=\"p@ss\" X-Emby-Token: 999 {\"token\": \"t1\"}"
        val out = Redaction.redact(text)
        listOf("heslo123", "abc.def", "XYZ", "p@ss", "999", "t1").forEach { assertFalse(it in out, "$it remained in: $out") }
        assertTrue("postgresql://lumaframe:***@db:5432/x" in out, out)
    }

    @Test
    fun secretEncryption() {
        val box = SecretBox.openOrCreate(config)
        val sealed = box.encrypt("tmdb-klic")
        assertFalse("tmdb-klic" in sealed)
        assertNotEquals(sealed, box.encrypt("tmdb-klic"), "the nonce must differ")
        assertEquals("tmdb-klic", SecretBox.openOrCreate(config).decrypt(sealed), "the key survives a restart")
        assertEquals("rw-------", perms(config.resolve(SecretBox.KEY_FILE)))
    }

    @Test
    fun existingKeyIsNotOverwritten() {
        SecretBox.openOrCreate(config)
        val before = Files.readAllBytes(config.resolve(SecretBox.KEY_FILE))
        SecretBox.openOrCreate(config)
        assertContentEquals(before, Files.readAllBytes(config.resolve(SecretBox.KEY_FILE)))
    }

    @Test
    fun corruptKeyStopsServer() {
        Files.write(config.resolve(SecretBox.KEY_FILE), ByteArray(5))
        assertFailsWith<IllegalStateException> { SecretBox.openOrCreate(config) }
    }

    @Test
    fun identityIsStableAndSignatureVerified() {
        val a = ServerIdentity.openOrCreate(config)
        val b = ServerIdentity.openOrCreate(config)
        assertEquals(a.id, b.id)
        assertEquals(32, a.id.length)
        val sig = a.sign("výzva".toByteArray())
        assertTrue(ServerIdentity.verify(b.publicKey, "výzva".toByteArray(), sig))
        assertFalse(ServerIdentity.verify(b.publicKey, "jiná výzva".toByteArray(), sig))
        assertEquals("rw-------", perms(config.resolve(ServerIdentity.PRIVATE_FILE)))
    }

    @Test
    fun interruptedIdentityWriteIsHarmless() {
        // leftover of an interrupted attempt: a public key without the private one
        Files.write(config.resolve(ServerIdentity.PUBLIC_FILE), byteArrayOf(1, 2, 3))
        val identity = ServerIdentity.openOrCreate(config)
        assertEquals(identity.id, ServerIdentity.openOrCreate(config).id)
    }

    private fun perms(file: Path) = PosixFilePermissions.toString(Files.getPosixFilePermissions(file))
}

class NetworkConfigTest {
    private val lan = listOf(IpRange.parse("172.16.0.0/12")!!, IpRange.parse("::1")!!)

    @Test
    fun rozsahyIpV4AIpV6() {
        val r = IpRange.parse("192.168.0.0/24")!!
        assertTrue(r.contains("192.168.0.20"))
        assertFalse(r.contains("192.168.1.150"))
        assertTrue(IpRange.parse("2001:db8::/32")!!.contains("2001:db8::1"))
        assertFalse(IpRange.parse("2001:db8::/32")!!.contains("192.168.0.1"))
        assertEquals(null, IpRange.parse("media.example.cz"), "names are not resolved through DNS")
        assertEquals(null, IpRange.parse("10.0.0.0/33"))
        assertEquals(null, IpRange.parse("300.1.1.1"))
    }

    @Test
    fun forwardedForJenOdDuveryhodneProxy() {
        // direct connection from the internet: a spoofed header is ignored
        assertEquals("203.0.113.9", ClientAddress.resolve("203.0.113.9", "1.2.3.4", lan))
        // through Caddy in Docker: the real client
        assertEquals("198.51.100.7", ClientAddress.resolve("172.18.0.1", "198.51.100.7", lan))
        // the client spoofed the header and the proxy appended to it: the address seen by the proxy wins
        assertEquals("198.51.100.7", ClientAddress.resolve("172.18.0.1", "6.6.6.6, 198.51.100.7", lan))
        assertEquals("172.18.0.1", ClientAddress.resolve("172.18.0.1", null, lan))
    }
}

class PasswordHasherTest {
    private val hasher = PasswordHasher(memoryKib = 1024, iterations = 1)

    @Test
    fun passwordVerifiesAndRejects() {
        val hash = hasher.hash("Příliš žluťoučký kůň")
        assertTrue(hash.startsWith("\$argon2id\$v=19\$m=1024,t=1,p=1\$"), hash)
        assertTrue(hasher.verify("Příliš žluťoučký kůň", hash))
        assertFalse(hasher.verify("Prilis zlutoucky kun", hash))
        assertNotEquals(hash, hasher.hash("Příliš žluťoučký kůň"), "the salt must differ every time")
    }

    @Test
    fun parametersAreInFingerprint() {
        val old = PasswordHasher(memoryKib = 2048, iterations = 2).hash("heslo1234")
        assertTrue(hasher.verify("heslo1234", old), "changing the default parameters does not break old passwords")
    }

    @Test
    fun invalidFingerprintIsNotException() {
        assertFalse(hasher.verify("x", "nesmysl"))
        assertFalse(hasher.verify("x", "\$argon2i\$v=19\$m=1024,t=1,p=1\$AAAA\$BBBB"))
    }
}

class HostEnvironmentTest {
    @Test
    fun virtualNetworksAreSkipped() {
        listOf("docker0", "br-ca2c08def83a", "veth1a2b", "virbr0").forEach { assertTrue(HostEnvironment.isVirtual(it), it) }
        listOf("enp2s0", "eth0", "wlan0", "tailscale0").forEach { assertFalse(HostEnvironment.isVirtual(it), it) }
    }

    @Test
    fun homeNetworkIsFirst() {
        val sorted = listOf("2001:db8::1", "100.64.0.10", "203.0.113.4", "192.168.1.20").sortedBy(HostEnvironment::addressRank)
        assertEquals(listOf("192.168.1.20", "100.64.0.10", "203.0.113.4", "2001:db8::1"), sorted)
    }

    @Test
    fun accelerationDevices() {
        val dev = createTempDirectory("lumaframe-dev")
        try {
            Files.createDirectories(dev.resolve("dri"))
            Files.createFile(dev.resolve("dri/renderD128"))
            Files.createFile(dev.resolve("dri/card0"))
            val env = HostEnvironment.detect(dev)
            assertEquals(listOf(dev.resolve("dri/renderD128").toString()), env.renderNodes)
            assertFalse(env.nvidia)
            Files.createFile(dev.resolve("nvidiactl"))
            assertTrue(HostEnvironment.detect(dev).nvidia)
        } finally {
            dev.toFile().deleteRecursively() // only the test's own temporary folder
        }
    }
}

class HostEnvironmentContainerTest {
    @Test
    fun addressesAreNotOfferedInContainer() {
        val dir = createTempDirectory("lumaframe-host")
        val marker = Files.createFile(dir.resolve(".dockerenv"))
        val inside = HostEnvironment.detect(devRoot = dir, containerMarkers = listOf(marker))
        assertTrue(inside.inContainer)
        assertEquals(emptyList(), inside.networkAddresses, "the container address is not reachable from the home network")
        val outside = HostEnvironment.detect(devRoot = dir, containerMarkers = listOf(dir.resolve("nic")))
        assertEquals(false, outside.inContainer)
        dir.toFile().deleteRecursively() // only the test's own temporary folder
    }
}

class FolderBrowserTest {
    private val root: Path = createTempDirectory("lumaframe-folders").toRealPath()
    private val media: Path = Files.createDirectories(root.resolve("media"))
    private val disk: Path = Files.createDirectories(root.resolve("disk c"))
    private val config: Path = Files.createDirectories(root.resolve("config"))

    private fun mounts(vararg lines: String) = lines.joinToString("\n")

    private fun line(
        point: String,
        type: String,
    ) = "36 35 98:0 / ${point.replace(" ", "\\040")} rw,noatime master:1 - $type /dev/sda1 rw"

    private val browser =
        // The test's temporary folders live in the system /tmp (in CI); the other system rules apply unchanged.
        FolderBrowser(excluded = listOf(config), systemPrefixes = FolderBrowser.SYSTEM_PREFIXES - "/tmp") {
            mounts(
                line("/", "overlay"),
                line("/proc", "proc"),
                line("/etc/hosts", "ext4"),
                line("/boot/efi", "vfat"),
                line(media.toString(), "ext4"),
                line(disk.toString(), "ext4"),
                line(config.toString(), "ext4"),
                line("/var/lib/docker/rootfs/overlayfs/abc", "overlay"),
                line("/var/log/caddy", "ext4"),
            )
        }

    @AfterTest
    fun cleanUp() {
        root.toFile().deleteRecursively() // only the test's own temporary folder
    }

    @Test
    fun tmpIsSystemDefault() {
        assertTrue("/tmp" in FolderBrowser.SYSTEM_PREFIXES && "/var" in FolderBrowser.SYSTEM_PREFIXES)
    }

    @Test
    fun rootsAreOnlyMountedMediaFolders() {
        assertEquals(listOf(disk, media), browser.roots(), "system folders, overlay and /config hidden; space in name decoded")
    }

    @Test
    fun browsingInsideRoot() {
        Files.createDirectories(disk.resolve("filmy/Babička (1971)"))
        Files.createDirectories(disk.resolve("Šeriály"))
        Files.createDirectories(disk.resolve("deti"))
        Files.createDirectories(disk.resolve(".skryta"))
        Files.createFile(disk.resolve("soubor.txt"))
        val listing = browser.list(disk.toString())
        assertEquals(listOf("deti", "filmy", "Šeriály"), listing.folders.map { it.name }, "folders only, no hidden, locale order")
        assertEquals(null, listing.parent, "no going above the root")
        assertEquals(disk.toString(), browser.list(disk.resolve("filmy").toString()).parent)
    }

    @Test
    fun largeFolderIsLimitedAndSearchesWithoutDiacritics() {
        repeat(30) { Files.createDirectories(disk.resolve("Film %02d".format(it))) }
        Files.createDirectories(disk.resolve("Žluťoučký kůň (2001)"))
        val limited = browser.list(disk.toString(), limit = 10)
        assertEquals(31, limited.total, "the total count stays")
        assertEquals((0 until 10).map { "Film %02d".format(it) }, limited.folders.map { it.name }, "the first 10 in order")
        val found = browser.list(disk.toString(), query = "zlutoucky")
        assertEquals(listOf("Žluťoučký kůň (2001)"), found.folders.map { it.name })
        assertEquals(1, found.total)
        assertEquals(0, browser.list(disk.toString(), query = "nothing like that").total)
    }

    @Test
    fun outsideRootIsForbidden() {
        assertFailsWith<FolderNotAllowedException> { browser.list("/etc") }
        assertFailsWith<FolderNotAllowedException> { browser.list(config.toString()) }
        assertFailsWith<FolderNotAllowedException> { browser.list("$disk/../config") }
        Files.createSymbolicLink(disk.resolve("unik"), config)
        assertFailsWith<FolderNotAllowedException> { browser.list(disk.resolve("unik").toString()) }
    }
}

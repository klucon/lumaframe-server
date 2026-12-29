/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.external

import cz.klucon.lumaframe.server.extensions.CatalogEntry
import cz.klucon.lumaframe.server.extensions.ExtensionCatalogs
import cz.klucon.lumaframe.server.extensions.ExtensionChange
import cz.klucon.lumaframe.server.extensions.ExtensionContext
import cz.klucon.lumaframe.server.extensions.ExtensionHttp
import cz.klucon.lumaframe.server.extensions.ExtensionPoint
import cz.klucon.lumaframe.server.extensions.ExtensionRegistry
import cz.klucon.lumaframe.server.extensions.InvalidExtensionException
import cz.klucon.lumaframe.server.extensions.SettingSpec
import cz.klucon.lumaframe.server.extensions.SettingType
import cz.klucon.lumaframe.server.extensions.live.PublicAddress
import cz.klucon.lumaframe.server.extensions.settingValid
import cz.klucon.lumaframe.server.platform.SecretBox
import cz.klucon.lumaframe.server.storage.ExtensionSourceStore
import cz.klucon.lumaframe.server.storage.ExtensionStore
import cz.klucon.lumaframe.server.storage.SetupStore
import cz.klucon.lumaframe.server.storage.TestDatabase
import kotlinx.serialization.json.JsonObject
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InstalledAddonsTest {
    private val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()

    @Test
    fun authorizationIsBoundToVersionAndPackage() {
        val root = Files.createTempDirectory("lumaframe-addon-test")
        val keys = Files.createDirectory(root.resolve("keys"))
        val zip = archive()
        val signed = sign(keys, zip)
        val descriptor = assertNotNull(signed.verify(keys))
        val offer = CatalogEntry(descriptor.manifest, descriptor.url.toString(), descriptor.hash, signed)
        val socket = Files.createFile(root.resolve("runtime.sock"))
        val runtime = AddonRuntime(socket)
        val addons = InstalledAddons(root, keys, runtime) { zip }
        TestDatabase.fresh().use { db ->
            fun registry() = ExtensionRegistry(emptyList(), ExtensionStore(db.dataSource), SecretBox.openOrCreate(root), "test")
            val registry = registry()
            val wrongSignature = offer.copy(signed = signed.copy(signature = Base64.getEncoder().encodeToString(ByteArray(64))))
            assertEquals(
                "addon-signature",
                assertFailsWith<InvalidExtensionException> { addons.install(wrongSignature, "", registry) }.reason,
            )
            assertEquals("addon-consent", assertFailsWith<InvalidExtensionException> { addons.install(offer, "wrong", registry) }.reason)
            val tampered = InstalledAddons(root, keys, runtime) { zip + byteArrayOf(1) }
            assertEquals(
                "addon-integrity",
                assertFailsWith<InvalidExtensionException> { tampered.install(offer, descriptor.consent, registry) }.reason,
            )
            assertNull(registry.get("fixture"))
            assertEquals("fixture", addons.install(offer, descriptor.consent, registry))
            assertFalse(assertNotNull(registry.get("fixture")).enabled)
            val restarted = registry()
            addons.load(restarted)
            assertEquals("0.1.0", restarted.get("fixture")?.manifest?.version)
            assertFalse(Files.exists(root.resolve("outside.jar")))
            assertEquals(
                listOf("fixture.jar"),
                Files.list(root.resolve("packages/fixture/${descriptor.hash}")).use { files ->
                    files.map { it.fileName.toString() }.toList()
                },
            )
        }
    }

    @Test
    fun updateKeepsSettingsAndState() {
        val root = Files.createTempDirectory("lumaframe-addon-update")
        val keys = Files.createDirectory(root.resolve("keys"))
        val socket = Files.createFile(root.resolve("runtime.sock"))
        val curl = Files.writeString(root.resolve("curl"), "#!/bin/sh\ncat >/dev/null\nprintf '%s' '{\"result\":true}'\n")
        check(curl.toFile().setExecutable(true))
        val runtime = AddonRuntime(socket, curl.toString())
        TestDatabase.fresh().use { db ->
            val registry = ExtensionRegistry(emptyList(), ExtensionStore(db.dataSource), SecretBox.openOrCreate(root), "test")

            fun install(version: String) {
                val zip = archive(version)
                val signed = sign(keys, zip, version)
                val descriptor = assertNotNull(signed.verify(keys))
                val offer = CatalogEntry(descriptor.manifest, descriptor.url.toString(), descriptor.hash, signed)
                InstalledAddons(root, keys, runtime) { zip }.install(offer, descriptor.consent, registry)
            }
            install("0.1.0")
            registry.update("fixture", ExtensionChange(enabled = true, settings = mapOf("secret" to "test")))
            install("0.1.1")
            val updated = assertNotNull(registry.get("fixture"))
            assertEquals("0.1.1", updated.manifest.version)
            assertEquals(true, updated.enabled)
            assertEquals(setOf("secret"), updated.secretsSet)
        }
    }

    @Test
    fun addonDataSurvivesUpdateAndOptionallyUninstall() {
        val root = Files.createTempDirectory("lumaframe-addon-data")
        val keys = Files.createDirectory(root.resolve("keys"))
        val socket = Files.createFile(root.resolve("runtime.sock"))
        val curl = Files.writeString(root.resolve("curl"), "#!/bin/sh\ncat >/dev/null\nprintf '%s' '{\"result\":true}'\n")
        check(curl.toFile().setExecutable(true))
        val runtime = AddonRuntime(socket, curl.toString())
        val archiveFile = root.resolve("packages/fixture/data/archive.txt")
        TestDatabase.fresh().use { db ->
            val registry = ExtensionRegistry(emptyList(), ExtensionStore(db.dataSource), SecretBox.openOrCreate(root), "test")

            fun addons(version: String) = archive(version).let { zip -> zip to InstalledAddons(root, keys, runtime) { zip } }

            fun install(version: String) {
                val (zip, addons) = addons(version)
                val signed = sign(keys, zip, version)
                val descriptor = assertNotNull(signed.verify(keys))
                addons.install(
                    CatalogEntry(descriptor.manifest, descriptor.url.toString(), descriptor.hash, signed),
                    descriptor.consent,
                    registry,
                )
            }
            install("0.1.0")
            Files.createDirectories(archiveFile.parent)
            Files.writeString(archiveFile, "youtube abc")
            install("0.1.1")
            assertEquals("youtube abc", Files.readString(archiveFile), "an update does not change data")
            assertTrue(addons("0.1.1").second.uninstall("fixture", registry, keepData = true))
            assertNull(registry.get("fixture"))
            assertEquals("youtube abc", Files.readString(archiveFile), "kept data stays")
            install("0.1.1")
            assertEquals("youtube abc", Files.readString(archiveFile), "a new installation takes over the data")
            assertTrue(addons("0.1.1").second.uninstall("fixture", registry, keepData = false))
            assertFalse(Files.exists(root.resolve("packages/fixture")), "deleted including data")
        }
    }

    @Test
    fun updateExtendsUrlToUrls() {
        // M3U 0.2.0 changes the setting url → urls; the opposite change would break stored multi-line values
        val root = Files.createTempDirectory("lumaframe-addon-urls")
        val keys = Files.createDirectory(root.resolve("keys"))
        val socket = Files.createFile(root.resolve("runtime.sock"))
        val curl = Files.writeString(root.resolve("curl"), "#!/bin/sh\ncat >/dev/null\nprintf '%s' '{\"result\":true}'\n")
        check(curl.toFile().setExecutable(true))
        val runtime = AddonRuntime(socket, curl.toString())
        TestDatabase.fresh().use { db ->
            val registry = ExtensionRegistry(emptyList(), ExtensionStore(db.dataSource), SecretBox.openOrCreate(root), "test")

            fun install(
                version: String,
                type: String,
            ) {
                val zip = archive(version)
                val setting = """{"key":"playlist","type":"$type","env":"ADDON_PLAYLIST"}"""
                val signed = sign(keys, zip, version, api = 2, points = "\"live-tv\"", extra = setting)
                val descriptor = assertNotNull(signed.verify(keys))
                val offer = CatalogEntry(descriptor.manifest, descriptor.url.toString(), descriptor.hash, signed)
                InstalledAddons(root, keys, runtime) { zip }.install(offer, descriptor.consent, registry)
            }
            install("0.1.0", "url")
            install("0.2.0", "urls")
            assertEquals("0.2.0", registry.get("fixture")?.manifest?.version)
            assertEquals(
                "addon-installed",
                assertFailsWith<InvalidExtensionException> { install("0.3.0", "url") }.reason,
                "urls → url se neaktualizuje",
            )
        }
    }

    @Test
    fun packageLogoOnlyRaster() {
        val root = Files.createTempDirectory("lumaframe-addon-logo")
        val keys = Files.createDirectory(root.resolve("keys"))
        val png = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10, 0)
        TestDatabase.fresh().use { db ->
            val registry = ExtensionRegistry(emptyList(), ExtensionStore(db.dataSource), SecretBox.openOrCreate(root), "test")
            val runtime = AddonRuntime(Files.createFile(root.resolve("runtime.sock")))
            val fake = archive(logo = "<svg onload=alert(1)>".toByteArray())
            val fakeSigned = sign(keys, fake)
            val fakeDescriptor = assertNotNull(fakeSigned.verify(keys))
            assertEquals(
                "addon-package",
                assertFailsWith<InvalidExtensionException> {
                    InstalledAddons(root, keys, runtime) { fake }
                        .install(
                            CatalogEntry(fakeDescriptor.manifest, fakeDescriptor.url.toString(), fakeDescriptor.hash, fakeSigned),
                            fakeDescriptor.consent,
                            registry,
                        )
                }.reason,
                "the package rejects a forged logo (not PNG)",
            )
            val zip = archive(logo = png)
            val signed = sign(keys, zip)
            val descriptor = assertNotNull(signed.verify(keys))
            InstalledAddons(root, keys, runtime) { zip }
                .install(
                    CatalogEntry(descriptor.manifest, descriptor.url.toString(), descriptor.hash, signed),
                    descriptor.consent,
                    registry,
                )
            val logo = assertNotNull(registry.external("fixture")?.logo)
            assertTrue(Files.isRegularFile(logo), "the logo lies next to the installed version")
            val restarted = ExtensionRegistry(emptyList(), ExtensionStore(db.dataSource), SecretBox.openOrCreate(root), "test")
            InstalledAddons(root, keys, runtime) { zip }.load(restarted)
            assertEquals(logo, restarted.external("fixture")?.logo, "i po restartu")
        }
    }

    @Test
    fun urlsWithParametersAndMultipleLines() {
        // a URL with parameters (open-epg.com/app/download.php?file=czech.xml) and several URLs on separate lines
        assertEquals("www.open-epg.com:443", AddonEndpoint.of("https://www.open-epg.com/app/download.php?file=czech.xml"))
        assertEquals(
            listOf("a.example.net:443", "b.example.net:80"),
            AddonEndpoint.all("https://a.example.net/1.m3u\n\n  http://b.example.net/2.m3u  \n"),
        )
        assertNull(AddonEndpoint.all("https://a.example.net/1.m3u\nftp://b.example.net"), "an invalid line rejects the whole value")
        assertNull(AddonEndpoint.all(""), "empty value")
        assertNull(AddonEndpoint.all((1..11).joinToString("\n") { "https://h$it.example.net/" }), "at most 10 addresses")
    }

    @Test
    fun disabledSourceStaysStored() {
        val value = "https://a.example.net/1.m3u\n#off https://b.example.net/2.m3u\n#off /media/iptv/chybi.m3u"
        assertEquals("https://a.example.net/1.m3u", AddonEndpoint.active(value))
        assertNull(AddonEndpoint.active("#off https://b.example.net/2.m3u"), "all disabled")
        val spec = SettingSpec("playlist", SettingType.URLS)
        assertTrue(settingValid(spec, value), "a disabled file may be missing")
        assertFalse(settingValid(spec, "https://a.example.net/1.m3u\n#off nesmysl"), "even a disabled line must be an address")
        assertFalse(settingValid(spec, "#jiné https://a.example.net/1.m3u"))
    }

    @Test
    fun fileOnServerInsteadOfUrl() {
        // playlist / guide from a file on the server disk – without network permission, a copy for the sandbox
        assertEquals(listOf("a.example.net:443"), AddonEndpoint.all("https://a.example.net/1.m3u\n/media/iptv/seznam.m3u"))
        assertEquals(emptyList(), AddonEndpoint.all("/media/iptv/guide.xml.gz"))
        assertNull(AddonEndpoint.all("/media/../etc/passwd.m3u"), "cesta s ..")
        assertNull(AddonEndpoint.all("media/seznam.m3u"), "relative path")
        assertNull(AddonEndpoint.all("/etc/shadow"), "another extension")
        val root = Files.createTempDirectory("lumaframe-addon-files")
        val source = Files.writeString(root.resolve("seznam.m3u"), "#EXTM3U\n")
        assertTrue(AddonFiles.usable(source.toString()))
        assertFalse(AddonFiles.usable(root.resolve("chybi.m3u").toString()))
        val staged = AddonFiles.stage(root, "m3u", "https://a.example.net/1.m3u\n$source")
        val lines = staged.lines()
        assertEquals("https://a.example.net/1.m3u", lines[0])
        assertTrue(lines[1].matches(Regex("/files/[0-9a-f]{16}\\.m3u")), lines[1])
        val copy = AddonFiles.resolve(root, "m3u", lines[1])
        assertEquals("#EXTM3U\n", copy?.let(Files::readString))
        assertEquals(staged, AddonFiles.stage(root, "m3u", "https://a.example.net/1.m3u\n$source"), "same name as a copy")
        assertNull(AddonFiles.resolve(root, "m3u", "/files/../seznam.m3u"))
        assertEquals("https://a.example.net/1.m3u", AddonFiles.stage(root, "m3u", "https://a.example.net/1.m3u"))
    }

    @Test
    fun radioOnlyForLiveTv() {
        val root = Files.createTempDirectory("lumaframe-addon-radio")
        val keys = Files.createDirectory(root.resolve("keys"))
        val zip = archive()
        val live = """{"key":"server","type":"url","required":true,"env":"ADDON_SERVER"}"""
        val descriptor = assertNotNull(sign(keys, zip, api = 2, points = "\"live-tv\"", extra = live).verify(keys))
        // Internet radio (liveKind radio, big test 28. 12.): only live TV add-ons
        val radio = ""","liveKind":"radio""""
        assertEquals(false, descriptor.manifest.radio)
        assertEquals(true, sign(keys, zip, api = 2, points = "\"live-tv\"", extra = live, top = radio).verify(keys)?.manifest?.radio)
        assertNull(sign(keys, zip, api = 2, top = radio).verify(keys), "liveKind radio only with live-tv")
    }

    @Test
    fun protocol2LiveTvAndServerUrl() {
        val root = Files.createTempDirectory("lumaframe-addon-live")
        val keys = Files.createDirectory(root.resolve("keys"))
        val zip = archive()
        val live = """{"key":"server","type":"url","required":true,"env":"ADDON_SERVER"}"""
        val descriptor = assertNotNull(sign(keys, zip, api = 2, points = "\"live-tv\"", extra = live).verify(keys))
        assertEquals(setOf(ExtensionPoint.LIVE_TV), descriptor.manifest.points)
        assertEquals(listOf("server"), descriptor.endpointKeys)
        assertNull(sign(keys, zip, api = 1, extra = live).verify(keys), "the server URL only in protocol 2")
        assertNull(sign(keys, zip, api = 1, points = "\"live-tv\"").verify(keys), "live TV only in protocol 2")
        assertNull(sign(keys, zip, api = 4).verify(keys), "unknown protocol")
        // The publicStreams permission: only live TV in protocol 2
        assertEquals(false, descriptor.manifest.publicStreams)
        val public = ""","publicStreams":true"""
        assertEquals(
            true,
            sign(keys, zip, api = 2, points = "\"live-tv\"", extra = live, top = public).verify(keys)?.manifest?.publicStreams,
        )
        assertNull(sign(keys, zip, api = 2, top = public).verify(keys), "publicStreams only with live-tv")
        // Guide directly from the add-on (liveGuide): only live TV in protocol 2
        val guide = ""","liveGuide":true"""
        assertEquals(false, descriptor.liveGuide)
        assertEquals(true, sign(keys, zip, api = 2, points = "\"live-tv\"", extra = live, top = guide).verify(keys)?.liveGuide)
        assertNull(sign(keys, zip, api = 2, top = guide).verify(keys), "liveGuide only with live-tv")
        assertTrue(PublicAddress.isPublicUrl("http://1.1.1.1/live/index.m3u8"))
        listOf(
            "http://127.0.0.1/x.m3u8",
            "http://192.168.0.10:8096/x",
            "http://[::1]/x",
            "http://100.64.0.1/x",
            "ftp://1.1.1.1/x",
            "http://u:p@1.1.1.1/x",
        ).forEach { assertFalse(PublicAddress.isPublicUrl(it), it) }
        assertEquals("iptv.example.net:8080", AddonEndpoint.of("http://IPTV.example.net:8080"))
        assertEquals("iptv.example.net:80", AddonEndpoint.of("http://iptv.example.net/"))
        assertEquals("1.2.3.4:443", AddonEndpoint.of("https://1.2.3.4"))
        listOf("ftp://iptv.example.net", "http://user:pw@iptv.example.net", "http://iptv.example.net/#x", "iptv", "http://localhost:80")
            .forEach { assertNull(AddonEndpoint.of(it), it) }
        val offer =
            CatalogEntry(
                descriptor.manifest,
                descriptor.url.toString(),
                descriptor.hash,
                sign(keys, zip, api = 2, points = "\"live-tv\"", extra = live),
            )
        TestDatabase.fresh().use { db ->
            val registry = ExtensionRegistry(emptyList(), ExtensionStore(db.dataSource), SecretBox.openOrCreate(root), "test")
            val curl = Files.writeString(root.resolve("curl"), "#!/bin/sh\ncat >/dev/null\nprintf '%s' '{\"result\":true}'\n")
            check(curl.toFile().setExecutable(true))
            InstalledAddons(root, keys, AddonRuntime(Files.createFile(root.resolve("runtime.sock")), curl.toString())) { zip }
                .install(offer, descriptor.consent, registry)
            assertEquals(
                "setting-invalid",
                assertFailsWith<InvalidExtensionException> {
                    registry.update("fixture", ExtensionChange(settings = mapOf("server" to "http://user:pw@iptv.example.net")))
                }.reason,
            )
            registry.update("fixture", ExtensionChange(settings = mapOf("server" to "http://iptv.example.net:8080", "secret" to "x")))
            val addon = assertNotNull(registry.external("fixture"))
            assertEquals(setOf("categories", "channels", "stream", "guide-source", "guide"), addon.actions())
        }
    }

    @Test
    fun catalogUpdateAutomaticOnlyWithoutPermissionChange() {
        val root = Files.createTempDirectory("lumaframe-addon-updates")
        val keys = Files.createDirectory(root.resolve("keys"))
        val socket = Files.createFile(root.resolve("runtime.sock"))
        val packages = mutableMapOf<String, ByteArray>()
        var catalog = ""

        fun publish(
            version: String,
            domains: String = "\"example.org\"",
        ): CatalogEntry {
            val zip = archive(version)
            packages[version] = zip
            val signed = sign(keys, zip, version, domains = domains)
            val descriptor = assertNotNull(signed.verify(keys))
            catalog =
                """{"format":1,"name":"Test","extensions":[{"id":"fixture","name":"Fixture","version":"$version","domains":[$domains],
                "package":{"url":"https://example.org/fixture.zip","sha256":"${descriptor.hash}","keyId":"test",
                "descriptor":"${signed.body}","signature":"${signed.signature}"}}]}"""
            return CatalogEntry(descriptor.manifest, descriptor.url.toString(), descriptor.hash, signed)
        }
        val curl = Files.writeString(root.resolve("curl"), "#!/bin/sh\ncat >/dev/null\nprintf '%s' '{\"result\":true}'\n")
        check(curl.toFile().setExecutable(true))
        val addons = InstalledAddons(root, keys, AddonRuntime(socket, curl.toString())) { packages.values.last() }
        TestDatabase.fresh().use { db ->
            val registry = ExtensionRegistry(emptyList(), ExtensionStore(db.dataSource), SecretBox.openOrCreate(root), "test")
            val first = publish("0.1.0")
            addons.install(first, assertNotNull(first.signed?.verify(keys)).consent, registry)
            val catalogs = ExtensionCatalogs(ExtensionSourceStore(db.dataSource), "test") { catalog }
            catalogs.add("https://example.org/catalog.json")
            val settings = SetupStore(db.dataSource)
            val updates = AddonUpdates(catalogs, registry, addons, settings)
            assertTrue(updates.autoUpdate(), "automatic updates are enabled by default")
            assertEquals(emptyList(), updates.check().updates, "same version = nothing to update")

            publish("0.1.1")
            val auto = updates.check()
            assertEquals(listOf("fixture"), auto.updated, "same permissions = automatic")
            assertEquals("0.1.1", registry.get("fixture")?.manifest?.version)
            assertNotNull(auto.lastCheck)

            publish("0.2.0", domains = "\"example.org\",\"other.example\"")
            val waiting = updates.check()
            assertEquals(emptyList(), waiting.updated, "new domain = waits for the administrator")
            assertEquals(listOf("0.1.1→0.2.0:true"), waiting.updates.map { "${it.installed}→${it.available}:${it.needsConsent}" })
            assertEquals("0.1.1", registry.get("fixture")?.manifest?.version)

            updates.setAutoUpdate(false)
            publish("0.1.2")
            val off = updates.check()
            assertFalse(off.autoUpdate)
            assertEquals(emptyList(), off.updated, "disabled automatic updates only offer")
            assertEquals(listOf("0.1.2:false"), off.updates.map { "${it.available}:${it.needsConsent}" })
        }
    }

    @Test
    fun settingsPagesDefinedByAddon() {
        val root = Files.createTempDirectory("lumaframe-addon-pages")
        val keys = Files.createDirectory(root.resolve("keys"))
        val zip = archive()
        val pages =
            ""","pages":[{"id":"account","label":{"cs":"Účet"},"icon":"key"},""" +
                """{"id":"quality","label":{"cs":"Kvalita"},"widgets":["vod-categories"]}]"""
        val settings =
            """{"key":"secret","type":"secret","page":"account","env":"ADDON_SECRET"},""" +
                """{"key":"hd","type":"boolean","default":"true","page":"quality","env":"ADDON_HD"},""" +
                """{"key":"mode","type":"choice","default":"a","page":"quality","env":"ADDON_MODE",""" +
                """"options":[{"value":"a","label":{"cs":"A"}},{"value":"b","label":{"cs":"B"}}]}"""
        val descriptor = assertNotNull(sign(keys, zip, top = pages, only = settings).verify(keys))
        assertEquals(listOf("account", "quality"), descriptor.manifest.pages.map { it.id })
        assertEquals("general", descriptor.manifest.pages[1].icon)
        assertEquals(listOf("vod-categories"), descriptor.manifest.pages[1].widgets)
        assertEquals(
            listOf("a", "b"),
            descriptor.manifest.settings
                .first { it.key == "mode" }
                .choices,
        )
        assertEquals(
            "quality",
            descriptor.manifest.settings
                .first { it.key == "hd" }
                .page,
        )
        val noPage = settings.replace(""","page":"account"""", "")
        assertNull(sign(keys, zip, top = pages, only = noPage).verify(keys), "settings without a page")
        assertNull(
            sign(keys, zip, top = pages.replace("vod-categories", "live-stream"), only = settings).verify(keys),
            "a live TV block without live-tv",
        )
        assertNull(sign(keys, zip, only = settings).verify(keys), "settings page without a declaration")
        val badDefault = settings.replace(""""default":"a"""", """"default":"c"""")
        assertNull(sign(keys, zip, top = pages, only = badDefault).verify(keys), "default outside the options")
    }

    @Test
    fun protocol3DownloadsWithToolsAndFolders() {
        // download add-on – tools from the server, placeholder domains, resources and library folders for writing
        val root = Files.createTempDirectory("lumaframe-addon-downloads")
        val keys = Files.createDirectory(root.resolve("keys"))
        val zip = archive()
        val box = ""","tools":["ffmpeg","node"],"resources":{"memory":1024,"cpus":2}"""
        val domains = "\"youtube.com\",\"*.googlevideo.com\""
        val descriptor =
            assertNotNull(sign(keys, zip, api = 3, points = "\"downloads\"", top = box, domains = domains).verify(keys))
        assertEquals(setOf(ExtensionPoint.DOWNLOADS), descriptor.manifest.points)
        assertEquals(AddonSandbox(listOf("ffmpeg", "node"), 1024, 2), descriptor.sandbox)
        assertEquals(listOf("tool:ffmpeg", "tool:node", "folders", "resources", "wildcard-domains"), descriptor.permissions())
        assertNull(sign(keys, zip, api = 2, points = "\"downloads\"").verify(keys), "downloads only in protocol 3")
        assertNull(sign(keys, zip, api = 2, domains = "\"*.example.org\"").verify(keys), "wildcard domain only in protocol 3")
        assertNull(sign(keys, zip, api = 3, domains = "\"*.org\"").verify(keys), "top-level wildcard domain")
        assertNull(sign(keys, zip, api = 3, top = box).verify(keys), "tools only for downloads")
        val shell = ""","tools":["bash"]"""
        assertNull(sign(keys, zip, api = 3, points = "\"downloads\"", top = shell).verify(keys), "unknown tool")
        val huge = ""","resources":{"memory":99999}"""
        assertNull(sign(keys, zip, api = 3, points = "\"downloads\"", top = huge).verify(keys), "memory out of range")
        val plain = assertNotNull(sign(keys, zip, api = 3).verify(keys))
        assertEquals(emptyList(), plain.permissions(), "video on demand in protocol 3 without extra permissions")
        // The runner gets tools, folders and long connections; the video store does not.
        val seen = root.resolve("payload.json")
        val curl = Files.writeString(root.resolve("curl"), "#!/bin/sh\ncat >'$seen'\nprintf '%s' '{\"result\":true}'\n")
        check(curl.toFile().setExecutable(true))
        val runtime = AddonRuntime(Files.createFile(root.resolve("runtime.sock")), curl.toString())
        val context = ExtensionContext(emptyMap(), ExtensionHttp(emptyList(), "t"), {})
        runtime.folders = { id -> if (id == "fixture") listOf("/media/b", "/media/a", "/media/a") else emptyList() }
        ExternalExtension(
            descriptor,
            runtime,
        ).invoke(context, "download-status", JsonObject(emptyMap()))
        val payload = Files.readString(seen)
        assertTrue(payload.contains(""""tools":["ffmpeg","node"]""") && payload.contains(""""folders":["/media/a","/media/b"]"""), payload)
        assertTrue(payload.contains(""""resources":{"memory":1024,"cpus":2}""") && payload.contains(""""longConnections":true"""), payload)
        assertFailsWith<IllegalArgumentException> {
            ExternalExtension(
                plain,
                runtime,
            ).invoke(context, "download-start", JsonObject(emptyMap()))
        }
        ExternalExtension(plain, runtime).invoke(context, "test", JsonObject(emptyMap()))
        assertFalse(Files.readString(seen).contains("longConnections"), "default sandbox")
    }

    private fun sign(
        keys: Path,
        zip: ByteArray,
        version: String = "0.1.0",
        api: Int = 1,
        points: String = "\"video-on-demand\"",
        extra: String? = null,
        top: String = "",
        domains: String = "\"example.org\"",
        only: String? = null,
    ): SignedAddon {
        Files.write(keys.resolve("test.der"), pair.public.encoded)
        val settings = only ?: listOfNotNull("""{"key":"secret","type":"secret","env":"ADDON_SECRET"}""", extra).joinToString(",")
        val body =
            """
            {"apiVersion":$api,"id":"fixture","name":"Fixture","version":"$version","author":"Autor","license":"MIT",
             "url":"https://example.org/fixture.zip","sha256":"${sha256(zip)}","points":[$points],
             "domains":[$domains],"runtime":{"mainClass":"org.example.Main","envPrefix":"ADDON",
             "tokenEnv":"ADDON_TOKEN","portEnv":"ADDON_PORT","bindEnv":"ADDON_BIND"},
             "settings":[$settings]$top}
            """.trimIndent().toByteArray()
        val signature = Signature.getInstance("Ed25519")
        signature.initSign(pair.private)
        signature.update(body)
        val encoder = Base64.getEncoder()
        return SignedAddon(encoder.encodeToString(body), encoder.encodeToString(signature.sign()), "test")
    }

    private fun archive(
        version: String = "0.1.0",
        logo: ByteArray? = null,
    ): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            (
                mapOf(
                    "manifest.json" to """{"id":"fixture","version":"$version"}""".toByteArray(),
                    "lib/fixture.jar" to "PKxx".toByteArray(),
                    "lib/../../outside.jar" to "ignored".toByteArray(),
                ) + listOfNotNull(logo?.let { "logo.png" to it })
            ).forEach { (name, content) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(content)
                zip.closeEntry()
            }
        }
        return bytes.toByteArray()
    }
}

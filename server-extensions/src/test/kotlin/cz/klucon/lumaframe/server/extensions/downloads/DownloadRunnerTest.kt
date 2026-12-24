/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.downloads

import cz.klucon.lumaframe.server.domain.Library
import cz.klucon.lumaframe.server.domain.LibraryType
import cz.klucon.lumaframe.server.extensions.CatalogEntry
import cz.klucon.lumaframe.server.extensions.ExtensionChange
import cz.klucon.lumaframe.server.extensions.ExtensionRegistry
import cz.klucon.lumaframe.server.extensions.InvalidExtensionException
import cz.klucon.lumaframe.server.extensions.external.AddonRuntime
import cz.klucon.lumaframe.server.extensions.external.InstalledAddons
import cz.klucon.lumaframe.server.extensions.external.SignedAddon
import cz.klucon.lumaframe.server.platform.SecretBox
import cz.klucon.lumaframe.server.storage.AddonItemStore
import cz.klucon.lumaframe.server.storage.ExtensionStore
import cz.klucon.lumaframe.server.storage.TestDatabase
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.util.Base64
import java.util.HexFormat
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DownloadRunnerTest {
    private val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()

    private class Fixture(
        val root: Path,
        val library: Path,
        val calls: Path,
        val items: DownloadItems,
        val store: AddonItemStore,
        val runner: DownloadRunner,
        val scanned: MutableList<String>,
    )

    /** An add-on replaced by a script: start returns true, state = done and item 1 downloaded 2 files. */
    private fun fixture(db: cz.klucon.lumaframe.server.storage.Database): Fixture {
        val root = Files.createTempDirectory("lumaframe-downloads").toRealPath()
        val library = Files.createDirectories(root.resolve("youtube/kanal"))
        val calls = root.resolve("calls.log")
        val status = """{"result":{"running":false,"done":1,"total":1,"items":[{"id":"1","state":"ok","downloaded":2}]}}"""
        val script =
            "#!/bin/sh\nbody=$(cat)\nprintf '%s\\n' \"\$body\" >>'$calls'\n" +
                "case \"\$body\" in *download-status*) printf '%s' '$status';;\n*) printf '%s' '{\"result\":true}';; esac\n"
        val curl = Files.writeString(root.resolve("curl"), script)
        check(curl.toFile().setExecutable(true))
        val keys = Files.createDirectory(root.resolve("keys"))
        val zip = archive()
        val signed = sign(keys, zip)
        val runtime = AddonRuntime(Files.createFile(root.resolve("runtime.sock")), curl.toString())
        val registry = ExtensionRegistry(emptyList(), ExtensionStore(db.dataSource), SecretBox.openOrCreate(root), "test")
        val descriptor = assertNotNull(signed.verify(keys))
        val entry = CatalogEntry(descriptor.manifest, descriptor.url.toString(), descriptor.hash, signed)
        InstalledAddons(root, keys, runtime) { zip }.install(entry, descriptor.consent, registry)
        registry.update("fixture", ExtensionChange(enabled = true))
        val store = AddonItemStore(db.dataSource)
        val libraries = listOf(Library(1, "YouTube", LibraryType.VIDEOS, listOf(root.resolve("youtube").toString())))
        val items = DownloadItems(registry, store) { libraries }
        val scanned = mutableListOf<String>()
        val runner = DownloadRunner(registry, items, store, { scanned += it }, sleep = {})
        runtime.folders = runner::folders
        return Fixture(root, library, calls, items, store, runner, scanned)
    }

    @Test
    fun itemChecksFolderAndTakesDefaults() =
        TestDatabase.fresh().use { db ->
            val f = fixture(db)
            val outside = Files.createDirectory(f.root.resolve("jinde")).toString()
            val bad =
                assertFailsWith<InvalidExtensionException> { f.items.create("fixture", true, mapOf("name" to "A", "folder" to outside)) }
            assertEquals("folder-outside", bad.reason)
            val missing =
                assertFailsWith<InvalidExtensionException> {
                    f.items.create(
                        "fixture",
                        true,
                        mapOf(
                            "folder" to f.library.toString(),
                        ),
                    )
                }
            assertEquals("setting-required", missing.reason)
            val item = assertNotNull(f.items.create("fixture", true, mapOf("name" to "Kanál", "folder" to f.library.toString())))
            assertEquals("1080", item.values["quality"], "a new item takes the default values")
            assertEquals(listOf(f.library.toString()), f.items.folders("fixture"))
            f.items.update(item.id, false, null)
            assertEquals(emptyList(), f.items.folders("fixture"), "a disabled item does not get a folder")
            assertTrue(f.items.delete(item.id))
        }

    @Test
    fun taskDownloadsByScheduleAndScansFolder() =
        TestDatabase.fresh().use { db ->
            val f = fixture(db)
            val item = assertNotNull(f.items.create("fixture", true, mapOf("name" to "Kanál", "folder" to f.library.toString())))
            assertEquals(DownloadSummary(1, 2, 0), f.runner.run { _, _ -> })
            assertEquals(listOf(f.library.toString()), f.scanned, "a folder with new files goes to the scan")
            val done = assertNotNull(f.store.get(item.id))
            assertEquals(true to 2, done.lastOk to done.lastCount)
            val start = Files.readAllLines(f.calls).first { it.contains("download-start") }
            assertTrue(start.contains("\"folders\":[\"${f.library}\"]") && start.contains("\"quality\":\"1080\""), start)
            assertEquals(DownloadSummary(0, 0, 0), f.runner.run { _, _ -> }, "the interval has not elapsed yet")
            var triggered = false
            f.items.trigger = { triggered = true }
            assertTrue(f.items.runNow(item.id) && triggered)
            assertEquals(1, f.runner.run { _, _ -> }.items, "download now = regardless of the interval")
        }

    private fun sign(
        keys: Path,
        zip: ByteArray,
    ): SignedAddon {
        Files.write(keys.resolve("test.der"), pair.public.encoded)
        val setting = { key: String, type: String, extra: String -> """{"key":"$key","type":"$type","label":{"cs":"$key"}$extra}""" }
        val items =
            listOf(
                setting("name", "text", ""","required":"true""""),
                setting("folder", "folder", ""","required":"true""""),
                setting("interval", "number", ""","default":"24""""),
                setting("quality", "choice", ""","default":"1080","options":[{"value":"720"},{"value":"1080"}]"""),
            ).joinToString(",")
        val body =
            """
            {"apiVersion":3,"id":"fixture","name":"Fixture","version":"0.1.0","author":"Autor","license":"MIT",
             "url":"https://example.org/fixture.zip","sha256":"${sha256(zip)}","points":["downloads"],
             "domains":["example.org","*.example.net"],"tools":["ffmpeg"],"runtime":{"mainClass":"org.example.Main",
             "envPrefix":"ADDON","tokenEnv":"ADDON_TOKEN","portEnv":"ADDON_PORT","bindEnv":"ADDON_BIND"},"settings":[],
             "items":{"label":{"cs":"Kanály"},"title":"name","interval":"interval","settings":[$items]}}
            """.trimIndent().toByteArray()
        val signature = Signature.getInstance("Ed25519")
        signature.initSign(pair.private)
        signature.update(body)
        val encoder = Base64.getEncoder()
        return SignedAddon(encoder.encodeToString(body), encoder.encodeToString(signature.sign()), "test")
    }

    private fun sha256(bytes: ByteArray) = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun archive(): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            mapOf("manifest.json" to """{"id":"fixture","version":"0.1.0"}""", "lib/fixture.jar" to "PKxx").forEach { (name, content) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(content.toByteArray())
                zip.closeEntry()
            }
        }
        return bytes.toByteArray()
    }
}

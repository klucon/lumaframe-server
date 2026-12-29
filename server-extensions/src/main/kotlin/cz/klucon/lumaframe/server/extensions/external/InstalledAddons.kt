/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.external

import cz.klucon.lumaframe.server.extensions.CatalogEntry
import cz.klucon.lumaframe.server.extensions.ExtensionRegistry
import cz.klucon.lumaframe.server.extensions.InvalidExtensionException
import cz.klucon.lumaframe.server.extensions.SettingType
import cz.klucon.lumaframe.server.storage.EventText
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.Comparator
import java.util.zip.ZipInputStream

private const val MAX_PACKAGE = 16 * 1024 * 1024
private const val MAX_LIBRARIES = 32
private const val MAX_MANIFEST = 32 * 1024
private const val MAX_LOGO = 256 * 1024
private const val DESCRIPTOR = "descriptor.json"

/** The add-on data folder next to the version files; mounted by the runner, updates do not change it. */
private const val DATA = "data"
private const val WEBP_HEADER = 12
private val PNG = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte())

/** The provider logo in the package root. */
private val LOGO_FILES = listOf("logo.png", "logo.webp")

/**
 * The logo of an installed add-on in the version folder [directory]; during installation the file is still being moved from [staging],
 * so the path points to the target folder.
 */
private fun logoOf(
    directory: Path,
    staging: () -> Path = { directory },
): Path? = LOGO_FILES.firstOrNull { Files.isRegularFile(staging().resolve(it), LinkOption.NOFOLLOW_LINKS) }?.let { directory.resolve(it) }

/**
 * Version [candidate] is newer than [installed] (numeric parts, the same count). With equal numbers a final version
 * is newer than a pre-release with the same number (`1.0.0` > `1.0.0-beta.1`).
 */
fun newerVersion(
    candidate: String,
    installed: String,
): Boolean {
    val first = candidate.substringBefore('-').split('.').mapNotNull(String::toIntOrNull)
    val second = installed.substringBefore('-').split('.').mapNotNull(String::toIntOrNull)
    val differs = first.zip(second).firstOrNull { (a, b) -> a != b }
    return first.size == second.size &&
        (differs?.let { (a, b) -> a > b } ?: ('-' !in candidate && '-' in installed))
}

private val LIBRARY = Regex("^[A-Za-z0-9][A-Za-z0-9_.+-]{0,159}\\.jar$")

class InstalledAddons(
    private val root: Path,
    private val keys: Path,
    val runtime: AddonRuntime,
    /** Writing to the server events: installation, update and uninstallation. */
    private val events: (EventText) -> Unit = {},
    private val fetch: (URI) -> ByteArray = ::download,
) {
    private val packages = root.resolve("packages")

    fun offer(entry: CatalogEntry): AddonDescriptor? = entry.signed?.verify(keys)?.takeIf { it.matches(entry) }

    fun canUpdate(
        entry: AddonDescriptor,
        installed: ExternalExtension,
    ): Boolean = newer(entry.manifest.version, installed.manifest.version) && sameSettings(entry, installed)

    /**
     * Stored settings stay valid: existing keys with the same type and requiredness. Only the extension `url` → `urls`
     * is allowed (one address is valid for several addresses too), not the other way round. A new version may add optional
     * settings – they have a default value or stay empty; a new required setting would disable the add-on after the update.
     */
    private fun sameSettings(
        entry: AddonDescriptor,
        installed: ExternalExtension,
    ): Boolean {
        val old = installed.manifest.settings.associateBy { it.key }
        val new = entry.manifest.settings.associateBy { it.key }
        return new.keys.containsAll(old.keys) &&
            new.all { (key, s) ->
                val before = old[key] ?: return@all !s.required
                s.required == before.required && (s.type == before.type || (before.type == SettingType.URL && s.type == SettingType.URLS))
            }
    }

    /**
     * The new version does not change permissions: the same domains, points, public streams, ads and server addresses from the settings –
     * only such an update may run without a new confirmation by the administrator.
     */
    fun samePermissions(
        entry: AddonDescriptor,
        installed: ExternalExtension,
    ): Boolean {
        val old = installed.descriptor
        return entry.manifest.domains.toSet() == old.manifest.domains.toSet() &&
            entry.manifest.points == old.manifest.points &&
            entry.manifest.publicStreams == old.manifest.publicStreams &&
            entry.manifest.radio == old.manifest.radio &&
            entry.vastAds == old.vastAds &&
            entry.endpointKeys.toSet() == old.endpointKeys.toSet() &&
            entry.sandbox == old.sandbox
    }

    fun available(): Boolean = runtime.available()

    fun load(registry: ExtensionRegistry) {
        if (!Files.isDirectory(packages)) return
        Files.list(packages).use { paths ->
            paths.filter { Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) }.forEach { path ->
                runCatching {
                    readInstalled(
                        path,
                    )?.let { registry.register(ExternalExtension(it, runtime, logoOf(path.resolve(it.hash)))) }
                }
            }
        }
    }

    @Synchronized
    fun install(
        entry: CatalogEntry,
        consent: String,
        registry: ExtensionRegistry,
    ): String {
        val descriptor = offer(entry) ?: invalid("addon-signature", "The add-on signature is not trusted")
        val id = descriptor.manifest.id
        if (descriptor.consent != consent) invalid("addon-consent", "Confirm the displayed permissions of this add-on version")
        if (!available()) invalid("addon-runtime", "The isolated add-on runner is not available")
        val target = packages.resolve(id)
        val previous = registry.external(id)
        val known = registry.get(id) != null
        val leftover = Files.exists(target.resolve(DESCRIPTOR))
        if (previous == null && (known || leftover)) invalid("addon-installed", "The add-on is already installed")
        if (previous != null &&
            !canUpdate(descriptor, previous)
        ) {
            invalid("addon-installed", "This add-on version cannot be used for an update")
        }
        val archive = runCatching { fetch(descriptor.url) }.getOrElse { invalid("addon-download", "Add-on package download failed") }
        if (archive.size > MAX_PACKAGE || sha256(archive) != descriptor.hash) {
            invalid("addon-integrity", "The package does not match the verified signature")
        }
        registerPackage(target, descriptor, requireNotNull(entry.signed), archive, registry, previous)
        val version = descriptor.manifest.version
        events(
            if (previous == null) {
                EventText.of("addon.installed", "Installed add-on {id} {version}", "id" to id, "version" to version)
            } else {
                EventText.of("addon.updated", "Add-on {id} updated to {version}", "id" to id, "version" to version)
            },
        )
        return id
    }

    /** Uninstallation; with [keepData] the data folder `packages/<id>/data` stays for a later installation. */
    @Synchronized
    fun uninstall(
        id: String,
        registry: ExtensionRegistry,
        keepData: Boolean = true,
    ): Boolean {
        if (registry.external(id) == null) return false
        val target = packages.resolve(id)
        if (Files.exists(target)) {
            val trash = Files.createTempDirectory(root, ".removed-")
            Files.move(target, trash.resolve("package"), ATOMIC_MOVE)
            var removed = false
            try {
                registry.unregister(id)
                removed = true
            } finally {
                if (!removed) {
                    Files.move(trash.resolve("package"), target, ATOMIC_MOVE)
                } else if (keepData) {
                    keepDataOf(trash.resolve("package"), target)
                }
                clean(trash)
            }
        } else {
            registry.unregister(id)
        }
        events(
            if (keepData) {
                EventText.of("addon.uninstalled", "Uninstalled add-on {id}", "id" to id)
            } else {
                EventText.of("addon.uninstalled-data", "Uninstalled add-on {id} (including data)", "id" to id)
            },
        )
        return true
    }

    private fun registerPackage(
        target: Path,
        descriptor: AddonDescriptor,
        signed: SignedAddon,
        archive: ByteArray,
        registry: ExtensionRegistry,
        previous: ExternalExtension?,
    ) {
        Files.createDirectories(packages)
        val staging = Files.createTempDirectory(root, ".install-")
        try {
            val libraries = Files.createDirectories(staging.resolve(descriptor.hash))
            extract(archive, libraries, descriptor)
            Files.writeString(staging.resolve(DESCRIPTOR), signed.json().toString())
            val updated =
                ExternalExtension(descriptor, runtime, logoOf(target.resolve(descriptor.hash)) { staging.resolve(descriptor.hash) })
            if (previous == null) {
                adoptData(target, staging)
                Files.move(staging, target, ATOMIC_MOVE)
                registry.register(updated)
            } else {
                registry.replaceExternal(previous, updated) { replacePackage(staging, target, descriptor.hash) }
            }
        } catch (_: IOException) {
            invalid("addon-package", "The package installation cannot be completed")
        } finally {
            clean(staging)
        }
    }

    /** Puts kept data from an uninstalled package back in place (only the `data` folder, without links). */
    private fun keepDataOf(
        removed: Path,
        target: Path,
    ) {
        val data = removed.resolve(DATA)
        if (!Files.isDirectory(data, LinkOption.NOFOLLOW_LINKS)) return
        Files.createDirectories(target)
        Files.move(data, target.resolve(DATA), ATOMIC_MOVE)
    }

    /** A new installation takes over data kept after an earlier uninstallation; otherwise the leftover folder blocks the move. */
    private fun adoptData(
        target: Path,
        staging: Path,
    ) {
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) return
        val data = target.resolve(DATA)
        if (Files.isDirectory(data, LinkOption.NOFOLLOW_LINKS)) Files.move(data, staging.resolve(DATA), ATOMIC_MOVE)
        clean(target)
    }

    private fun replacePackage(
        staging: Path,
        target: Path,
        hash: String,
    ) {
        val oldHash = readInstalled(target)?.hash
        val newLibraries = target.resolve(hash)
        if (Files.exists(newLibraries)) invalid("addon-package", "Files of the new version already exist")
        Files.move(staging.resolve(hash), newLibraries, ATOMIC_MOVE)
        var switched = false
        try {
            Files.move(
                staging.resolve(DESCRIPTOR),
                target.resolve(DESCRIPTOR),
                ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
            )
            switched = true
        } finally {
            if (!switched) clean(newLibraries)
        }
        if (oldHash != null && oldHash != hash) runCatching { clean(target.resolve(oldHash)) }
    }

    private fun readInstalled(path: Path): AddonDescriptor? {
        val envelope = Json.parseToJsonElement(Files.readString(path.resolve(DESCRIPTOR))) as? JsonObject
        return envelope?.let(SignedAddon::from)?.verify(keys)?.takeIf {
            it.manifest.id == path.fileName.toString() && Files.isDirectory(path.resolve(it.hash), LinkOption.NOFOLLOW_LINKS)
        }
    }

    private fun extract(
        archive: ByteArray,
        directory: Path,
        descriptor: AddonDescriptor,
    ) {
        val extraction = Extraction(directory, descriptor)
        ZipInputStream(ByteArrayInputStream(archive)).use { zip ->
            while (true) {
                val file = zip.nextEntry ?: break
                extraction.read(file.name, zip)
            }
        }
        extraction.validate()
    }

    private class Extraction(
        private val directory: Path,
        private val descriptor: AddonDescriptor,
    ) {
        private var total = 0
        private var libraries = 0
        private var manifest: JsonObject? = null
        private val prefix = "lumaframe-addon-${descriptor.manifest.id}-${descriptor.manifest.version}/"

        fun read(
            file: String,
            zip: ZipInputStream,
        ) {
            val path = file.removePrefix(prefix)
            val name = path.removePrefix("lib/")
            val limit =
                if (path == "manifest.json") {
                    MAX_MANIFEST
                } else if (path in LOGO_FILES) {
                    MAX_LOGO
                } else {
                    MAX_PACKAGE
                }
            val data = zip.readNBytes(minOf(limit, MAX_PACKAGE - total) + 1)
            total += data.size
            if (data.size > limit || total > MAX_PACKAGE) invalid("addon-package", "The package is too large when unpacked")
            when {
                path == "manifest.json" -> manifest = parseManifest(data)
                path.startsWith("lib/") && LIBRARY.matches(name) -> writeLibrary(name, data)
                path in LOGO_FILES -> writeLogo(path, data)
            }
        }

        private fun parseManifest(data: ByteArray): JsonObject {
            if (manifest != null) invalid("addon-package", "Duplicate add-on manifest")
            return runCatching { Json.parseToJsonElement(data.toString(Charsets.UTF_8)) as JsonObject }
                .getOrElse { invalid("addon-package", "Invalid add-on manifest") }
        }

        /** The provider logo: only a PNG/WebP raster by the file header, at most [MAX_LOGO]. */
        private fun writeLogo(
            name: String,
            data: ByteArray,
        ) {
            val png = data.size > PNG.size && PNG.indices.all { data[it] == PNG[it] }
            val webp = data.size > WEBP_HEADER && String(data, 0, 4) == "RIFF" && String(data, 8, 4) == "WEBP"
            val valid = if (name.endsWith(".png")) png else webp
            if (!valid) invalid("addon-package", "Invalid add-on logo")
            Files.write(directory.resolve(name), data, java.nio.file.StandardOpenOption.CREATE_NEW)
        }

        private fun writeLibrary(
            name: String,
            data: ByteArray,
        ) {
            if (++libraries > MAX_LIBRARIES) invalid("addon-package", "The package contains too many libraries")
            if (data.size < 4 || data[0] != 'P'.code.toByte() || data[1] != 'K'.code.toByte()) {
                invalid("addon-package", "Invalid add-on library")
            }
            Files.write(directory.resolve(name), data, java.nio.file.StandardOpenOption.CREATE_NEW)
        }

        fun validate() {
            if (libraries == 0 ||
                manifest?.text("id") != descriptor.manifest.id ||
                manifest?.text("version") != descriptor.manifest.version
            ) {
                invalid("addon-package", "The package does not contain the expected add-on")
            }
        }
    }

    private companion object {
        fun newer(
            candidate: String,
            installed: String,
        ): Boolean = newerVersion(candidate, installed)

        fun invalid(
            reason: String,
            message: String,
        ): Nothing = throw InvalidExtensionException(message, reason)

        fun clean(path: Path) {
            if (Files.exists(path)) Files.walk(path).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }

        fun download(uri: URI): ByteArray {
            val worker =
                ProcessBuilder(
                    "/usr/bin/curl",
                    "--silent",
                    "--fail",
                    "--max-time",
                    "25",
                    "--max-filesize",
                    MAX_PACKAGE.toString(),
                    "--proto",
                    "=https",
                    "--url",
                    uri.toString(),
                ).redirectError(ProcessBuilder.Redirect.DISCARD).start()
            try {
                val bytes = worker.inputStream.use { it.readNBytes(MAX_PACKAGE + 1) }
                if (worker.waitFor() != 0 || bytes.size > MAX_PACKAGE) throw IOException("The add-on download failed")
                return bytes
            } finally {
                worker.destroyForcibly()
            }
        }
    }
}

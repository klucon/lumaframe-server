/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.external

import cz.klucon.lumaframe.server.extensions.CatalogEntry
import cz.klucon.lumaframe.server.extensions.ExtensionManifest
import cz.klucon.lumaframe.server.extensions.ExtensionPoint
import cz.klucon.lumaframe.server.extensions.ItemsSpec
import cz.klucon.lumaframe.server.extensions.PageWidgets
import cz.klucon.lumaframe.server.extensions.SettingOption
import cz.klucon.lumaframe.server.extensions.SettingSection
import cz.klucon.lumaframe.server.extensions.SettingSpec
import cz.klucon.lumaframe.server.extensions.SettingType
import cz.klucon.lumaframe.server.extensions.SettingsPage
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.HexFormat

internal fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

private fun JsonObject.strings(key: String): List<String> =
    (this[key] as? JsonArray).orEmpty().map { (it as? JsonPrimitive)?.contentOrNull ?: error("Invalid manifest") }

internal fun sha256(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

/** The catalog provides the exact signed bytes of the manifest. Everything the administrator approves comes from them. */
data class SignedAddon(
    val body: String,
    val signature: String,
    val keyId: String,
) {
    fun verify(keys: Path): AddonDescriptor? = runCatching { verified(keys) }.getOrNull()

    private fun verified(keys: Path): AddonDescriptor {
        require(ID.matches(keyId) && body.length <= MAX_DESCRIPTOR && signature.length <= MAX_SIGNATURE)
        val bytes = Base64.getDecoder().decode(body)
        val publicKey = KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(trustedKey(keys)))
        val verifier = Signature.getInstance("Ed25519")
        verifier.initVerify(publicKey)
        verifier.update(bytes)
        require(verifier.verify(Base64.getDecoder().decode(signature)))
        val root = Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)) as JsonObject
        return AddonDescriptor.read(root, sha256(bytes))
    }

    private fun trustedKey(keys: Path): ByteArray =
        if (keyId == "lumaframe-2026") {
            checkNotNull(javaClass.getResourceAsStream("/addon-keys/lumaframe-2026.der")).use { it.readAllBytes() }
        } else {
            Files.readAllBytes(keys.resolve("$keyId.der"))
        }

    internal fun json() =
        JsonObject(
            mapOf(
                "descriptor" to JsonPrimitive(body),
                "signature" to JsonPrimitive(signature),
                "keyId" to JsonPrimitive(keyId),
            ),
        )

    internal companion object {
        fun from(root: JsonObject): SignedAddon? {
            val body = root.text("descriptor")
            val signature = root.text("signature")
            val keyId = root.text("keyId")
            return if (body == null || signature == null || keyId == null) null else SignedAddon(body, signature, keyId)
        }
    }
}

private const val MAX_DESCRIPTOR = 64_000
private const val MAX_SIGNATURE = 100
private const val HTTPS_PORT = 443
private const val MAX_DOMAINS = 16
private const val MAX_DOMAIN_LENGTH = 253
private const val MAX_SETTINGS = 40
private const val MAX_PAGES = 8
private const val MAX_OPTIONS = 24
private const val MAX_TEXT = 2_000
private const val MAX_ENDPOINTS = 2
private val API_VERSIONS = setOf(1, 2, 3)
private const val DOWNLOADS_API = 3
private val TOOLS = setOf("ffmpeg", "ffprobe", "node")
private val MEMORY_RANGE = 128..8192
private val CPU_RANGE = 1..16
private const val WILDCARD = "*."
private const val MAX_ITEM_SETTINGS = 30
private val ITEM_TYPES = setOf(SettingType.TEXT, SettingType.NUMBER, SettingType.BOOLEAN, SettingType.CHOICE, SettingType.FOLDER)

/** Settings with a provider address: the server lets the add-on reach them (also several addresses on separate lines). */
private val ENDPOINT_TYPES = setOf(SettingType.URL, SettingType.URLS)
private val CONNECTION_TYPES = setOf(SettingType.SECRET, SettingType.TEXT, SettingType.URL, SettingType.URLS)
private val ADDON_POINTS = setOf(ExtensionPoint.VIDEO_ON_DEMAND, ExtensionPoint.LIVE_TV, ExtensionPoint.DOWNLOADS)

private val ID = Regex("^[a-z0-9][a-z0-9-]{1,40}$")
private val VERSION = Regex("^[0-9]{1,5}\\.[0-9]{1,5}\\.[0-9]{1,5}(?:-[a-zA-Z0-9.]{1,24})?$")
private val SHA = Regex("^[a-f0-9]{64}$")
private val DOMAIN = Regex("^[a-z0-9](?:[a-z0-9-]*[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]*[a-z0-9])?)+$")
private val MAIN_CLASS = Regex("^[A-Za-z_][A-Za-z0-9_]*(?:\\.[A-Za-z_][A-Za-z0-9_]*)+$")
private val ENV_NAME = Regex("^[A-Z][A-Z0-9_]{2,60}$")
private val ICON = Regex("^[a-z]{2,20}$")
private val OPTION = Regex("^[A-Za-z0-9._-]{1,40}$")

class AddonDescriptor internal constructor(
    val manifest: ExtensionManifest,
    val url: URI,
    val hash: String,
    val consent: String,
    val mainClass: String,
    val tokenEnv: String,
    val portEnv: String,
    val bindEnv: String,
    val settingsEnv: Map<String, String>,
    val vastAds: Boolean,
    /** Keys of `url` settings – server addresses the add-on may reach. */
    val endpointKeys: List<String> = emptyList(),
    /** The add-on can list episodes newest first (`order: newest` for episodes); otherwise the server sorts. */
    val episodeOrder: Boolean = false,
    /** The live TV add-on provides the guide itself with the `guide` action (JSON per channel), not with an XMLTV file. */
    val liveGuide: Boolean = false,
    /** The live TV add-on can return DASH on request (`accept` in the `stream` action); others are not sent `accept`. */
    val liveDash: Boolean = false,
    /** Download permissions: tools from the server and sandbox resources. */
    val sandbox: AddonSandbox = AddonSandbox(),
) {
    /** Permissions the administrator confirms in addition to domains (codes for the admin). */
    fun permissions(): List<String> =
        buildList {
            sandbox.tools.forEach { add("tool:$it") }
            if (ExtensionPoint.DOWNLOADS in manifest.points) add("folders")
            if (sandbox.memory != null || sandbox.cpus != null) add("resources")
            if (manifest.domains.any { it.startsWith(WILDCARD) }) add("wildcard-domains")
        }

    fun matches(entry: CatalogEntry): Boolean =
        manifest.id == entry.manifest.id &&
            manifest.version == entry.manifest.version &&
            url.toString() == entry.packageUrl &&
            hash == entry.sha256

    internal companion object {
        fun read(
            root: JsonObject,
            consent: String,
        ): AddonDescriptor {
            // Protocol 1 = video store; protocol 2 adds live TV and a server address in the settings.
            val api = root.text("apiVersion")?.toIntOrNull()
            require(api in API_VERSIONS)
            val points = points(root, api)
            val (pages, settings) = pagesAndSettings(root, points)
            val endpoints = settings.filter { it.first.type in ENDPOINT_TYPES }.map { it.first.key }
            require(endpoints.size <= MAX_ENDPOINTS && (api != 1 || endpoints.isEmpty()))
            val publicStreams = root["publicStreams"] == JsonPrimitive(true)
            require(!publicStreams || (api != 1 && ExtensionPoint.LIVE_TV in points))
            val liveGuide = root["liveGuide"] == JsonPrimitive(true)
            val radio = root["liveKind"] == JsonPrimitive("radio")
            require(!radio || ExtensionPoint.LIVE_TV in points)
            require(!liveGuide || (api != 1 && ExtensionPoint.LIVE_TV in points))
            val manifest =
                manifest(
                    root,
                    settings.map { it.first },
                    points,
                    api == DOWNLOADS_API,
                ).copy(publicStreams = publicStreams, radio = radio, pages = pages, items = items(root, points))
            val sandbox = AddonSandbox.read(root, ExtensionPoint.DOWNLOADS in points)
            require(settings.none { it.first.type == SettingType.FOLDER })
            val url = URI(root.required("url"))
            require(
                url.scheme == "https" &&
                    url.host != null &&
                    url.userInfo == null &&
                    url.fragment == null &&
                    url.port in setOf(-1, HTTPS_PORT),
            )
            val runtime = root["runtime"] as JsonObject
            val main = runtime.required("mainClass", MAIN_CLASS)
            val token = runtime.required("tokenEnv", ENV_NAME)
            val port = runtime.required("portEnv", ENV_NAME)
            val bind = runtime.required("bindEnv", ENV_NAME)
            val env = (settings.map { it.second } + listOf(token, port, bind))
            require(env.distinct().size == env.size && env.all { it.startsWith(runtime.required("envPrefix", ENV_NAME) + "_") })
            return AddonDescriptor(
                manifest,
                url,
                root.required("sha256", SHA),
                consent,
                main,
                token,
                port,
                bind,
                settings.associate {
                    it.first.key to
                        it.second
                },
                root["vastAds"] == JsonPrimitive(true),
                endpoints,
                root["episodeOrder"] == JsonPrimitive(true),
                liveGuide,
                root["liveDash"] == JsonPrimitive(true) && ExtensionPoint.LIVE_TV in points,
                sandbox,
            )
        }

        /** Add-on points: protocol 1 = video store only, downloads from protocol 3. */
        private fun points(
            root: JsonObject,
            api: Int?,
        ): Set<ExtensionPoint> {
            val points = root.strings("points").map { code -> ADDON_POINTS.first { it.code == code } }.toSet()
            require(points.isNotEmpty() && (api != 1 || points == setOf(ExtensionPoint.VIDEO_ON_DEMAND)))
            require(ExtensionPoint.DOWNLOADS !in points || api == DOWNLOADS_API)
            return points
        }

        private fun manifest(
            root: JsonObject,
            settings: List<SettingSpec>,
            points: Set<ExtensionPoint>,
            wildcards: Boolean,
        ): ExtensionManifest {
            val domains = root.strings("domains")
            // Protocol 3: `*.example.com` = any subdomain (video servers have changing names).
            val plain = domains.map { if (wildcards && it.startsWith(WILDCARD)) it.removePrefix(WILDCARD) else it }
            require(
                domains.size <= MAX_DOMAINS &&
                    plain.all { it.length <= MAX_DOMAIN_LENGTH && DOMAIN.matches(it) && it.any(Char::isLetter) },
            )
            require(settings.size <= MAX_SETTINGS && settings.map { it.key }.distinct().size == settings.size)
            return ExtensionManifest(
                id = root.required("id", ID),
                name = root.required("name"),
                version = root.required("version", VERSION),
                author = root.required("author"),
                homepage = root.text("homepage")?.takeIf { it.startsWith("https://") },
                description = descriptions(root, "description"),
                points = points,
                libraryTypes = emptySet(),
                domains = domains,
                settings = settings,
                license = root.required("license"),
                icon = if (ExtensionPoint.LIVE_TV in points) "tv" else "film",
            )
        }

        /** Pages and settings; with declared pages every setting belongs to one of them. */
        private fun pagesAndSettings(
            root: JsonObject,
            points: Set<ExtensionPoint>,
        ): Pair<List<SettingsPage>, List<Pair<SettingSpec, String>>> {
            val pages = (root["pages"] as? JsonArray).orEmpty().map { page(it as JsonObject, points) }
            require(pages.size <= MAX_PAGES && pages.map { it.id }.distinct().size == pages.size)
            val settings = (root["settings"] as? JsonArray).orEmpty().map { setting(it as JsonObject) }
            val ids = pages.map { it.id }.toSet()
            require(settings.all { (spec, _) -> if (ids.isEmpty()) spec.page == null else spec.page in ids })
            return pages to settings
        }

        private fun page(
            root: JsonObject,
            points: Set<ExtensionPoint>,
        ): SettingsPage {
            val widgets = root.strings("widgets")
            require(widgets.distinct().size == widgets.size && widgets.all { it in PageWidgets.allowed(points) })
            return SettingsPage(
                root.required("id", ID),
                descriptions(root, "label").also { require(it.isNotEmpty()) },
                root.text("icon")?.takeIf { ICON.matches(it) } ?: "general",
                descriptions(root, "help"),
                widgets,
            )
        }

        /** Items: download add-on only; item settings without environment variables. */
        private fun items(
            manifest: JsonObject,
            points: Set<ExtensionPoint>,
        ): ItemsSpec? {
            val root = manifest["items"] as? JsonObject ?: return null.also { require(manifest["items"] == null) }
            val specs = (root["settings"] as? JsonArray).orEmpty().map { spec(it as JsonObject) }
            val keys = specs.map { it.key }
            val title = root.required("title", ID)
            val interval = root.text("interval")
            require(ExtensionPoint.DOWNLOADS in points && specs.size in 1..MAX_ITEM_SETTINGS && keys.distinct().size == keys.size)
            require(specs.all { it.type in ITEM_TYPES } && specs.any { it.key == title && it.type == SettingType.TEXT })
            require(interval == null || specs.any { it.key == interval && it.type == SettingType.NUMBER })
            val groups = (root["groups"] as? JsonArray).orEmpty().map { page(it as JsonObject, emptySet()) }
            val ids = groups.map { it.id }
            require(groups.size <= MAX_PAGES && ids.distinct().size == ids.size)
            require(specs.all { if (ids.isEmpty()) it.page == null else it.page in ids })
            return ItemsSpec(descriptions(root, "label").also { require(it.isNotEmpty()) }, title, interval, specs, groups)
        }

        private fun setting(root: JsonObject): Pair<SettingSpec, String> = spec(root) to root.required("env", ENV_NAME)

        private fun spec(root: JsonObject): SettingSpec {
            val type = SettingType.entries.firstOrNull { it.code == root.required("type") } ?: error("Unknown setting type")
            val options =
                (root["options"] as? JsonArray).orEmpty().map {
                    val o = it as JsonObject
                    SettingOption(o.required("value", OPTION), descriptions(o, "label"), descriptions(o, "help"))
                }
            require(options.size <= MAX_OPTIONS && (type == SettingType.CHOICE) == options.isNotEmpty())
            val default = root.text("default")?.takeIf { it.length <= MAX_TEXT }
            require(type != SettingType.SECRET || default == null)
            require(type != SettingType.CHOICE || default == null || options.any { it.value == default })
            require(type != SettingType.BOOLEAN || default == null || default == "true" || default == "false")
            require(type != SettingType.NUMBER || default == null || default.toLongOrNull() != null)
            return SettingSpec(
                root.required("key", ID),
                type,
                root.text("required") == "true",
                default = default,
                options = options,
                section = if (type in CONNECTION_TYPES) SettingSection.CONNECTION else SettingSection.FEATURES,
                label = descriptions(root, "label"),
                help = descriptions(root, "help"),
                page = root.text("page")?.also { require(ID.matches(it)) },
            )
        }

        private fun descriptions(
            root: JsonObject,
            key: String,
        ): Map<String, String> =
            (root[key] as? JsonObject)
                .orEmpty()
                .mapNotNull { (lang, value) ->
                    (value as? JsonPrimitive)?.contentOrNull?.takeIf { it.length <= MAX_TEXT }?.let { lang to it }
                }.toMap()

        private fun JsonObject.required(
            key: String,
            regex: Regex? = null,
        ): String = requireNotNull(text(key)?.takeIf { it.isNotBlank() && it.length <= MAX_TEXT && (regex == null || regex.matches(it)) })
    }
}

/**
 * Add-on sandbox beyond the default: tools from the server (read-only) and higher memory and CPU limits.
 * The ceiling is set by the runner on the host. Without the fields in the manifest the default sandbox applies.
 */
data class AddonSandbox(
    val tools: List<String> = emptyList(),
    val memory: Int? = null,
    val cpus: Int? = null,
) {
    internal companion object {
        fun read(
            root: JsonObject,
            downloads: Boolean,
        ): AddonSandbox {
            val tools = root.strings("tools")
            val resources = root["resources"] as? JsonObject
            val memory = resources?.text("memory")?.toIntOrNull()
            val cpus = resources?.text("cpus")?.toIntOrNull()
            require(tools.distinct().size == tools.size && tools.all { it in TOOLS })
            require(memory == null || memory in MEMORY_RANGE)
            require(cpus == null || cpus in CPU_RANGE)
            // Only a download add-on gets tools and resources; the video store and live TV stay in the default sandbox.
            require(downloads || (tools.isEmpty() && resources == null))
            return AddonSandbox(tools, memory, cpus)
        }
    }
}

/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.external

import cz.klucon.lumaframe.server.extensions.Extension
import cz.klucon.lumaframe.server.extensions.ExtensionContext
import cz.klucon.lumaframe.server.extensions.ExtensionPoint
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

private const val MAX_REPLY = 2 * 1024 * 1024
private const val CALL_SECONDS = 28L

class AddonProviderFailure(
    val code: String,
    /** Error text from the add-on for the add-on log (shortened by the runner); null = the add-on did not send any. */
    val detail: String? = null,
) : IOException("Add-on: $code")

private val PROVIDER_ERRORS =
    setOf(
        "result-expired",
        "stream-unavailable",
        "stream-limit",
        "not-found",
        "provider-auth",
        "provider-error",
        "catalog-unsupported",
        "provider-playback",
        "provider-profile",
        "provider-account",
        "provider-system",
    )

private fun runtimeFailure(message: String): Nothing = throw IOException(message)

private const val MAX_DETAIL = 300

class AddonRuntime(
    private val socket: Path,
    private val curl: String = "/usr/bin/curl",
) {
    fun available(): Boolean = Files.exists(socket) && Files.isExecutable(Path.of(curl))

    /**
     * Library folders for writing by the ID of a download add-on. They must be the same at every call – a different set
     * means a different configuration for the runner and an add-on restart (it would interrupt running downloads).
     */
    @Volatile
    var folders: (String) -> List<String> = { emptyList() }

    /** The add-ons folder shared with the runner (files from settings). */
    val directory: Path get() = socket.toAbsolutePath().parent

    internal fun request(
        path: String,
        payload: JsonObject,
    ): JsonElement {
        if (!available()) runtimeFailure("The isolated add-on runner is not available")
        val command =
            listOf(
                curl,
                "--silent",
                "--fail",
                "--max-time",
                CALL_SECONDS.toString(),
                "--max-filesize",
                MAX_REPLY.toString(),
                "--noproxy",
                "*",
                "--unix-socket",
                socket.toString(),
                "--header",
                "Content-Type: application/json",
                "--data-binary",
                "@-",
                "http://localhost$path",
            )
        val worker = ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        try {
            worker.outputStream.use { it.write(payload.toString().toByteArray()) }
            val reply = worker.inputStream.use { it.readNBytes(MAX_REPLY + 1) }
            if (!worker.waitFor(CALL_SECONDS, TimeUnit.SECONDS) || worker.exitValue() != 0 || reply.size > MAX_REPLY) {
                runtimeFailure("The isolated add-on runner did not respond")
            }
            val envelope =
                Json.parseToJsonElement(reply.toString(Charsets.UTF_8)) as? JsonObject
                    ?: runtimeFailure("Invalid response from the add-on runner")
            envelope.text("errorCode")?.takeIf { it in PROVIDER_ERRORS }?.let {
                throw AddonProviderFailure(it, envelope.text("errorMessage")?.take(MAX_DETAIL))
            }
            return envelope["result"] ?: runtimeFailure("The isolated add-on did not complete the request")
        } finally {
            worker.destroyForcibly()
        }
    }
}

class ExternalExtension internal constructor(
    internal val descriptor: AddonDescriptor,
    private val runtime: AddonRuntime,
    /** The provider logo from the package; null = the add-on ships no logo. */
    val logo: java.nio.file.Path? = null,
) : Extension {
    override val manifest get() = descriptor.manifest
    val vastAds get() = descriptor.vastAds
    val episodeOrder get() = descriptor.episodeOrder
    val liveGuide get() = descriptor.liveGuide
    val liveDash get() = descriptor.liveDash

    /** Confirmed permissions in addition to domains: tools, writing to folders, resources, placeholder domains. */
    val permissions get() = descriptor.permissions()

    override fun test(context: ExtensionContext): String? {
        invoke(context, "test", JsonObject(emptyMap()))
        return null
    }

    fun invoke(
        context: ExtensionContext,
        action: String,
        body: JsonObject,
    ): JsonElement {
        require(action == "test" || action in actions())
        // a file on the server instead of an address – the add-on gets the path to its copy in the sandbox.
        val settings =
            descriptor.settingsEnv
                .mapNotNull { (key, env) ->
                    context.setting(key)?.let { v ->
                        env to JsonPrimitive(if (key in descriptor.endpointKeys) AddonFiles.stage(runtime.directory, manifest.id, v) else v)
                    }
                }.toMap()
        val payload =
            mapOf(
                "id" to JsonPrimitive(manifest.id),
                "hash" to JsonPrimitive(descriptor.hash),
                "mainClass" to JsonPrimitive(descriptor.mainClass),
                "domains" to JsonArray(manifest.domains.map(::JsonPrimitive)),
                "endpoints" to JsonArray(endpoints(context).map(::JsonPrimitive)),
                "tokenEnv" to JsonPrimitive(descriptor.tokenEnv),
                "bindEnv" to JsonPrimitive(descriptor.bindEnv),
                "portEnv" to JsonPrimitive(descriptor.portEnv),
                "settings" to JsonObject(settings),
                "action" to JsonPrimitive(action),
                "body" to body,
            ) + sandbox(runtime.folders(manifest.id))
        return runtime.request("/v1/invoke", JsonObject(payload))
    }

    /** Actions by the add-on's extension points. */
    fun actions(): Set<String> =
        buildSet {
            if (ExtensionPoint.VIDEO_ON_DEMAND in manifest.points) addAll(VOD_ACTIONS)
            if (ExtensionPoint.LIVE_TV in manifest.points) addAll(LIVE_ACTIONS)
            if (ExtensionPoint.DOWNLOADS in manifest.points) addAll(DOWNLOAD_ACTIONS)
        }

    /** Run fields for downloads; other add-ons do not get them and run in the default sandbox. */
    private fun sandbox(folders: List<String>): Map<String, JsonElement> {
        if (ExtensionPoint.DOWNLOADS !in manifest.points) return emptyMap()
        val box = descriptor.sandbox
        val resources =
            listOfNotNull(box.memory?.let { "memory" to JsonPrimitive(it) }, box.cpus?.let { "cpus" to JsonPrimitive(it) }).toMap()
        return mapOf(
            "tools" to JsonArray(box.tools.map(::JsonPrimitive)),
            "folders" to JsonArray(folders.distinct().sorted().map(::JsonPrimitive)),
            "resources" to JsonObject(resources),
            "longConnections" to JsonPrimitive(true),
        )
    }

    /** Confirmed server addresses (`host:port`) from the settings; the server may fetch streams only from them. */
    fun endpoints(context: ExtensionContext): List<String> =
        descriptor.endpointKeys.flatMap { key -> context.setting(key)?.let { AddonEndpoint.all(it) }.orEmpty() }.distinct()

    /** The add-on file by its sandbox path (a guide from a file). */
    fun file(ref: String): Path? = AddonFiles.resolve(runtime.directory, manifest.id, ref)

    fun stop() {
        if (runtime.available()) runtime.request("/v1/stop", JsonObject(mapOf("id" to JsonPrimitive(manifest.id))))
    }
}

private val VOD_ACTIONS = setOf("browse", "search", "detail", "episodes", "playback", "vod-categories")
private val LIVE_ACTIONS = setOf("categories", "channels", "stream", "guide-source", "guide")
private val DOWNLOAD_ACTIONS = setOf("download-start", "download-status", "download-stop")

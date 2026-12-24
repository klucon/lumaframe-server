/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions

import cz.klucon.lumaframe.server.domain.Library
import cz.klucon.lumaframe.server.domain.MetadataLocale
import cz.klucon.lumaframe.server.extensions.external.AddonEndpoint
import cz.klucon.lumaframe.server.extensions.external.AddonProviderFailure
import cz.klucon.lumaframe.server.extensions.external.ExternalExtension
import cz.klucon.lumaframe.server.platform.SecretBox
import cz.klucon.lumaframe.server.storage.EventText
import cz.klucon.lumaframe.server.storage.ExtensionEvent
import cz.klucon.lumaframe.server.storage.ExtensionImageStats
import cz.klucon.lumaframe.server.storage.ExtensionStore
import cz.klucon.lumaframe.server.storage.StoredExtension
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap

/** An add-on with its state for the admin (secrets only as "set"). */
data class ExtensionView(
    val manifest: ExtensionManifest,
    val enabled: Boolean,
    val position: Int,
    /** Setting values except secrets (with default values filled in). */
    val settings: Map<String, String>,
    /** Keys of the secrets that are stored. */
    val secretsSet: Set<String>,
    val libraryIds: List<Long>?,
    val lastError: ExtensionEvent?,
    val images: ExtensionImageStats? = null,
    /** Errors in the last 24 hours. */
    val recentErrors: Int = 0,
)

/** An add-on state change from the admin; null = unchanged. */
data class ExtensionChange(
    val enabled: Boolean? = null,
    val position: Int? = null,
    /** A null value for a key deletes the setting (for a secret it removes it). */
    val settings: Map<String, String?>? = null,
    /** An empty list is not allowed; null in [allLibraries] = unchanged. */
    val libraryIds: List<Long>? = null,
    val allLibraries: Boolean? = null,
)

/** An invalid add-on change (unknown setting, a required one missing, an invalid value). */
class InvalidExtensionException(
    message: String,
    /** setting-unknown | setting-required | setting-invalid | libraries-empty */
    val reason: String,
    val params: Map<String, String> = emptyMap(),
) : IllegalArgumentException(message)

/**
 * Registry of built-in add-ons: state from [store], secrets encrypted by [secrets]. An add-on without a stored state
 * is disabled. Add-ons are called through [call], which logs an error into the add-on log and does not let it through.
 */
@Suppress("TooManyFunctions") // Common admin interface of built-in and separate add-ons.
class ExtensionRegistry(
    builtIns: List<Extension>,
    private val store: ExtensionStore,
    private val secrets: SecretBox,
    private val userAgent: String,
    /** Metadata language and country for a library (null = the server's). */
    private val locale: (Library?) -> Pair<String, String> = { MetadataLocale.DEFAULT_LANGUAGE to MetadataLocale.DEFAULT_COUNTRY },
) {
    private val log = LoggerFactory.getLogger(ExtensionRegistry::class.java)
    private val extensions = ConcurrentHashMap(builtIns.associateBy { it.manifest.id })

    /** Called after an add-on is enabled or its settings change (for example to wake up image downloads). */
    @Volatile var onChanged: (String) -> Unit = {}

    init {
        require(extensions.size == builtIns.size) { "Duplicate add-on ID" }
        extensions.keys.forEach { require(ID.matches(it)) { "Invalid add-on ID '$it'" } }
        builtIns.forEach(::inheritState)
    }

    /**
     * A feature moved from another add-on: without a stored state it takes over the enabled state of the original add-on, so an
     * update does not change behaviour; it is stored right away, so enabling the original add-on later changes nothing.
     */
    private fun inheritState(ext: Extension) {
        val from = ext.manifest.inheritsStateFrom ?: return
        val id = ext.manifest.id
        if (store.get(id) != null) return
        val enabled = store.get(from)?.enabled == true
        store.save(StoredExtension(id, enabled, DEFAULT_POSITION, emptyMap(), emptyMap(), null, null))
        if (enabled) {
            store.event(
                id,
                "info",
                EventText.of(
                    "addon.inherited",
                    "Enabled as an add-on (the feature used to be part of {from})",
                    "from" to from,
                ),
            )
        }
    }

    /** Enabled enrichment add-ons of the base add-on [base]. */
    fun enrichers(base: String): List<Pair<EnrichmentProvider, ExtensionContext>> =
        active(EnrichmentProvider::class.java, null).filter { (ext, _) -> base in ext.manifest.extends }

    fun register(extension: ExternalExtension) {
        require(extensions.putIfAbsent(extension.manifest.id, extension) == null) { "Duplicate add-on" }
    }

    @Synchronized
    fun replaceExternal(
        previous: ExternalExtension,
        updated: ExternalExtension,
        publish: () -> Unit,
    ) {
        val id = previous.manifest.id
        require(id == updated.manifest.id && extensions[id] === previous)
        previous.stop()
        publish()
        extensions[id] = updated
    }

    fun external(id: String): ExternalExtension? = extensions[id] as? ExternalExtension

    @Synchronized
    fun unregister(id: String) {
        val ext = external(id) ?: return
        ext.stop()
        store.delete(id)
        extensions.remove(id, ext)
    }

    fun closeExternal() = extensions.values.filterIsInstance<ExternalExtension>().forEach { runCatching { it.stop() } }

    // A lock per add-on: a slow call of one (up to tens of seconds) does not block the others.
    private val invokeLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()

    fun invokeExternal(
        id: String,
        action: String,
        body: kotlinx.serialization.json.JsonObject,
    ): kotlinx.serialization.json.JsonElement? = synchronized(invokeLocks.computeIfAbsent(id) { Any() }) { invokeLocked(id, action, body) }

    private fun invokeLocked(
        id: String,
        action: String,
        body: kotlinx.serialization.json.JsonObject,
    ): kotlinx.serialization.json.JsonElement? {
        val ext = external(id) ?: return null
        val state = store.get(id)?.takeIf { it.enabled }
        return state?.let {
            runCatching { ext.invoke(context(ext, state), action, body) }.getOrElse { error ->
                val code = (error as? AddonProviderFailure)?.code ?: "addon-transport"
                // An add-on does not have to offer a category choice – the admin finds out by asking; a title not found is not a failure.
                if (code !in NOT_LOGGED && action != "vod-categories") {
                    // Text from the add-on (for example "Oneplay returned HTTP 500 (user.profile.select)") says more than the code.
                    val detail = (error as? AddonProviderFailure)?.detail
                    val error = if (detail == null) code else "$detail [$code]"
                    store.event(
                        id,
                        "error",
                        EventText.of(
                            "addon.call.${area(action)}",
                            AREA_TEMPLATES.getValue(area(action)),
                            "action" to action,
                            "error" to error,
                        ),
                    )
                }
                throw AddonProviderFailure(code, (error as? AddonProviderFailure)?.detail)
            }
        }
    }

    /** The add-on file by its sandbox path (`/files/…`), or null. */
    fun externalFile(
        id: String,
        ref: String,
    ): java.nio.file.Path? = external(id)?.file(ref)

    /** Selected video store categories of a separate add-on; empty = nothing selected. */
    fun vodCategories(id: String): List<String> =
        store
            .get(id)
            ?.settings
            ?.get(VOD_CATEGORIES)
            ?.split(',')
            ?.filter { it.isNotEmpty() }
            .orEmpty()

    fun setVodCategories(
        id: String,
        ids: List<String>,
    ) {
        val old = store.get(id) ?: return
        store.save(old.copy(settings = old.settings + (VOD_CATEGORIES to ids.distinct().joinToString(","))))
        store.event(
            id,
            "info",
            EventText.of(
                "addon.vod-categories",
                "Video on demand: {count} categories selected",
                "count" to ids.distinct().size,
            ),
        )
    }

    /** A server option for the add-on (`server.*`); null = default. The add-on does not set it. */
    fun serverOption(
        id: String,
        key: String,
    ): String? = store.get(id)?.settings?.get(key)

    /** Stores the server options (null = default); the add-on is not restarted because of them. */
    @Synchronized
    fun setServerOptions(
        id: String,
        options: Map<String, String?>,
    ): ExtensionView? {
        if (extensions[id] == null) return null
        val old = store.get(id) ?: StoredExtension(id, false, DEFAULT_POSITION, emptyMap(), emptyMap(), null, null)
        val settings = old.settings.toMutableMap()
        options.forEach { (key, value) -> if (value == null) settings.remove(key) else settings[key] = value }
        store.save(old.copy(settings = settings))
        val values = options.entries.joinToString { "${it.key}=${it.value ?: "default"}" }
        store.event(id, "info", EventText.of("addon.server-settings", "Server settings: {settings}", "settings" to values))
        return get(id)
    }

    /** Confirmed server addresses (`host:port`) of an enabled separate add-on; otherwise empty. */
    fun externalEndpoints(id: String): List<String> {
        val ext = external(id)
        val state = store.get(id)?.takeIf { it.enabled }
        return if (ext == null || state == null) emptyList() else ext.endpoints(context(ext, state))
    }

    fun list(): List<ExtensionView> {
        val states = store.all()
        val errors = store.lastErrors()
        val stats = store.imageStats()
        val recent =
            store.errorsSince(
                java.time.Instant
                    .now()
                    .minus(java.time.Duration.ofHours(RECENT_HOURS)),
            )
        return extensions.values
            .map {
                val id = it.manifest.id
                view(it, states[id], errors[id]).copy(images = stats[id], recentErrors = recent[id] ?: 0)
            }.sortedWith(compareBy({ it.position }, { it.manifest.name.lowercase() }))
    }

    fun get(id: String): ExtensionView? =
        extensions[id]?.let {
            val recent =
                store.errorsSince(
                    java.time.Instant
                        .now()
                        .minus(java.time.Duration.ofHours(RECENT_HOURS)),
                )[id] ?: 0
            view(it, store.get(id), store.lastErrors()[id]).copy(images = store.imageStats()[id], recentErrors = recent)
        }

    fun events(
        id: String,
        limit: Int,
    ) = store.events(id, limit)

    /** Deletes the log of one add-on – the other add-ons stay unchanged. */
    fun clearEvents(id: String) = store.clearEvents(id)

    /** An entry in the add-on log (for example an automatic update); [error] = an error. */
    fun note(
        id: String,
        text: EventText,
        error: Boolean = false,
    ) = store.event(id, if (error) "error" else "info", text)

    /** Stores a change; enabling requires the required settings to be filled in. */
    @Synchronized
    fun update(
        id: String,
        change: ExtensionChange,
    ): ExtensionView? {
        val ext = extensions[id] ?: return null
        val old = store.get(id) ?: StoredExtension(id, false, DEFAULT_POSITION, emptyMap(), emptyMap(), null, null)
        val specs = ext.manifest.settings.associateBy { it.key }
        val (settings, sealed) = applySettings(specs, old, change.settings.orEmpty())
        val libraries = libraries(old.libraryIds, change)
        val enabled = change.enabled ?: old.enabled
        if (enabled) requireComplete(ext.manifest, settings, sealed)
        if (ext is ExternalExtension && (enabled != old.enabled || change.settings != null)) ext.stop()
        store.save(
            old.copy(
                enabled = enabled,
                position = change.position ?: old.position,
                settings = settings,
                sealedSecrets = sealed,
                libraryIds = libraries,
            ),
        )
        if (change.enabled != null && change.enabled != old.enabled) store.event(id, "info", if (enabled) ENABLED else DISABLED)
        if (enabled) runCatching { onChanged(id) }
        return get(id)
    }

    /** Enabled add-ons with the extension point [T] for the library, in priority order. */
    fun <T : Extension> active(
        type: Class<T>,
        library: Library?,
    ): List<Pair<T, ExtensionContext>> {
        val states = store.all()
        return extensions.values
            .filter { type.isInstance(it) }
            .mapNotNull { ext -> states[ext.manifest.id]?.takeIf { it.enabled && serves(ext, it, library) }?.let { ext to it } }
            .sortedBy { it.second.position }
            .map { (ext, state) -> type.cast(ext) to context(ext, state, library) }
    }

    /** Tests the add-on's connection and settings; the result is written to the log. */
    @Synchronized
    fun test(id: String): String? {
        val ext = extensions[id] ?: return "unknown"
        val state = store.get(id) ?: StoredExtension(id, false, DEFAULT_POSITION, emptyMap(), emptyMap(), null, null)
        val problem =
            runCatching {
                try {
                    ext.test(context(ext, state))
                } finally {
                    if (!state.enabled && ext is ExternalExtension) ext.stop()
                }
            }.getOrElse { it.message ?: it.javaClass.simpleName }
        val text =
            problem?.let { EventText.of("addon.test-failed", "Test: {error}", "error" to it) } ?: EventText.of("addon.test-ok", "Test: OK")
        store.event(id, if (problem == null) "info" else "error", text)
        return problem
    }

    /** Calls the add-on; an exception is logged into the add-on log and null is returned (neither scan nor playback fail). */
    fun <R> call(
        ext: Extension,
        what: EventText,
        block: () -> R,
    ): R? =
        runCatching(block).getOrElse { e ->
            log.warn("Add-on {}: {} failed: {}", ext.manifest.id, what.message, e.toString())
            store.event(ext.manifest.id, "error", what.failed(e.message ?: e.javaClass.simpleName))
            null
        }

    private fun context(
        ext: Extension,
        state: StoredExtension,
        library: Library? = null,
    ): ExtensionContext {
        val values =
            defaults(ext.manifest) + activeSettings(ext.manifest, state.settings) +
                state.sealedSecrets.mapValues { secrets.decrypt(it.value) }
        val (language, country) = locale(library)
        return ExtensionContext(values, ExtensionHttp(ext.manifest.domains, userAgent), {
            store.event(ext.manifest.id, "info", EventText.plain(it))
        }, language, country)
    }

    private fun view(
        ext: Extension,
        state: StoredExtension?,
        lastError: ExtensionEvent?,
    ) = ExtensionView(
        manifest = ext.manifest,
        enabled = state?.enabled ?: false,
        position = state?.position ?: DEFAULT_POSITION,
        settings = defaults(ext.manifest) + state?.settings.orEmpty(),
        secretsSet = state?.sealedSecrets?.keys.orEmpty(),
        libraryIds = state?.libraryIds,
        lastError = lastError,
    )

    private fun applySettings(
        specs: Map<String, SettingSpec>,
        old: StoredExtension,
        changes: Map<String, String?>,
    ): Pair<Map<String, String>, Map<String, String>> {
        val settings = old.settings.toMutableMap()
        val sealed = old.sealedSecrets.toMutableMap()
        for ((key, value) in changes) {
            val spec = specs[key] ?: throw InvalidExtensionException("Unknown setting '$key'", "setting-unknown", mapOf("key" to key))
            val target = if (spec.type == SettingType.SECRET) sealed else settings
            val clean = value?.trim()?.takeIf { it.isNotEmpty() }
            if (clean == null) {
                target.remove(key)
            } else {
                validate(spec, clean)
                target[key] = if (spec.type == SettingType.SECRET) secrets.encrypt(clean) else clean
            }
        }
        return settings to sealed
    }

    private fun validate(
        spec: SettingSpec,
        value: String,
    ) {
        val ok = settingValid(spec, value)
        if (!ok) throw InvalidExtensionException("Invalid value of setting '${spec.key}'", "setting-invalid", mapOf("key" to spec.key))
    }

    private fun requireComplete(
        manifest: ExtensionManifest,
        settings: Map<String, String>,
        sealed: Map<String, String>,
    ) {
        val active = activeSettings(manifest, settings)
        val missing = manifest.settings.firstOrNull { it.required && it.default == null && it.key !in active && it.key !in sealed }
        if (missing != null) {
            throw InvalidExtensionException("Missing required setting '${missing.key}'", "setting-required", mapOf("key" to missing.key))
        }
    }

    private fun libraries(
        old: List<Long>?,
        change: ExtensionChange,
    ): List<Long>? =
        when {
            change.allLibraries == true -> null
            change.libraryIds != null ->
                change.libraryIds.distinct().ifEmpty {
                    throw InvalidExtensionException("Select at least one library", "libraries-empty")
                }
            else -> old
        }

    private fun serves(
        ext: Extension,
        state: StoredExtension,
        library: Library?,
    ): Boolean =
        library == null ||
            (ext.manifest.libraryTypes.isEmpty() || library.type in ext.manifest.libraryTypes) &&
            state.libraryIds.let { ids -> ids == null || library.id in ids }

    private fun defaults(manifest: ExtensionManifest): Map<String, String> =
        manifest.settings.mapNotNull { s -> s.default?.takeIf { s.type != SettingType.SECRET }?.let { s.key to it } }.toMap()

    private companion object {
        const val VOD_CATEGORIES = "vod.categories"
        const val RECENT_HOURS = 24L
        const val DEFAULT_POSITION = 100
        val ID = Regex("^[a-z0-9][a-z0-9-]{1,40}$")
    }
}

/** Codes that are neither an add-on nor a provider failure – they do not belong in the log. */
private val NOT_LOGGED = setOf("catalog-unsupported", "not-found")

private val LIVE_TV_ACTIONS = setOf("categories", "channels", "stream", "guide-source", "guide")

private fun area(action: String) =
    when {
        action in LIVE_TV_ACTIONS -> "live"
        action.startsWith("download-") -> "downloads"
        else -> "vod"
    }

private val AREA_TEMPLATES =
    mapOf(
        "live" to "Live TV ({action}): {error}",
        "downloads" to "Downloads ({action}): {error}",
        "vod" to "Video on demand ({action}): {error}",
    )

private val ENABLED = EventText.of("addon.enabled", "Enabled")
private val DISABLED = EventText.of("addon.disabled", "Disabled")

/** Settings without disabled addresses; a value with no enabled line left is treated as not filled in. */
private fun activeSettings(
    manifest: ExtensionManifest,
    settings: Map<String, String>,
): Map<String, String> {
    val urls =
        manifest.settings
            .filter { it.type == SettingType.URLS }
            .map { it.key }
            .toSet()
    return settings.mapNotNull { (key, value) -> (if (key in urls) AddonEndpoint.active(value) else value)?.let { key to it } }.toMap()
}

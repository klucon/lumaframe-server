/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.external

import cz.klucon.lumaframe.server.extensions.CatalogEntry
import cz.klucon.lumaframe.server.extensions.ExtensionCatalogs
import cz.klucon.lumaframe.server.extensions.ExtensionRegistry
import cz.klucon.lumaframe.server.extensions.ServerOptions
import cz.klucon.lumaframe.server.storage.EventText
import cz.klucon.lumaframe.server.storage.SetupStore
import org.slf4j.LoggerFactory
import java.time.Instant

/** An available update of an installed add-on from the catalog. */
data class AddonUpdate(
    val id: String,
    val name: String,
    val installed: String,
    val available: String,
    val sourceId: Long,
    /** Consent to the new version's permissions (for manual installation). */
    val consent: String,
    val domains: List<String>,
    /** The new version changes permissions – it is not installed automatically. */
    val needsConsent: Boolean,
)

/** Add-on update status for the admin. */
data class AddonUpdateStatus(
    val autoUpdate: Boolean,
    val lastCheck: Instant?,
    val updates: List<AddonUpdate>,
    /** Add-ons updated during the check that just ran. */
    val updated: List<String> = emptyList(),
)

/**
 * Add-on updates from the catalog: the check refreshes all sources and finds newer signed versions; when they do not change
 * permissions and automatic updates are enabled, it installs them right away. A permission change always waits for the administrator.
 */
class AddonUpdates(
    private val catalogs: ExtensionCatalogs,
    private val registry: ExtensionRegistry,
    private val addons: InstalledAddons,
    private val settings: SetupStore,
) {
    private val log = LoggerFactory.getLogger(AddonUpdates::class.java)

    fun autoUpdate(): Boolean = settings.setting(AUTO) != "false"

    fun setAutoUpdate(on: Boolean) = settings.setSetting(AUTO, on.toString())

    fun status(updated: List<String> = emptyList()): AddonUpdateStatus =
        AddonUpdateStatus(
            autoUpdate(),
            settings.setting(LAST)?.let { runCatching { Instant.parse(it) }.getOrNull() },
            pending().map { it.second },
            updated,
        )

    /** Refreshes the sources, installs updates without permission changes (if enabled) and returns the status. */
    @Synchronized
    fun check(): AddonUpdateStatus {
        catalogs.sources().forEach { runCatching { catalogs.refresh(it.stored.id) } }
        settings.setSetting(LAST, Instant.now().toString())
        val updated =
            if (!autoUpdate() || !addons.available()) {
                emptyList()
            } else {
                pending()
                    .filter { !it.second.needsConsent && registry.serverOption(it.second.id, ServerOptions.AUTO_UPDATE) != "false" }
                    .mapNotNull { (entry, update) -> install(entry, update) }
            }
        return status(updated)
    }

    private fun install(
        entry: CatalogEntry,
        update: AddonUpdate,
    ): String? =
        runCatching {
            addons.install(entry, update.consent, registry)
            registry.note(
                update.id,
                EventText.of(
                    "addon.auto-updated",
                    "Automatically updated from version {from} to {to}",
                    "from" to update.installed,
                    "to" to update.available,
                ),
            )
            update.id
        }.getOrElse {
            log.warn("Updating add-on {} failed: {}", update.id, it.toString())
            registry.note(
                update.id,
                EventText
                    .of("addon.auto-update-failed", "Automatic update to {to} failed", "to" to update.available)
                    .failed(it.message ?: it.javaClass.simpleName),
                error = true,
            )
            null
        }

    /** The newest usable version of each installed add-on across sources (without network requests). */
    private fun pending(): List<Pair<CatalogEntry, AddonUpdate>> =
        catalogs
            .sources()
            .flatMap { source ->
                source.entries.mapNotNull { entry ->
                    val offer = addons.offer(entry) ?: return@mapNotNull null
                    val installed = registry.external(offer.manifest.id) ?: return@mapNotNull null
                    if (!addons.canUpdate(offer, installed)) return@mapNotNull null
                    entry to
                        AddonUpdate(
                            offer.manifest.id,
                            offer.manifest.name,
                            installed.manifest.version,
                            offer.manifest.version,
                            source.stored.id,
                            offer.consent,
                            offer.manifest.domains,
                            !addons.samePermissions(offer, installed),
                        )
                }
            }.groupBy { it.second.id }
            .map { (_, offers) -> offers.reduce { a, b -> if (newerVersion(b.second.available, a.second.available)) b else a } }
            .sortedBy { it.second.name.lowercase() }

    private companion object {
        const val AUTO = "addons.autoUpdate"
        const val LAST = "addons.lastUpdateCheck"
    }
}

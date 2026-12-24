/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.downloads

import cz.klucon.lumaframe.server.domain.Library
import cz.klucon.lumaframe.server.extensions.ExtensionPoint
import cz.klucon.lumaframe.server.extensions.ExtensionRegistry
import cz.klucon.lumaframe.server.extensions.InvalidExtensionException
import cz.klucon.lumaframe.server.extensions.ItemsSpec
import cz.klucon.lumaframe.server.extensions.SettingType
import cz.klucon.lumaframe.server.extensions.settingValid
import cz.klucon.lumaframe.server.storage.AddonItem
import cz.klucon.lumaframe.server.storage.AddonItemStore
import java.nio.file.Files
import java.nio.file.Path

/**
 * Items of download add-ons: watched channels and their settings. Values are checked against the add-on manifest;
 * the folder must lie in one of the server's libraries. A new item gets the add-on's default values.
 */
class DownloadItems(
    private val registry: ExtensionRegistry,
    private val store: AddonItemStore,
    private val libraries: () -> List<Library>,
) {
    /** Starts the download task right away (set by Main). */
    @Volatile
    var trigger: () -> Unit = {}

    /** The item is downloaded right away: the task takes it regardless of the check interval. */
    fun runNow(id: Long): Boolean {
        val item = get(id) ?: return false
        store.due(item.id)
        trigger()
        return true
    }

    /** Description of a download add-on's items; null = the add-on is not installed or has no items. */
    fun spec(extensionId: String): ItemsSpec? =
        registry
            .get(extensionId)
            ?.manifest
            ?.takeIf { ExtensionPoint.DOWNLOADS in it.points && registry.external(extensionId) != null }
            ?.items

    fun list(extensionId: String): List<AddonItem>? = spec(extensionId)?.let { store.list(extensionId) }

    fun get(id: Long): AddonItem? = store.get(id)?.takeIf { spec(it.extensionId) != null }

    fun create(
        extensionId: String,
        enabled: Boolean,
        values: Map<String, String?>,
    ): AddonItem? {
        val spec = spec(extensionId) ?: return null
        val clean = checked(spec, defaults(spec) + values)
        return store.get(store.create(extensionId, enabled, clean))
    }

    fun update(
        id: Long,
        enabled: Boolean?,
        values: Map<String, String?>?,
    ): AddonItem? {
        val old = get(id) ?: return null
        val clean = if (values == null) old.values else checked(checkNotNull(spec(old.extensionId)), old.values + values)
        store.update(id, enabled ?: old.enabled, clean)
        return store.get(id)
    }

    fun delete(id: Long): Boolean = get(id)?.also { store.delete(it.id) } != null

    /** Folders for writing: folders from the add-on's enabled items (server paths). */
    fun folders(extensionId: String): List<String> {
        val spec = spec(extensionId) ?: return emptyList()
        val keys = spec.settings.filter { it.type == SettingType.FOLDER }.map { it.key }
        return store
            .list(extensionId)
            .filter { it.enabled }
            .flatMap { item -> keys.mapNotNull { item.values[it] } }
            .distinct()
            .sorted()
    }

    private fun defaults(spec: ItemsSpec): Map<String, String> = spec.settings.mapNotNull { s -> s.default?.let { s.key to it } }.toMap()

    private fun checked(
        spec: ItemsSpec,
        values: Map<String, String?>,
    ): Map<String, String> {
        val specs = spec.settings.associateBy { it.key }
        val clean = values.mapNotNull { (k, v) -> v?.trim()?.takeIf { it.isNotEmpty() }?.let { k to it } }.toMap()
        for ((key, value) in clean) {
            val s = specs[key] ?: invalid("Unknown setting '$key'", "setting-unknown", key)
            if (!settingValid(s, value)) invalid("Invalid value of setting '$key'", "setting-invalid", key)
            if (s.type == SettingType.FOLDER && !inLibrary(value)) invalid("The folder is not in any library", "folder-outside", key)
        }
        spec.settings.firstOrNull { it.required && it.key !in clean }?.let {
            invalid("Missing required setting '${it.key}'", "setting-required", it.key)
        }
        return clean
    }

    private fun inLibrary(value: String): Boolean {
        val path = Path.of(value)
        return Files.isDirectory(path) &&
            libraries().flatMap { it.libraryFolders }.any { folder -> path.startsWith(Path.of(folder)) }
    }

    private fun invalid(
        message: String,
        reason: String,
        key: String,
    ): Nothing = throw InvalidExtensionException(message, reason, mapOf("key" to key))
}

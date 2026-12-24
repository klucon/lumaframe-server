/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.sql.Connection

/** Add-on metadata for the detail: fields (JSON and text) and whether it may overwrite NFO data. */
internal class ProviderFields(
    val overrideNfo: Boolean,
    /** field → (JSON, text for a string) */
    val values: Map<String, Pair<String, String?>>,
    /** canonical genre → label */
    val genres: Map<String, String>,
) {
    fun text(field: String): String? = values[field]?.second?.takeIf { it.isNotBlank() }

    /** May the add-on value replace the field [own]? Locked and user ones never, NFO only with [overrideNfo]. */
    fun wins(own: StoredField?): Boolean = own == null || (!own.locked && own.source != "user" && (own.source != "nfo" || overrideNfo))
}

/**
 * Merging metadata from the scan and from add-ons. Applies to the detail; lists handle title and year directly in SQL
 * ([ITEM_SUMMARY_SQL]) and the genre filter in [CatalogQueries].
 */
internal object ProviderMerge {
    private val HIDDEN = setOf("genreKeys")

    fun load(
        c: Connection,
        itemId: Long,
    ): ProviderFields? {
        var override: Boolean? = null
        val values =
            c
                .prepareStatement(
                    "SELECT m.override_nfo, f.key, f.value::text, f.value #>> '{}' FROM item_provider_metadata m " +
                        "CROSS JOIN LATERAL jsonb_each(m.fields) f WHERE m.item_id = ? AND m.provider_id IS NOT NULL",
                ).use { st ->
                    st.setLong(1, itemId)
                    st.executeQuery().use { rs ->
                        buildMap {
                            while (rs.next()) {
                                override = rs.getBoolean(1)
                                put(rs.getString(2), rs.getString(3) to rs.getString(4))
                            }
                        }
                    }
                }
        val genres =
            c
                .prepareStatement(
                    "SELECT g.key, g.value #>> '{}' FROM item_provider_metadata m " +
                        "CROSS JOIN LATERAL jsonb_each(m.fields -> 'genreKeys') g WHERE m.item_id = ? AND m.provider_id IS NOT NULL",
                ).use { st ->
                    st.setLong(1, itemId)
                    st.executeQuery().use { rs -> buildMap { while (rs.next()) put(rs.getString(1), rs.getString(2)) } }
                }
        return override?.let { ProviderFields(it, values, genres) }
    }

    fun fields(
        own: Map<String, StoredField>,
        p: ProviderFields?,
    ): Map<String, StoredField> {
        if (p == null) return own
        val out = own.toMutableMap()
        for ((key, value) in p.values) {
            if (key !in HIDDEN && p.wins(own[key])) out[key] = StoredField(value.first, "provider", false)
        }
        return out
    }

    /** Text (description, original title): the own value if the add-on may not replace it. */
    fun text(
        own: String?,
        field: String,
        ownFields: Map<String, StoredField>,
        p: ProviderFields?,
    ): String? {
        val provided = p?.text(field) ?: return own
        val ownField = ownFields[field] ?: own?.let { StoredField("", "nfo", false) }
        return if (p.wins(ownField)) provided else own
    }

    fun genres(
        own: Map<String, String>,
        p: ProviderFields?,
    ): Map<String, String> {
        val provided = p?.genres.orEmpty()
        val keepOwn = own.isNotEmpty() && p?.overrideNfo != true
        return if (provided.isEmpty() || keepOwn) own else provided
    }
}

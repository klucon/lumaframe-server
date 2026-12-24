/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.sql.Connection

/**
 * Cast and crew from an add-on in the title detail, merged with people from the NFO:
 * - actors from the NFO stay (order, role) and get a central person and photo by name; without actors in the NFO or
 *   when overriding the NFO the add-on's cast is used;
 * - episode guests and crew come from the add-on; directors and writers from the NFO stay only when the add-on does not know them.
 */
internal object ProviderCredits {
    fun load(
        c: Connection,
        itemId: Long,
    ): List<StoredPerson> =
        c
            .prepareStatement(
                "SELECT cr.kind, cr.ord, p.name, cr.character, p.id, p.photo_path IS NOT NULL, cr.department, cr.job " +
                    "FROM item_credit cr JOIN person p ON p.id = cr.person_id WHERE cr.item_id = ? ORDER BY cr.kind, cr.ord",
            ).use { st ->
                st.setLong(1, itemId)
                st.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            add(
                                StoredPerson(
                                    kind = rs.getString(1),
                                    ord = rs.getInt(2),
                                    name = rs.getString(3),
                                    role = rs.getString(4),
                                    hasImage = false,
                                    personId = rs.getLong(5),
                                    hasPhoto = rs.getBoolean(6),
                                    department = rs.getString(7),
                                    job = rs.getString(8),
                                ),
                            )
                        }
                    }
                }
            }

    fun merge(
        own: List<StoredPerson>,
        credits: List<StoredPerson>,
        overrideNfo: Boolean,
    ): List<StoredPerson> {
        if (credits.isEmpty()) return own
        val ownActors = own.filter { it.kind == "actor" }
        val providerActors = credits.filter { it.kind == "actor" }
        val byName = credits.filter { it.kind != "crew" }.associateBy { key(it.name) }
        val actors =
            if (ownActors.isNotEmpty() && (!overrideNfo || providerActors.isEmpty())) {
                ownActors.map { a ->
                    byName[key(a.name)]?.let { p ->
                        a.copy(
                            personId = p.personId,
                            hasPhoto = p.hasPhoto,
                            role =
                                a.role ?: p.role,
                        )
                    }
                        ?: a
                }
            } else {
                providerActors
            }
        val crew = credits.filter { it.kind == "crew" }
        val departments = crew.mapNotNull { it.department }.toSet()
        val keptOwn =
            own.filter {
                when (it.kind) {
                    "actor" -> false
                    "director" -> "Directing" !in departments
                    "writer" -> "Writing" !in departments
                    else -> true
                }
            }
        return actors + credits.filter { it.kind == "guest" } + keptOwn + crew
    }

    private fun key(name: String) = name.trim().lowercase()
}

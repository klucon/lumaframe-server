/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.sql.Connection
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant
import java.util.Base64
import javax.sql.DataSource

/** An item in a list (poster grid, series seasons, season episodes). */
data class ItemSummary(
    val id: Long,
    val libraryId: Long,
    val kind: String,
    val title: String,
    val year: Int?,
    val season: Int?,
    val episode: Int?,
    val episodeEnd: Int?,
    val identified: Boolean,
    /** Image kind for the preview: poster, otherwise thumb; null = no image. */
    val image: String?,
    /** Number of episodes of a series or season. */
    val episodeCount: Int?,
    val addedAt: Instant,
    /** IDs in databases (imdb, tmdb, tvdb) – clients merge the same title from several servers by them. */
    val ids: Map<String, String> = emptyMap(),
    /** Kind of the wide background image (fanart, otherwise landscape); null = none. */
    val backdrop: String? = null,
    /** The start of the description (for the intro on the clients' home page); the whole one is in the detail. */
    val plot: String? = null,
    /** Picture width and HDR of the main file (quality badge: SD, HD, FHD, 4K, 8K, HDR); null = no file. */
    val videoWidth: Int? = null,
    val hdr: String? = null,
    /** The album artist / spoken word author (for the card subtitle); null = none. */
    val creator: String? = null,
    /** Duration of the main file (track, episode); null = no file or not analysed. */
    val durationMs: Long? = null,
    val originalTitle: String? = null,
)

data class ItemPage(
    val items: List<ItemSummary>,
    val nextCursor: String?,
)

data class ItemFile(
    val id: Long,
    val name: String,
    val sizeBytes: Long,
    val version: String?,
    val part: Int,
    /** Technical data from ffprobe (JSON), null = not analysed yet. */
    val mediaInfo: String? = null,
)

/** A field with its origin (value as JSON text). */
data class StoredField(
    val json: String,
    val source: String,
    val locked: Boolean,
)

data class StoredPerson(
    val kind: String,
    val ord: Int,
    val name: String,
    val role: String?,
    /** a photo from the local .actors folder */
    val hasImage: Boolean,
    /** the central person; null = only a name from the NFO */
    val personId: Long? = null,
    /** the central person's photo in the cache */
    val hasPhoto: Boolean = false,
    val department: String? = null,
    val job: String? = null,
)

data class StoredSubtitle(
    val id: Long,
    val name: String,
    val language: String?,
    val forced: Boolean,
    val sdh: Boolean,
    val format: String,
)

data class ItemDetail(
    val summary: ItemSummary,
    val parentId: Long?,
    val seriesId: Long?,
    val seriesTitle: String?,
    val originalTitle: String?,
    val plot: String?,
    val metadataFrom: String,
    val ids: Map<String, String>,
    val images: List<String>,
    val files: List<ItemFile>,
    val children: List<ItemSummary>,
    val fields: Map<String, StoredField> = emptyMap(),
    val people: List<StoredPerson> = emptyList(),
    val subtitles: List<StoredSubtitle> = emptyList(),
    val issues: Map<String, String> = emptyMap(),
    /** genre key → original text */
    val genres: Map<String, String> = emptyMap(),
    /** Assignment to a title at the provider; null = not assigned. */
    val identification: Identification? = null,
)

enum class ItemSort { TITLE, ADDED }

/** A title assignment at a metadata provider: ID (null = not found) and whether the administrator set it. */
data class Identification(
    val provider: String,
    val providerId: String?,
    val manual: Boolean,
)

/** A library genre with the number of titles (for the filter). */
data class GenreCount(
    val key: String,
    val label: String,
    val count: Int,
)

/** A letter of the quick jump: [first] = the position of its first title in the list by title, [count] titles. */
data class LibraryLetter(
    val letter: String,
    val first: Int,
    val count: Int,
)

/**
 * Catalog reading for clients. Lists are paged with a cursor (stable even during a concurrent scan) in ICU
 * collation; the cursor is an opaque string.
 */
@Suppress("TooManyFunctions") // a facade of catalog read queries; the individual queries are short
class CatalogQueries(
    private val dataSource: DataSource,
) {
    /** Filter and page position; parameters are bound into the query in the order of the conditions. */
    private class PageQuery(
        val libraryId: Long,
        val kinds: Set<String>?,
        val genre: String?,
        val sort: ItemSort,
        val after: Pair<String, Long>?,
    ) {
        val where =
            listOfNotNull(
                // Albums can be browsed under artists too (the Albums tab in music).
                if (kinds == setOf("album")) "i.library_id = ?" else "i.library_id = ? AND i.parent_id IS NULL",
                kinds?.let { "i.kind = ANY (?)" },
                genre?.let { GENRE_FILTER },
                after?.let { if (sort == ItemSort.TITLE) AFTER_TITLE else AFTER_ADDED },
            ).joinToString(" AND ")
        val order = if (sort == ItemSort.TITLE) "i.sort_title COLLATE ${SortCollation.sql}, i.id" else "i.added_at DESC, i.id DESC"

        fun bind(
            c: Connection,
            st: java.sql.PreparedStatement,
        ): Int {
            var i = 1
            st.setLong(i++, libraryId)
            kinds?.let { st.setArray(i++, c.createArrayOf("text", it.toTypedArray())) }
            genre?.let {
                repeat(GENRE_PARAMS) { _ -> st.setString(i++, it) }
            }
            after?.let { (value, id) ->
                if (sort == ItemSort.TITLE) st.setString(i++, value) else st.setTimestamp(i++, Timestamp.from(Instant.parse(value)))
                st.setLong(i++, id)
            }
            return i
        }
    }

    /**
     * Quick jump (big test 27. 12.): the first letters of the titles in the order of [page] by title, each with the
     * position of its first title and the count; anything but a letter (numbers, quotes) is `#`.
     */
    fun letters(
        libraryId: Long,
        kinds: Set<String>?,
        genre: String? = null,
    ): List<LibraryLetter> {
        val q = PageQuery(libraryId, kinds, genre, ItemSort.TITLE, null)
        val letter = "CASE WHEN substr(i.sort_title, 1, 1) ~ '^[[:alpha:]]' THEN upper(substr(i.sort_title, 1, 1)) ELSE '#' END"
        return dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT letter, min(rn) - 1 AS first, count(*)::int AS n FROM (SELECT $letter AS letter, " +
                        "row_number() OVER (ORDER BY ${q.order}) AS rn FROM item i WHERE ${q.where}) s GROUP BY letter ORDER BY first",
                ).use { st ->
                    q.bind(c, st)
                    st.executeQuery().use { rs ->
                        buildList { while (rs.next()) add(LibraryLetter(rs.getString(1), rs.getInt(2), rs.getInt(3))) }
                    }
                }
        }
    }

    /** For the administration menu: (assigned to a provider by hand, some field locked). */
    fun menuFlags(itemId: Long): Pair<Boolean, Boolean> =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT EXISTS (SELECT 1 FROM item_provider_metadata WHERE item_id = ? AND manual), " +
                        "EXISTS (SELECT 1 FROM item_override WHERE item_id = ? AND locked)",
                ).use { st ->
                    st.setLong(1, itemId)
                    st.setLong(2, itemId)
                    st.executeQuery().use { rs ->
                        rs.next()
                        rs.getBoolean(1) to rs.getBoolean(2)
                    }
                }
        }

    fun page(
        libraryId: Long,
        kinds: Set<String>?,
        sort: ItemSort,
        cursor: String?,
        limit: Int,
        genre: String? = null,
    ): ItemPage {
        // A cursor of another sort order (text instead of time) is discarded and a limit of 0 cannot break paging.
        val after = cursor?.let(::decode)?.takeIf { sort == ItemSort.TITLE || runCatching { Instant.parse(it.first) }.isSuccess }
        val size = limit.coerceAtLeast(1)
        val q = PageQuery(libraryId, kinds, genre, sort, after)
        val rows =
            dataSource.connection.use { c ->
                c.prepareStatement("$SUMMARY WHERE ${q.where} ORDER BY ${q.order} LIMIT ?").use { st ->
                    st.setInt(q.bind(c, st), size + 1)
                    st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toSummary() to rs.getString("sort_title")) } }
                }
            }
        val shown = rows.take(size)
        val next =
            if (rows.size > size) {
                val (last, sortTitle) = shown.last()
                encode(if (sort == ItemSort.TITLE) sortTitle else last.addedAt.toString(), last.id)
            } else {
                null
            }
        return ItemPage(shown.map { it.first }, next)
    }

    /** Genres of the library's titles (top level) by count. */
    fun genres(libraryId: Long): List<GenreCount> =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    GENRE_COUNTS,
                ).use { st ->
                    st.setLong(1, libraryId)
                    st.setLong(2, libraryId)
                    st.setLong(3, libraryId)
                    st.executeQuery().use { rs ->
                        buildList { while (rs.next()) add(GenreCount(rs.getString(1), rs.getString(2), rs.getInt(3))) }
                    }
                }
        }

    /** Recently added top-level items from the given libraries. */
    fun recent(
        libraryIds: Collection<Long>,
        limit: Int,
    ): List<ItemSummary> =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "$SUMMARY WHERE i.library_id = ANY (?) AND i.parent_id IS NULL ORDER BY i.added_at DESC, i.id DESC LIMIT ?",
                ).use { st ->
                    st.setArray(1, c.createArrayOf("bigint", libraryIds.toTypedArray()))
                    st.setInt(2, limit)
                    st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toSummary()) } }
                }
        }

    /** A page of the library's top-level items by offset (clients without a cursor), sorted by title. */
    fun offsetPage(
        libraryId: Long,
        kinds: Set<String>,
        offset: Int,
        limit: Int,
    ): List<ItemSummary> =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "$SUMMARY WHERE i.library_id = ? AND i.parent_id IS NULL AND i.kind = ANY (?) " +
                        "ORDER BY i.sort_title COLLATE ${SortCollation.sql}, i.id LIMIT ? OFFSET ?",
                ).use { st ->
                    st.setLong(1, libraryId)
                    st.setArray(2, c.createArrayOf("text", kinds.toTypedArray()))
                    st.setInt(3, limit)
                    st.setInt(4, offset)
                    st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toSummary()) } }
                }
        }

    fun detail(id: Long): ItemDetail? =
        dataSource.connection.use { c ->
            detailRow(c, id)?.let { (summary, extra) ->
                val own = fieldsOf(c, id)
                val provided = ProviderMerge.load(c, id)
                // Manual edits win over everything.
                val manual = OverrideStore.load(c, id)
                ItemDetail(
                    summary = summary,
                    parentId = extra.parentId,
                    seriesId = extra.seriesId,
                    seriesTitle = extra.seriesTitle,
                    originalTitle =
                        Overrides.text(manual, "originalTitle") ?: ProviderMerge.text(extra.originalTitle, "originalTitle", own, provided),
                    plot = Overrides.text(manual, "plot") ?: ProviderMerge.text(extra.plot, "plot", own, provided),
                    metadataFrom = extra.metadataFrom,
                    ids = pairs(c, "SELECT provider, value FROM external_id WHERE item_id = ? ORDER BY provider", id),
                    images = pairs(c, IMAGE_KINDS, id).keys.toList(),
                    files = files(c, id),
                    children = children(c, id),
                    fields = ProviderMerge.fields(own, provided) + manual.mapValues { StoredField(it.value, "user", true) },
                    people = ProviderCredits.merge(peopleOf(c, id), ProviderCredits.load(c, id), provided?.overrideNfo == true),
                    subtitles = subtitlesOf(c, id),
                    issues = pairs(c, "SELECT code, detail FROM item_issue WHERE item_id = ? ORDER BY code", id),
                    genres =
                        (
                            Overrides.genres(manual)
                                ?: ProviderMerge.genres(
                                    pairs(c, "SELECT genre, label FROM item_genre WHERE item_id = ? ORDER BY genre", id),
                                    provided,
                                )
                        ).toSortedMap(),
                    identification = identificationOf(c, id),
                )
            }
        }

    /** Path to the item's image – only from the index (no path from the request, so it cannot leave the library). */
    fun imagePath(
        itemId: Long,
        kind: String,
    ): Pair<Long, String>? =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    // A track without its own image uses its album's cover.
                    "SELECT i.library_id, im.path FROM item i JOIN item_image im ON im.kind = ? " +
                        "AND (im.item_id = i.id OR (i.kind = 'track' AND im.item_id = i.parent_id)) " +
                        "WHERE i.id = ? ORDER BY im.item_id = i.id DESC LIMIT 1",
                ).use { st ->
                    st.setString(1, kind)
                    st.setLong(2, itemId)
                    st.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) to rs.getString(2) else null }
                }
        }

    /** A subtitle file: (library, path) – only from the index. */
    fun subtitlePath(id: Long): Pair<Long, String>? =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT i.library_id, s.path FROM subtitle_file s JOIN item i ON i.id = s.item_id WHERE s.id = ?",
                ).use { st ->
                    st.setLong(1, id)
                    st.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) to rs.getString(2) else null }
                }
        }

    /** The file's library and its technical data (JSON from ffprobe, null = not analysed). */
    fun fileInfo(fileId: Long): Pair<Long, String?>? =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT i.library_id, f.media_info::text FROM media_file f JOIN item i ON i.id = f.item_id WHERE f.id = ?",
                ).use { st ->
                    st.setLong(1, fileId)
                    st.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) to rs.getString(2) else null }
                }
        }

    /** A file for streaming: (library, path) – only from the index. */
    fun filePath(fileId: Long): Pair<Long, String>? =
        dataSource.connection.use { c ->
            c.prepareStatement("SELECT i.library_id, f.path FROM media_file f JOIN item i ON i.id = f.item_id WHERE f.id = ?").use { st ->
                st.setLong(1, fileId)
                st.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) to rs.getString(2) else null }
            }
        }

    /** The profile's items in progress (Continue watching): item, series title for an episode, position and duration. */
    fun continueWatching(
        userId: Long,
        profileId: Long?,
        libraryIds: Collection<Long>,
        limit: Int,
    ): List<Triple<ItemSummary, String?, Pair<Long, Long?>>> =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    SUMMARY.replace(" FROM item i", "") + ", d.position_ms, d.duration_ms, gp.title AS series_title " +
                        "FROM user_item_data d JOIN item i ON i.id = d.item_id LEFT JOIN item p ON p.id = i.parent_id " +
                        "LEFT JOIN item gp ON gp.id = p.parent_id AND i.kind = 'episode' " +
                        "WHERE d.user_id = ? AND COALESCE(d.profile_id, 0) = ? AND d.position_ms > 0 AND NOT d.played " +
                        "AND i.kind <> 'track' " +
                        "AND i.library_id = ANY (?) ORDER BY d.last_played_at DESC LIMIT ?",
                ).use { st ->
                    st.setLong(1, userId)
                    st.setLong(2, profileId ?: 0)
                    st.setArray(3, c.createArrayOf("bigint", libraryIds.toTypedArray()))
                    st.setInt(4, limit)
                    st.executeQuery().use { rs ->
                        buildList {
                            while (rs.next()) {
                                val progress = rs.getLong("position_ms") to rs.getLong("duration_ms").takeUnless { rs.wasNull() }
                                add(Triple(rs.toSummary(), rs.getString("series_title"), progress))
                            }
                        }
                    }
                }
        }

    /** A photo of the item's person – path only from the index. */
    fun personImagePath(
        itemId: Long,
        kind: String,
        ord: Int,
    ): Pair<Long, String>? =
        dataSource.connection.use { c ->
            c
                .prepareStatement(
                    "SELECT i.library_id, p.image_path FROM item_person p JOIN item i ON i.id = p.item_id " +
                        "WHERE p.item_id = ? AND p.kind = ? AND p.ord = ? AND p.image_path IS NOT NULL",
                ).use { st ->
                    st.setLong(1, itemId)
                    st.setString(2, kind)
                    st.setInt(3, ord)
                    st.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) to rs.getString(2) else null }
                }
        }

    private fun identificationOf(
        c: Connection,
        id: Long,
    ): Identification? =
        c.prepareStatement("SELECT provider, provider_id, manual FROM item_provider_metadata WHERE item_id = ?").use { st ->
            st.setLong(1, id)
            st.executeQuery().use { rs -> if (rs.next()) Identification(rs.getString(1), rs.getString(2), rs.getBoolean(3)) else null }
        }

    private fun fieldsOf(
        c: Connection,
        id: Long,
    ): Map<String, StoredField> =
        c.prepareStatement("SELECT field, value::text, source, locked FROM item_field WHERE item_id = ?").use { st ->
            st.setLong(1, id)
            st.executeQuery().use { rs ->
                buildMap { while (rs.next()) put(rs.getString(1), StoredField(rs.getString(2), rs.getString(3), rs.getBoolean(4))) }
            }
        }

    private fun peopleOf(
        c: Connection,
        id: Long,
    ): List<StoredPerson> =
        c
            .prepareStatement(
                "SELECT kind, ord, name, role, image_path IS NOT NULL FROM item_person WHERE item_id = ? ORDER BY kind, ord",
            ).use { st ->
                st.setLong(1, id)
                st.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            add(
                                StoredPerson(rs.getString(1), rs.getInt(2), rs.getString(3), rs.getString(4), rs.getBoolean(5)),
                            )
                        }
                    }
                }
            }

    private fun subtitlesOf(
        c: Connection,
        id: Long,
    ): List<StoredSubtitle> =
        c
            .prepareStatement(
                "SELECT id, path, language, forced, sdh, format FROM subtitle_file WHERE item_id = ? ORDER BY language NULLS LAST, path",
            ).use { st ->
                st.setLong(1, id)
                st.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            add(
                                StoredSubtitle(
                                    rs.getLong(1),
                                    rs.getString(2).substringAfterLast('/'),
                                    rs.getString(3),
                                    rs.getBoolean(4),
                                    rs.getBoolean(5),
                                    rs.getString(6),
                                ),
                            )
                        }
                    }
                }
            }

    private class Extra(
        val parentId: Long?,
        val seriesId: Long?,
        val seriesTitle: String?,
        val originalTitle: String?,
        val plot: String?,
        val metadataFrom: String,
    )

    private fun detailRow(
        c: Connection,
        id: Long,
    ): Pair<ItemSummary, Extra>? =
        c
            .prepareStatement(
                SUMMARY.replace(" FROM item i", "") +
                    ", i.parent_id, i.plot, i.metadata_from, " +
                    "CASE i.kind WHEN 'season' THEN p.id WHEN 'episode' THEN gp.id END AS series_id, " +
                    "CASE i.kind WHEN 'season' THEN p.title WHEN 'episode' THEN gp.title END AS series_title " +
                    "FROM item i LEFT JOIN item p ON p.id = i.parent_id LEFT JOIN item gp ON gp.id = p.parent_id WHERE i.id = ?",
            ).use { st ->
                st.setLong(1, id)
                st.executeQuery().use { rs ->
                    if (!rs.next()) return null
                    rs.toSummary() to
                        Extra(
                            parentId = rs.getLong("parent_id").takeUnless { rs.wasNull() },
                            seriesId = rs.getLong("series_id").takeUnless { rs.wasNull() },
                            seriesTitle = rs.getString("series_title"),
                            originalTitle = rs.getString("original_title"),
                            plot = rs.getString("plot"),
                            metadataFrom = rs.getString("metadata_from"),
                        )
                }
            }

    private fun children(
        c: Connection,
        id: Long,
    ): List<ItemSummary> =
        c.prepareStatement("$SUMMARY WHERE i.parent_id = ? $CHILD_ORDER").use { st ->
            st.setLong(1, id)
            st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toSummary()) } }
        }

    private fun files(
        c: Connection,
        id: Long,
    ): List<ItemFile> =
        c
            .prepareStatement(
                "SELECT id, path, size_bytes, version, part, media_info::text FROM media_file " +
                    "WHERE item_id = ? ORDER BY part, version NULLS FIRST, path",
            ).use { st ->
                st.setLong(1, id)
                st.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            add(
                                ItemFile(
                                    rs.getLong(1),
                                    rs.getString(2).substringAfterLast('/'),
                                    rs.getLong(3),
                                    rs.getString(4),
                                    rs.getInt(5),
                                    rs.getString(6),
                                ),
                            )
                        }
                    }
                }
            }

    private fun pairs(
        c: Connection,
        sql: String,
        id: Long,
    ): Map<String, String> =
        c.prepareStatement(sql).use { st ->
            st.setLong(1, id)
            st.executeQuery().use { rs -> buildMap { while (rs.next()) put(rs.getString(1), rs.getString(2)) } }
        }

    private fun encode(
        value: String,
        id: Long,
    ): String = Base64.getUrlEncoder().withoutPadding().encodeToString("$value\u0000$id".toByteArray())

    private fun decode(cursor: String): Pair<String, Long>? =
        runCatching {
            val text = String(Base64.getUrlDecoder().decode(cursor))
            text.substringBeforeLast('\u0000') to text.substringAfterLast('\u0000').toLong()
        }.getOrNull()

    private companion object {
        val AFTER_TITLE get() = "(i.sort_title COLLATE ${SortCollation.sql}, i.id) > (CAST(? AS text) COLLATE ${SortCollation.sql}, ?)"
        const val AFTER_ADDED = "(i.added_at, i.id) < (?, ?)"
        const val CHILD_ORDER = "ORDER BY i.season_number NULLS LAST, i.episode_number NULLS LAST, i.id"

        const val SUMMARY = ITEM_SUMMARY_SQL
    }
}

/** Image kinds of the item: from the scan and from add-ons. */
private const val IMAGE_KINDS =
    "WITH p AS (SELECT ?::bigint AS id) SELECT kind, kind FROM item_image, p WHERE item_id = p.id " +
        "UNION SELECT kind, kind FROM item_remote_image, p WHERE item_id = p.id AND path IS NOT NULL ORDER BY 1"

/** Number of genre links in the filter (manual edit, NFO, add-on). */
private const val GENRE_PARAMS = 3

private const val NO_GENRE_OVERRIDE = "NOT EXISTS (SELECT 1 FROM item_override o WHERE o.item_id = i.id AND o.field = 'genres')"

/** Genres from the NFO or from an add-on (the add-on only for items without NFO genres, or if it may overwrite the NFO). */
private const val GENRE_FILTER =
    "(CASE WHEN EXISTS (SELECT 1 FROM item_override o WHERE o.item_id = i.id AND o.field = 'genres') " +
        "THEN EXISTS (SELECT 1 FROM item_override o WHERE o.item_id = i.id AND o.field = 'genres' AND jsonb_exists(o.value, ?)) " +
        "ELSE (EXISTS (SELECT 1 FROM item_genre g WHERE g.item_id = i.id AND g.genre = ?) " +
        "OR EXISTS (SELECT 1 FROM item_provider_metadata m " +
        "WHERE m.item_id = i.id AND m.provider_id IS NOT NULL AND jsonb_exists(m.fields -> 'genreKeys', ?) " +
        "AND (m.override_nfo OR NOT EXISTS (SELECT 1 FROM item_genre g2 WHERE g2.item_id = i.id)))) END)"

private const val GENRE_COUNTS =
    "SELECT x.genre, min(x.label), count(DISTINCT x.item_id) FROM (" +
        "SELECT g.item_id, g.genre, g.label FROM item_genre g JOIN item i ON i.id = g.item_id " +
        "WHERE i.library_id = ? AND i.parent_id IS NULL AND $NO_GENRE_OVERRIDE " +
        "UNION SELECT m.item_id, k.key, k.value #>> '{}' FROM item_provider_metadata m JOIN item i ON i.id = m.item_id " +
        "CROSS JOIN LATERAL jsonb_each(m.fields -> 'genreKeys') k WHERE i.library_id = ? AND i.parent_id IS NULL " +
        "AND m.provider_id IS NOT NULL AND (m.override_nfo OR NOT EXISTS (SELECT 1 FROM item_genre g2 WHERE g2.item_id = m.item_id)) " +
        "AND $NO_GENRE_OVERRIDE " +
        "UNION SELECT o.item_id, k.v, k.v FROM item_override o JOIN item i ON i.id = o.item_id " +
        "CROSS JOIN LATERAL jsonb_array_elements_text(o.value) k(v) WHERE o.field = 'genres' AND i.library_id = ? AND i.parent_id IS NULL" +
        ") x GROUP BY x.genre ORDER BY count(DISTINCT x.item_id) DESC, x.genre"

/**
 * Title and year: a manual edit, otherwise the add-on – the title only for items without an NFO (title from the file
 * name) or if the add-on may overwrite the NFO, the year fills in a missing one; a locked field is not overwritten – otherwise the scan.
 */
private const val PROVIDED_TITLE =
    "COALESCE((SELECT o.value #>> '{}' FROM item_override o WHERE o.item_id = i.id AND o.field = 'title'), " +
        "(SELECT m.fields ->> 'title' FROM item_provider_metadata m WHERE m.item_id = i.id AND m.provider_id IS NOT NULL " +
        "AND (i.metadata_from <> 'nfo' OR m.override_nfo) " +
        "AND NOT EXISTS (SELECT 1 FROM item_field lf WHERE lf.item_id = i.id AND lf.field = 'title' AND lf.locked)), i.title) AS title"
private const val PROVIDED_YEAR =
    "COALESCE((SELECT (o.value #>> '{}')::int FROM item_override o WHERE o.item_id = i.id AND o.field = 'year'), " +
        "(SELECT (m.fields ->> 'year')::int FROM item_provider_metadata m WHERE m.item_id = i.id AND m.provider_id IS NOT NULL " +
        "AND (i.year IS NULL OR m.override_nfo) " +
        "AND NOT EXISTS (SELECT 1 FROM item_field lf WHERE lf.item_id = i.id AND lf.field = 'year' AND lf.locked)), i.year) AS year"

/** Season and episode: a manual episode assignment, otherwise the numbers from the file. */
private const val MAPPED_NUMBERS =
    "COALESCE((SELECT em.season FROM episode_mapping em WHERE em.item_id = i.id), i.season_number) AS season_number, " +
        "COALESCE((SELECT em.episode FROM episode_mapping em WHERE em.item_id = i.id), i.episode_number) AS episode_number, " +
        "CASE WHEN EXISTS (SELECT 1 FROM episode_mapping em WHERE em.item_id = i.id) " +
        "THEN (SELECT em.episode_end FROM episode_mapping em WHERE em.item_id = i.id) ELSE i.episode_end END AS episode_end"

/** The common item selection; the episode count for a series (through seasons) and a season. */
internal const val ITEM_SUMMARY_SQL =
    "SELECT i.id, i.library_id, i.kind, $PROVIDED_TITLE, i.sort_title, $PROVIDED_YEAR, $MAPPED_NUMBERS, " +
        "i.identified, i.added_at, i.original_title, " +
        "COALESCE((SELECT im.kind FROM item_image im WHERE im.item_id = i.id AND im.kind IN ('poster', 'thumb') " +
        "ORDER BY im.kind = 'poster' DESC LIMIT 1), " +
        "(SELECT r.kind FROM item_remote_image r WHERE r.item_id = i.id AND r.kind = 'poster' AND r.path IS NOT NULL), " +
        "(SELECT im.kind FROM item_image im WHERE i.kind = 'track' AND im.item_id = i.parent_id AND im.kind = 'poster')) AS image, " +
        "CASE i.kind WHEN 'series' THEN " +
        "(SELECT count(*) FROM item s JOIN item e ON e.parent_id = s.id WHERE s.parent_id = i.id)::int " +
        "WHEN 'season' THEN (SELECT count(*) FROM item e WHERE e.parent_id = i.id)::int " +
        "WHEN 'album' THEN (SELECT count(*) FROM item e WHERE e.parent_id = i.id)::int " +
        "WHEN 'artist' THEN (SELECT count(*) FROM item e WHERE e.parent_id = i.id)::int END AS episode_count, " +
        "(SELECT p.name FROM item_person p WHERE p.item_id IN (i.id, i.parent_id) AND p.kind IN ('artist', 'author') " +
        "ORDER BY p.item_id = i.id DESC, p.ord LIMIT 1) AS creator, " +
        "(SELECT max((f.media_info::jsonb->>'durationMs')::bigint) FROM media_file f WHERE f.item_id = i.id) AS file_duration_ms, " +
        "(SELECT string_agg(x.provider || '=' || x.value, '\n') FROM external_id x " +
        "WHERE x.item_id = i.id AND x.provider IN ('imdb', 'tmdb', 'tvdb')) AS ids, " +
        "COALESCE((SELECT im.kind FROM item_image im WHERE im.item_id = i.id AND im.kind IN ('fanart', 'landscape') " +
        "ORDER BY im.kind = 'fanart' DESC LIMIT 1), " +
        "(SELECT r.kind FROM item_remote_image r WHERE r.item_id = i.id AND r.kind = 'fanart' AND r.path IS NOT NULL)) AS backdrop, " +
        "left(i.plot, 600) AS plot, " +
        "(SELECT max((f.media_info::jsonb->'video'->>'width')::int) FROM media_file f WHERE f.item_id = i.id) AS video_width, " +
        "(SELECT f.media_info::jsonb->'video'->>'hdr' FROM media_file f WHERE f.item_id = i.id AND f.media_info IS NOT NULL " +
        "ORDER BY (f.media_info::jsonb->'video'->>'width')::int DESC NULLS LAST LIMIT 1) AS video_hdr " +
        "FROM item i"

/** A row of the [ITEM_SUMMARY_SQL] selection → item summary (shared with folder browsing). */
internal fun ResultSet.toSummary() =
    ItemSummary(
        id = getLong("id"),
        libraryId = getLong("library_id"),
        kind = getString("kind"),
        title = getString("title"),
        year = getInt("year").takeUnless { wasNull() },
        season = getInt("season_number").takeUnless { wasNull() },
        episode = getInt("episode_number").takeUnless { wasNull() },
        episodeEnd = getInt("episode_end").takeUnless { wasNull() },
        identified = getBoolean("identified"),
        image = getString("image"),
        episodeCount = getInt("episode_count").takeUnless { wasNull() },
        addedAt = getTimestamp("added_at").toInstant(),
        ids =
            getString("ids")
                ?.lineSequence()
                ?.mapNotNull { line -> line.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] } }
                ?.toMap()
                .orEmpty(),
        backdrop = getString("backdrop"),
        plot = getString("plot"),
        videoWidth = getInt("video_width").takeUnless { wasNull() },
        hdr = getString("video_hdr"),
        creator = getString("creator"),
        durationMs = getLong("file_duration_ms").takeUnless { wasNull() },
        originalTitle = getString("original_title"),
    )

/** A single genre filter (3 parameters) for smart collections. */
internal const val GENRE_FILTER_SQL = GENRE_FILTER

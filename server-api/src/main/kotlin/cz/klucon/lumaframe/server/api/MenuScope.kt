/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.storage.ItemDetail

// Title menu actions (moved out of ItemActions.kt): what can be done with a title by kind, state and role.

/** What a menu may offer beyond the original set: `extended=1`, the administrator role and the title state for administration. */
internal data class MenuScope(
    val extended: Boolean = false,
    val admin: Boolean = false,
    /** The title is assigned to a provider by hand (it can be unassigned). */
    val manual: Boolean = false,
    /** Some metadata field is locked. */
    val locked: Boolean = false,
    /** The library has the Media manager (movies, shows, mixed). */
    val managed: Boolean = false,
)

/**
 * Title actions by kind and watch state. With `extended=1` (big test 27. 12., like Emby and Jellyfin) in groups:
 * playing · my list and state · go to · download · administration; the client separates the groups.
 */
internal fun itemActions(
    detail: ItemDetail,
    played: Boolean,
    resumable: Boolean,
    favorite: Boolean,
    scope: MenuScope = MenuScope(),
): List<MenuAction> {
    val kind = detail.summary.kind
    val video = kind in VIDEO_KINDS && detail.files.isNotEmpty()
    val group = kind in GROUP_KINDS && detail.children.isNotEmpty()
    val extended = scope.extended
    return buildList {
        addAll(playActions(video, group, resumable))
        if (extended && video) addAll(listOf(MenuAction.PLAY_FROM_HERE, MenuAction.CAST, MenuAction.TOGETHER))
        // My list holds whole titles, not individual seasons, episodes and tracks.
        if (detail.parentId == null) add(if (favorite) MenuAction.FAVORITE_REMOVE else MenuAction.FAVORITE_ADD)
        playedAction(video || group, played)?.let(::add)
        if (extended && video && resumable) add(MenuAction.CONTINUE_REMOVE)
        addAll(goActions(detail, extended))
        add(MenuAction.INFO)
        addAll(fileActions(detail, scope, video))
    }
}

/** Media information and download for a title with a file; title administration for an administrator. */
private fun fileActions(
    detail: ItemDetail,
    scope: MenuScope,
    video: Boolean,
): List<MenuAction> =
    buildList {
        if (scope.extended && detail.files.isNotEmpty()) addAll(listOf(MenuAction.MEDIA_INFO, MenuAction.DOWNLOAD))
        if (scope.extended && scope.admin) addAll(adminActions(detail, video, scope))
    }

private fun goActions(
    detail: ItemDetail,
    extended: Boolean,
): List<MenuAction> {
    val series = detail.seriesId
    val inSeries = series != null && series != detail.summary.id
    // An episode is under its season; the season page is a step between the episode and the series.
    val season = extended && detail.summary.kind == "episode" && detail.parentId != null && detail.parentId != series
    return listOfNotNull(MenuAction.OPEN_SERIES.takeIf { inSeries }, MenuAction.OPEN_SEASON.takeIf { season })
}

private fun playedAction(
    playable: Boolean,
    played: Boolean,
) = if (!playable) {
    null
} else if (played) {
    MenuAction.MARK_UNPLAYED
} else {
    MenuAction.MARK_PLAYED
}

private fun playActions(
    video: Boolean,
    group: Boolean,
    resumable: Boolean,
): List<MenuAction> =
    when {
        video && resumable -> listOf(MenuAction.RESUME, MenuAction.RESTART)
        video || group -> listOf(MenuAction.PLAY)
        else -> emptyList()
    }

/** Title administration from the menu: the same tools as in the Media manager, at hand. */
private fun adminActions(
    detail: ItemDetail,
    video: Boolean,
    scope: MenuScope,
): List<MenuAction> =
    buildList {
        add(MenuAction.EDIT_METADATA)
        add(MenuAction.METADATA_HISTORY)
        if (video) add(MenuAction.SUBTITLES)
        // Identification and refreshing from providers work on whole titles (a movie, a series).
        val whole = detail.parentId == null && detail.summary.kind in IDENTIFIABLE
        if (whole) add(MenuAction.IDENTIFY)
        if (whole && scope.manual) add(MenuAction.UNIDENTIFY)
        if (whole) add(MenuAction.REFRESH_METADATA)
        add(if (scope.locked) MenuAction.UNLOCK_METADATA else MenuAction.LOCK_METADATA)
        if (whole && scope.managed) add(MenuAction.OPEN_MEDIA_MANAGER)
    }

private val IDENTIFIABLE = setOf("movie", "series")
private val VIDEO_KINDS = setOf("movie", "episode", "video")
private val GROUP_KINDS = setOf("series", "season")

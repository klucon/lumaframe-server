/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions

import cz.klucon.lumaframe.server.extensions.lrclib.Lrclib
import cz.klucon.lumaframe.server.extensions.musicbrainz.CoverArtArchive
import cz.klucon.lumaframe.server.extensions.opensubtitles.OpenSubtitles
import cz.klucon.lumaframe.server.extensions.tmdb.Tmdb
import cz.klucon.lumaframe.server.extensions.wikipedia.WikipediaExtension

/** Built-in add-ons shipped with the server (all disabled after installation). */
object BuiltInExtensions {
    fun all(): List<Extension> = listOf(Tmdb(), CoverArtArchive(), WikipediaExtension(), Lrclib(), OpenSubtitles())
}

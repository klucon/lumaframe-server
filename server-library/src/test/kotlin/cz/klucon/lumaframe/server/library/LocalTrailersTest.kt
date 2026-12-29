/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Cinema mode: local trailers in the canonical layout. */
class LocalTrailersTest {
    @TempDir lateinit var dir: Path

    private fun file(path: String): Path =
        dir.resolve(path).also {
            Files.createDirectories(it.parent)
            Files.writeString(it, "x")
        }

    @Test
    fun `trailer next to the film and in the trailers folder`() {
        val film = file("2012 (2009)/2012 (2009).mkv")
        assertNull(LocalTrailers.find(film))
        val sub = file("2012 (2009)/trailers/Official.mp4")
        assertEquals(sub, LocalTrailers.find(film))
        val next = file("2012 (2009)/2012 (2009)-trailer.mkv")
        assertEquals(next, LocalTrailers.find(film))
        file("Avatar (2009)/Avatar (2009).mkv")
        file("Avatar (2009)/Avatar (2009)-trailer.nfo")
        assertNull(LocalTrailers.find(dir.resolve("Avatar (2009)/Avatar (2009).mkv")))
    }
}

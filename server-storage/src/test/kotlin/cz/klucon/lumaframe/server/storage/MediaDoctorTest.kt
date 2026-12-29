/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** Media Doctor: technical findings of video files from the ffprobe analysis. */
class MediaDoctorTest {
    private lateinit var db: Database

    @BeforeTest
    fun setUp() {
        db = TestDatabase.fresh()
    }

    @AfterTest
    fun tearDown() {
        if (::db.isInitialized) db.close()
    }

    private fun id(sql: String): Long =
        db.dataSource.connection.use { c ->
            c.createStatement().executeQuery("$sql RETURNING id").use {
                it.next()
                it.getLong(1)
            }
        }

    private fun movie(
        library: Long,
        title: String,
        info: String,
    ) {
        val item =
            id(
                "INSERT INTO item (library_id, kind, path, title, sort_title, seen_scan) " +
                    "VALUES ($library, 'movie', '/m/$title', '$title', '$title', 1)",
            )
        id(
            "INSERT INTO media_file (item_id, path, size_bytes, modified_at, media_info) " +
                "VALUES ($item, '/m/$title.f', 1, now(), '$info'::jsonb)",
        )
    }

    @Test
    fun findings() {
        val library = id("INSERT INTO library (name, type) VALUES ('Filmy', 'movies')")
        val aac = """[{"codec": "aac", "channels": 2}]"""
        movie(library, "ok", """{"container": "matroska", "video": {"codec": "hevc", "bitDepth": 10}, "audio": $aac}""")
        movie(library, "silent", """{"container": "mov", "video": {"codec": "h264", "bitDepth": 8}, "audio": []}""")
        movie(library, "xvid", """{"container": "avi", "video": {"codec": "mpeg4", "bitDepth": 8}, "audio": [{"codec": "mp3"}]}""")
        movie(library, "hi10p", """{"container": "matroska", "video": {"codec": "h264", "bitDepth": 10}, "audio": $aac}""")
        movie(
            library,
            "dts",
            """{"container": "matroska", "video": {"codec": "h264", "bitDepth": 8}, "audio": [{"codec": "dts"}, {"codec": "truehd"}]}""",
        )
        movie(
            library,
            "dts-aac",
            """{"container": "matroska", "video": {"codec": "h264"}, "audio": [{"codec": "dts"}, {"codec": "aac"}]}""",
        )
        movie(library, "radio", """{"container": "mp3", "video": null, "audio": [{"codec": "mp3"}]}""")

        val found = CheckQueries(db.dataSource).findings(library).groupBy({ it.code }, { it.title to it.detail })
        assertEquals(listOf("silent" to null), found["no-audio"])
        assertEquals(listOf("xvid" to "mpeg4", "hi10p" to "h264 10-bit"), found["video-transcode"])
        assertEquals(listOf("dts" to "dts, truehd"), found["audio-transcode"])
        assertEquals(listOf("xvid" to "avi"), found["container-unusual"], "only video files")
    }
}

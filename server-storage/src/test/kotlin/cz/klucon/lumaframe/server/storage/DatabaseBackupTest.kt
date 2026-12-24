/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDateTime
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DatabaseBackupTest {
    private val config = DatabaseConfig("jdbc:postgresql://db:5432/lumaframe", "lumaframe", "secret")

    private fun script(
        dir: Path,
        body: String,
    ): String {
        val file = dir.resolve("pg_dump")
        file.writeText("#!/bin/sh\n$body\n")
        file.toFile().setExecutable(true)
        return file.toString()
    }

    @Test
    fun backupGetsThePasswordFromTheEnvironmentAndKeepsTheNewestThree() {
        val dir = Files.createTempDirectory("backup-test")
        val pgDump =
            script(
                dir,
                """
                for a in "${'$'}@"; do case "${'$'}a" in --file=*) f="${'$'}{a#--file=}";; esac; done
                [ "${'$'}PGPASSWORD" = "secret" ] || { echo "no password" >&2; exit 2; }
                echo "${'$'}@" > "${'$'}f"
                """.trimIndent(),
            )
        var time = LocalDateTime.of(2026, 12, 24, 10, 0, 0)
        val backups = DatabaseBackup(config, dir.resolve("backups"), pgDump, now = { time.also { time = time.plusMinutes(1) } })
        val first = assertNotNull(backups.create("0.2.0"))
        assertEquals("lumaframe-before-0.2.0-20261224-100000.dump", first.name)
        val args = first.readText()
        assertTrue("--dbname=postgresql://db:5432/lumaframe" in args, args)
        assertTrue("secret" !in args, "the password is not on the command line")
        repeat(4) { backups.create("0.3.0+abc/1") }
        val left =
            dir
                .resolve("backups")
                .listDirectoryEntries()
                .map { it.name }
                .sorted()
        assertEquals(
            listOf(
                "lumaframe-before-0.3.0_abc_1-20261224-100200.dump",
                "lumaframe-before-0.3.0_abc_1-20261224-100300.dump",
                "lumaframe-before-0.3.0_abc_1-20261224-100400.dump",
            ),
            left,
        )
    }

    @Test
    fun failedDumpLeavesNothingBehindAndMissingProgramIsReported() {
        val dir = Files.createTempDirectory("backup-test")
        val failing = script(dir, "echo 'could not connect to server' >&2\nexit 1")
        val error = assertFailsWith<DatabaseBackupException> { DatabaseBackup(config, dir.resolve("backups"), failing).create("1.0.0") }
        assertEquals("could not connect to server", error.message)
        assertEquals(emptyList(), dir.resolve("backups").listDirectoryEntries())
        assertNull(DatabaseBackup(config, dir.resolve("backups"), dir.resolve("missing").toString()).create("1.0.0"))
        val notAFolder = dir.resolve("file").also { it.writeText("x") }
        val blocked = assertFailsWith<DatabaseBackupException> { DatabaseBackup(config, notAFolder, failing).create("1.0.0") }
        assertTrue("cannot create the folder" in blocked.message.orEmpty(), blocked.message)
    }
}

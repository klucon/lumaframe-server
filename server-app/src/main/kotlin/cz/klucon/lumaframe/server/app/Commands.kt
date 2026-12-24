/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.app

import cz.klucon.lumaframe.server.auth.PasswordRecovery
import cz.klucon.lumaframe.server.platform.AppConfig
import cz.klucon.lumaframe.server.platform.ConfigException
import cz.klucon.lumaframe.server.storage.AccountStore
import cz.klucon.lumaframe.server.storage.Database
import cz.klucon.lumaframe.server.storage.DatabaseConfig
import cz.klucon.lumaframe.server.storage.UserAdminStore
import org.slf4j.LoggerFactory
import kotlin.system.exitProcess

/** Configuration for starting the server; an administration command in [args] is executed and the process exits. */
internal fun serverConfig(args: List<String>): AppConfig {
    runCommand(args)?.let { exitProcess(it) }
    return try {
        AppConfig.load()
    } catch (e: ConfigException) {
        LoggerFactory.getLogger("cz.klucon.lumaframe.server").error(e.message)
        exitProcess(2)
    }
}

/**
 * Command-line administration commands, run inside the running container:
 * `docker exec lumaframe-server /opt/lumaframe-server/bin/lumaframe-server reset-password <username>`.
 * Returns the exit code; null = no command, start the server.
 */
internal fun runCommand(
    args: List<String>,
    out: (String) -> Unit = ::println,
): Int? {
    val command = args.firstOrNull() ?: return null
    return when (command) {
        "reset-password" -> resetPassword(args.drop(1), out)
        "help", "--help", "-h" -> usage(out, 0)
        else -> {
            out("Unknown command: $command")
            usage(out, 2)
        }
    }
}

private fun usage(
    out: (String) -> Unit,
    code: Int,
): Int {
    out("Usage: lumaframe-server [reset-password <username>]")
    out("  (no command)        starts the server")
    out("  reset-password      sets a new random password for the account and prints it")
    return code
}

private fun resetPassword(
    args: List<String>,
    out: (String) -> Unit,
): Int {
    val username = args.singleOrNull()?.takeIf { it.isNotBlank() }
    val config = if (username == null) null else loadConfig(out)
    return when {
        username == null -> usage(out, 2)
        config == null -> 2
        else -> Database(DatabaseConfig.parse(config.databaseUrl)).use { db -> reset(db, username, out) }
    }
}

private fun loadConfig(out: (String) -> Unit): AppConfig? {
    Logging.setLevel("WARN")
    return try {
        AppConfig.load()
    } catch (e: ConfigException) {
        out(e.message ?: "Invalid configuration")
        null
    }
}

private fun reset(
    db: Database,
    username: String,
    out: (String) -> Unit,
): Int {
    val recovery = PasswordRecovery(UserAdminStore(db.dataSource), AccountStore(db.dataSource))
    return when (val result = recovery.reset(username)) {
        is PasswordRecovery.Result.Reset -> {
            out("New password for account ${result.user.username}: ${result.password}")
            if (result.wasDisabled) out("The account was disabled – it is enabled again.")
            out("All sessions of the account were ended. After signing in, change the password in My account.")
            0
        }
        PasswordRecovery.Result.NotFound -> {
            out("Account \"$username\" does not exist. Accounts: ${recovery.usernames().joinToString()}")
            1
        }
    }
}

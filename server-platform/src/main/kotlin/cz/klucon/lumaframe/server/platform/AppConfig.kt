/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.platform

import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties

/** Invalid configuration; contains all problems found at once. */
class ConfigException(
    val problems: List<String>,
) : IllegalStateException("Invalid configuration:\n" + problems.joinToString("\n") { " - $it" })

/**
 * Server configuration. Sources in order of priority: `LUMAFRAME_*` environment variables,
 * the `lumaframe.properties` file in the configuration folder, default values.
 * Nothing is hard-coded: every value can be overridden.
 */
data class AppConfig(
    val port: Int,
    /** Address the server listens on; by default all IPv4 interfaces (LAN and internet through a proxy). */
    val bindAddress: String,
    /** Public server address (for example https://media.example.com) for links and reachability checks; optional. */
    val publicUrl: String?,
    /** Reverse proxies whose X-Forwarded-For header is trusted (IP or CIDR). */
    val trustedProxies: List<IpRange>,
    val databaseUrl: String,
    val configDir: Path,
    val cacheDir: Path,
    val logLevel: String,
    /** The ffprobe program for technical file analysis; jellyfin-ffmpeg in the image. */
    val ffprobe: String = DEFAULT_FFPROBE,
    /** The ffmpeg program for transcoding during playback. */
    val ffmpeg: String = DEFAULT_FFMPEG,
    /** Announcing the server on the local network via mDNS / DNS-SD (`_lumaframe._tcp`). */
    val discovery: Boolean = true,
    /** A database backup (pg_dump into `<config>/backups`) before a new version migrates the schema. */
    val backupBeforeMigration: Boolean = true,
    /** The pg_dump program for the backup before a migration; the PostgreSQL client in the image. */
    val pgDump: String = DEFAULT_PG_DUMP,
    /** A daily check for a new release (one request to GitHub, nothing is sent); shown in the administration. */
    val updateCheck: Boolean = true,
) {
    override fun toString(): String =
        "AppConfig(port=$port, bindAddress=$bindAddress, publicUrl=$publicUrl, trustedProxies=$trustedProxies, " +
            "databaseUrl=${Redaction.redact(
                databaseUrl,
            )}, configDir=$configDir, cacheDir=$cacheDir, logLevel=$logLevel, ffprobe=$ffprobe, discovery=$discovery, " +
            "backupBeforeMigration=$backupBeforeMigration, updateCheck=$updateCheck)"

    companion object {
        const val DEFAULT_PORT = 8095
        const val DEFAULT_BIND_ADDRESS = "0.0.0.0"
        const val DEFAULT_CONFIG_DIR = "/config"
        const val DEFAULT_CACHE_DIR = "/cache"
        const val DEFAULT_FFPROBE = "ffprobe"
        const val DEFAULT_FFMPEG = "ffmpeg"
        const val DEFAULT_PG_DUMP = "pg_dump"
        const val CONFIG_FILE = "lumaframe.properties"
        private const val MAX_PORT = 65535
        private val LOG_LEVELS = setOf("TRACE", "DEBUG", "INFO", "WARN", "ERROR")
        private val PUBLIC_URL = Regex("^https?://[^/\\s]+(/\\S*)?$")

        /** Loads and validates the configuration; the folders must exist and be writable. */
        fun load(env: Map<String, String> = System.getenv()): AppConfig {
            val problems = mutableListOf<String>()
            val configDir = Path.of(env["LUMAFRAME_CONFIG_DIR"]?.takeIf { it.isNotBlank() } ?: DEFAULT_CONFIG_DIR)
            val file = readFile(configDir.resolve(CONFIG_FILE), problems)
            val value: (String) -> String? = { key -> env[key]?.takeIf { it.isNotBlank() } ?: file[key]?.takeIf { it.isNotBlank() } }
            val databaseUrl =
                value("LUMAFRAME_DATABASE_URL") ?: "".also {
                    problems += "LUMAFRAME_DATABASE_URL is missing (e.g. postgresql://lumaframe:password@lumaframe-db:5432/lumaframe)"
                }
            val cacheDir = Path.of(value("LUMAFRAME_CACHE_DIR") ?: DEFAULT_CACHE_DIR)
            val logLevel = (value("LUMAFRAME_LOG_LEVEL") ?: "INFO").uppercase()
            if (logLevel !in LOG_LEVELS) problems += "LUMAFRAME_LOG_LEVEL must be one of ${LOG_LEVELS.joinToString()} (given: $logLevel)"
            val port = parsePort(value("LUMAFRAME_PORT"), problems)
            val bindAddress = value("LUMAFRAME_BIND_ADDRESS") ?: DEFAULT_BIND_ADDRESS
            if (!isIpLiteral(bindAddress)) {
                problems +=
                    "LUMAFRAME_BIND_ADDRESS must be an IP address, for example 0.0.0.0 or :: (given: $bindAddress)"
            }
            val publicUrl = parsePublicUrl(value("LUMAFRAME_PUBLIC_URL"), problems)
            val trustedProxies = parseProxies(value("LUMAFRAME_TRUSTED_PROXIES"), problems)
            checkWritableDir("LUMAFRAME_CONFIG_DIR", configDir, problems)
            checkWritableDir("LUMAFRAME_CACHE_DIR", cacheDir, problems)
            val discovery = parseSwitch("LUMAFRAME_DISCOVERY", value("LUMAFRAME_DISCOVERY"), problems)
            val backup = parseSwitch("LUMAFRAME_BACKUP_BEFORE_MIGRATION", value("LUMAFRAME_BACKUP_BEFORE_MIGRATION"), problems)
            val updateCheck = parseSwitch("LUMAFRAME_UPDATE_CHECK", value("LUMAFRAME_UPDATE_CHECK"), problems)
            if (problems.isNotEmpty()) throw ConfigException(problems)
            val ffprobe = value("LUMAFRAME_FFPROBE") ?: DEFAULT_FFPROBE
            val ffmpeg = value("LUMAFRAME_FFMPEG") ?: DEFAULT_FFMPEG
            return AppConfig(
                port,
                bindAddress,
                publicUrl,
                trustedProxies,
                databaseUrl,
                configDir,
                cacheDir,
                logLevel,
                ffprobe,
                ffmpeg,
                discovery,
                backup,
                value("LUMAFRAME_PG_DUMP") ?: DEFAULT_PG_DUMP,
                updateCheck,
            )
        }

        private fun parseSwitch(
            name: String,
            raw: String?,
            problems: MutableList<String>,
        ): Boolean =
            when (raw?.lowercase()) {
                null, "on", "true", "1", "yes" -> true
                "off", "false", "0", "no" -> false
                else -> true.also { problems += "$name must be on or off (given: $raw)" }
            }

        private fun parsePort(
            raw: String?,
            problems: MutableList<String>,
        ): Int {
            if (raw == null) return DEFAULT_PORT
            val port = raw.toIntOrNull()?.takeIf { it in 1..MAX_PORT }
            if (port == null) problems += "LUMAFRAME_PORT must be a number 1–$MAX_PORT (given: $raw)"
            return port ?: DEFAULT_PORT
        }

        private fun parsePublicUrl(
            raw: String?,
            problems: MutableList<String>,
        ): String? {
            val url = raw?.trimEnd('/')
            if (url != null &&
                !PUBLIC_URL.matches(url)
            ) {
                problems += "LUMAFRAME_PUBLIC_URL must start with http:// or https:// (given: $url)"
            }
            return url
        }

        private fun parseProxies(
            raw: String?,
            problems: MutableList<String>,
        ): List<IpRange> =
            raw
                ?.split(',')
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?.mapNotNull { item ->
                    IpRange.parse(item).also { if (it == null) problems += "LUMAFRAME_TRUSTED_PROXIES: invalid IP or CIDR '$item'" }
                }.orEmpty()

        private fun isIpLiteral(value: String): Boolean = IpRange.parse(value)?.prefix == IpRange.fullPrefix(value)

        private fun readFile(
            path: Path,
            problems: MutableList<String>,
        ): Map<String, String> {
            if (!Files.isRegularFile(path)) return emptyMap()
            return runCatching {
                val props = Properties()
                Files.newBufferedReader(path).use(props::load)
                props.stringPropertyNames().associateWith { props.getProperty(it).trim() }
            }.getOrElse {
                problems += "Cannot read file $path: ${it.message}"
                emptyMap()
            }
        }

        private fun checkWritableDir(
            key: String,
            dir: Path,
            problems: MutableList<String>,
        ) {
            // The server does not create the folders: in a container they are mounted volumes and their absence is a deployment error.
            when {
                !Files.isDirectory(dir) -> problems += "$key: folder $dir does not exist (mount a volume in Docker)"
                !Files.isWritable(dir) -> problems += "$key: folder $dir is not writable (check its owner and the user: setting)"
            }
        }
    }
}

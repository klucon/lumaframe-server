/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.app

import cz.klucon.lumaframe.server.api.UpdateResponse
import cz.klucon.lumaframe.server.platform.AppConfig
import cz.klucon.lumaframe.server.storage.Database
import cz.klucon.lumaframe.server.storage.DatabaseBackup
import cz.klucon.lumaframe.server.storage.DatabaseBackupException
import cz.klucon.lumaframe.server.storage.DatabaseConfig
import cz.klucon.lumaframe.server.storage.EventText
import cz.klucon.lumaframe.server.storage.SetupStore
import cz.klucon.lumaframe.server.storage.SortCollation
import cz.klucon.lumaframe.server.storage.TaskSchedule
import cz.klucon.lumaframe.server.storage.TaskScheduler
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.LocalTime
import kotlin.system.exitProcess

private val log = LoggerFactory.getLogger("cz.klucon.lumaframe.server")

/** Connects to the database, backs it up when this version brings migrations, and migrates it; returns the number of migrations. */
internal fun openDatabase(
    config: AppConfig,
    version: String,
): Pair<Database, Int> {
    val databaseConfig = DatabaseConfig.parse(config.databaseUrl)
    val db = Database(databaseConfig)
    backupBeforeMigration(db, databaseConfig, config, version)
    val executed = db.migrate()
    // Sorting of titles follows the stored server language from the start; SetupStore keeps it in sync on change.
    SortCollation.use(SetupStore(db.dataSource).setting(SortCollation.SERVER_LANGUAGE))
    return db to executed
}

/**
 * Before a new version migrates an existing database, a backup is written to `<config>/backups` (the newest three are
 * kept). A failed backup stops the start, so the schema is never changed without a way back.
 */
internal fun backupBeforeMigration(
    db: Database,
    databaseConfig: DatabaseConfig,
    config: AppConfig,
    version: String,
) {
    if (!config.backupBeforeMigration || !db.upgradePending()) return
    val backups = config.configDir.resolve("backups")
    try {
        val file = DatabaseBackup(databaseConfig, backups, config.pgDump).create(version)
        if (file == null) {
            log.warn("{} is not installed – the database is migrated without a backup", config.pgDump)
        } else {
            log.info("Database backup before the migration: {}", file)
        }
    } catch (e: DatabaseBackupException) {
        log.error(
            "The database backup before the migration failed: {}. Nothing was changed. Check that {} is writable and " +
                "has free space, or set LUMAFRAME_BACKUP_BEFORE_MIGRATION=false to migrate without a backup.",
            e.message,
            backups,
        )
        exitProcess(1)
    }
}

/** The latest release as stored by the check. */
@Serializable
internal data class StoredRelease(
    val version: String,
    val url: String,
    val publishedAt: String? = null,
)

@Serializable
private data class GithubRelease(
    @SerialName("tag_name") val tag: String,
    @SerialName("html_url") val url: String,
    @SerialName("published_at") val publishedAt: String? = null,
    val draft: Boolean = false,
    val prerelease: Boolean = false,
)

/**
 * The daily check for a new release: one anonymous request to the GitHub releases API, nothing about the server is sent
 * except the User-Agent with the version. The result is shown in Administration → Server status.
 */
internal class UpdateCheck(
    private val store: SetupStore,
    private val version: String,
    private val userAgent: String,
    private val url: String = RELEASES_URL,
    private val http: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(TIMEOUT_SECONDS)).build(),
) {
    fun check(): EventText {
        val request =
            HttpRequest
                .newBuilder(URI(url))
                .timeout(Duration.ofSeconds(TIMEOUT_SECONDS))
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", userAgent)
                .GET()
                .build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        check(response.statusCode() == HTTP_OK) { "the release server answered HTTP ${response.statusCode()}" }
        val release = JSON.decodeFromString(GithubRelease.serializer(), response.body())
        check(!release.draft && !release.prerelease) { "the latest release is not final" }
        val latest = StoredRelease(release.tag.removePrefix("v"), release.url, release.publishedAt)
        store.setSetting(KEY, JSON.encodeToString(StoredRelease.serializer(), latest))
        return if (isNewer(latest.version, version)) {
            EventText.of("task.update-available", "version {version} is available", "version" to latest.version)
        } else {
            EventText.of("task.up-to-date", "up to date ({version})", "version" to version)
        }
    }

    /** A newer release found by the last check; null = up to date or not checked yet. */
    fun available(): UpdateResponse? =
        store
            .setting(KEY)
            ?.let { runCatching { JSON.decodeFromString(StoredRelease.serializer(), it) }.getOrNull() }
            ?.takeIf { isNewer(it.version, version) }
            ?.let { UpdateResponse(it.version, it.url, it.publishedAt) }

    companion object {
        const val TASK = "update-check"
        const val KEY = "update.latest"
        const val RELEASES_URL = "https://api.github.com/repos/klucon/lumaframe-server/releases/latest"
        private const val TIMEOUT_SECONDS = 20L
        private const val HTTP_OK = 200
        private val JSON = Json { ignoreUnknownKeys = true }
    }
}

/** The daily update check registered as a scheduled task; null = turned off in the configuration. */
internal fun updateCheck(
    config: AppConfig,
    db: Database,
    version: String,
    userAgent: String,
    tasks: TaskScheduler,
): UpdateCheck? {
    if (!config.updateCheck) return null
    val check = UpdateCheck(SetupStore(db.dataSource), version, userAgent)
    tasks.register(UpdateCheck.TASK, TaskSchedule.Daily(LocalTime.of(CHECK_HOUR, CHECK_MINUTE))) { check.check() }
    return check
}

private const val CHECK_HOUR = 6
private const val CHECK_MINUTE = 15

/**
 * Semantic versions: true when [candidate] is newer than [current]. Build metadata (`+abc`) is ignored and a
 * pre-release (`1.0.0-dev`) is older than the release itself. An unreadable version is never newer.
 */
internal fun isNewer(
    candidate: String,
    current: String,
): Boolean {
    val a = Version.parse(candidate)
    val b = Version.parse(current)
    return a != null && (b == null || a > b)
}

private data class Version(
    val numbers: List<Int>,
    val preRelease: String?,
) : Comparable<Version> {
    override fun compareTo(other: Version): Int {
        for (i in 0 until maxOf(numbers.size, other.numbers.size)) {
            val difference = numbers.getOrElse(i) { 0 } - other.numbers.getOrElse(i) { 0 }
            if (difference != 0) return difference
        }
        return when {
            preRelease == other.preRelease -> 0
            preRelease == null -> 1
            other.preRelease == null -> -1
            else -> preRelease.compareTo(other.preRelease)
        }
    }

    companion object {
        private val PATTERN = Regex("""^v?(\d+(?:\.\d+)*)(?:-([0-9A-Za-z.-]+))?(?:\+.*)?$""")

        fun parse(text: String): Version? =
            PATTERN.matchEntire(text.trim())?.let { m ->
                Version(m.groupValues[1].split('.').map { it.toInt() }, m.groupValues[2].ifEmpty { null })
            }
    }
}

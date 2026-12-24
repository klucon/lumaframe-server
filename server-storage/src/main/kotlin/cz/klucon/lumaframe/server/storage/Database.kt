/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.flywaydb.core.Flyway
import org.flywaydb.core.api.MigrationState
import javax.sql.DataSource

/** The database schema is newer than this server (a downgrade attempt). The server must not start. */
class SchemaNewerThanServerException(
    message: String,
) : IllegalStateException(message)

/** The PostgreSQL connection with a connection pool and schema migrations. */
class Database(
    config: DatabaseConfig,
    poolSize: Int = DEFAULT_POOL_SIZE,
) : AutoCloseable {
    val dataSource: DataSource =
        HikariDataSource(
            HikariConfig().apply {
                jdbcUrl = config.jdbcUrl
                username = config.user
                password = config.password
                maximumPoolSize = poolSize
                poolName = "lumaframe"
            },
        )

    private val flyway: Flyway =
        Flyway
            .configure()
            .dataSource(dataSource)
            .locations("classpath:db/migration")
            .load()

    /** True when the database already has a schema and this server version brings migrations it has not run yet. */
    fun upgradePending(): Boolean {
        val info = flyway.info()
        return info.applied().isNotEmpty() && info.pending().isNotEmpty()
    }

    /**
     * Runs missing migrations. When the database contains migrations this server does not know
     * (a newer server version was used), it refuses to continue instead of damaging the data.
     */
    fun migrate(): Int {
        val unknown = flyway.info().all().filter { it.state == MigrationState.FUTURE_SUCCESS || it.state == MigrationState.FUTURE_FAILED }
        if (unknown.isNotEmpty()) {
            throw SchemaNewerThanServerException(
                "The database has a newer schema (version ${unknown.joinToString { it.version.toString() }}) than this server. " +
                    "Run a newer server version, or restore the database from a backup taken before the upgrade.",
            )
        }
        return flyway.migrate().migrationsExecuted
    }

    /** Checks that the database responds. */
    fun isHealthy(): Boolean =
        runCatching {
            dataSource.connection.use { it.isValid(HEALTH_TIMEOUT_SECONDS) }
        }.getOrDefault(false)

    override fun close() {
        (dataSource as HikariDataSource).close()
    }

    private companion object {
        const val DEFAULT_POOL_SIZE = 10
        const val HEALTH_TIMEOUT_SECONDS = 2
    }
}

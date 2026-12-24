/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.app

import cz.klucon.lumaframe.server.library.writer.MediaWriter
import cz.klucon.lumaframe.server.platform.AppConfig
import cz.klucon.lumaframe.server.storage.CatalogQueries
import cz.klucon.lumaframe.server.storage.Database
import cz.klucon.lumaframe.server.storage.WritePlanStore

/** Media manager metadata writing with a backup in the configuration directory. */
internal fun mediaWriter(
    db: Database,
    config: AppConfig,
) = MediaWriter(CatalogQueries(db.dataSource), WritePlanStore(db.dataSource), config.configDir.resolve("backups/media-manager"))

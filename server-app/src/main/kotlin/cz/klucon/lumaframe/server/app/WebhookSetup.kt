/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.app

import cz.klucon.lumaframe.server.api.CatalogContext
import cz.klucon.lumaframe.server.api.WebhookDispatcher
import cz.klucon.lumaframe.server.api.WebhookService
import cz.klucon.lumaframe.server.domain.ServerInfo
import cz.klucon.lumaframe.server.storage.Database
import cz.klucon.lumaframe.server.storage.WebhookFeedQueries
import cz.klucon.lumaframe.server.storage.WebhookStore

/** Webhooks: events go to the targets set in Administration → Webhooks. */
internal fun webhooks(
    db: Database,
    info: ServerInfo,
    catalog: CatalogContext,
): WebhookService {
    val store = WebhookStore(db.dataSource)
    val service = WebhookService(store, WebhookFeedQueries(db.dataSource), WebhookDispatcher(store, { info.name }))
    catalog.playbackLog?.events = service.playback
    service.start()
    Runtime.getRuntime().addShutdownHook(Thread(service::stop))
    return service
}

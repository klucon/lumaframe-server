/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions

import cz.klucon.lumaframe.server.storage.EventText
import cz.klucon.lumaframe.server.storage.PersonCandidate
import cz.klucon.lumaframe.server.storage.PersonDetails
import cz.klucon.lumaframe.server.storage.PersonStore
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Optional
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Person details: biography, birth date and place and a photo – in advance, in the background, once for each person
 * (a central record by the provider ID). Photos in `/cache/people`; nothing is written to the media folders.
 * The biography in the server's metadata language; reloaded after it changes.
 */
class PeopleDetails(
    private val registry: ExtensionRegistry,
    private val store: PersonStore,
    cacheDir: Path,
) {
    private val log = LoggerFactory.getLogger(PeopleDetails::class.java)
    private val dir = cacheDir.resolve("people")
    private val wake = Semaphore(0)

    @Volatile private var running = false

    fun start() {
        running = true
        Thread(::loop, "people-details")
            .apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }.start()
    }

    fun wake() = wake.release()

    private fun loop() {
        while (running) {
            runCatching { runOnce() }.onFailure { log.warn("People details failed: {}", it.toString()) }
            wake.tryAcquire(INTERVAL_HOURS, TimeUnit.HOURS)
            wake.drainPermits()
        }
    }

    /** Walks people without details; returns the number processed. A provider outage ends the pass. */
    fun runOnce(): Int {
        val providers =
            registry
                .active(MetadataProvider::class.java, null)
                .filter { (p, ctx) -> p.peopleEnabled(ctx) }
                .associateBy { it.first.manifest.id }
        val language =
            providers.values
                .firstOrNull()
                ?.second
                ?.language
        val done = if (language == null) 0 else pass(providers, language)
        if (done > 0) log.info("People details: loaded {}", done)
        return done
    }

    private fun pass(
        providers: Map<String, Pair<MetadataProvider, ExtensionContext>>,
        language: String,
    ): Int {
        var done = 0
        var failed = false
        val seen = mutableSetOf<Long>()
        var batch = store.candidates(language, BATCH)
        val pool = Executors.newFixedThreadPool(PARALLEL)
        try {
            while (batch.isNotEmpty() && !failed) {
                // Several people at once (TMDB and Wikimedia tolerate mild concurrency); an outage ends the pass after the batch.
                val tasks =
                    batch.filter { it.provider in providers }.map { person ->
                        Callable {
                            val (provider, context) = providers.getValue(person.provider)
                            fill(person, provider, context, language)
                        }
                    }
                val results = pool.invokeAll(tasks).map { runCatching { it.get() }.getOrDefault(false) }
                done += results.count { it }
                failed = results.any { !it }
                batch.forEach { seen += it.id }
                batch = if (batch.size < BATCH) emptyList() else store.candidates(language, BATCH).filter { it.id !in seen }
            }
        } finally {
            pool.shutdown()
        }
        return done
    }

    /** false = provider error (retried next time). */
    private fun fill(
        person: PersonCandidate,
        provider: MetadataProvider,
        context: ExtensionContext,
        language: String,
    ): Boolean {
        val found =
            registry.call(
                provider,
                EventText.of("addon.op.person", "Person: {name}", "name" to person.name),
            ) { java.util.Optional.ofNullable(provider.person(person.providerId, context)) }
        val details = found?.orElse(null)?.let { enriched(it, provider.manifest.id, language) ?: return false }
        val photo = details?.profileUrl?.let { url -> runCatching { download(context, url, person) }.getOrNull() }
        if (found != null) store.saveDetails(person.id, details, photo, language)
        return found != null
    }

    /**
     * Biography and birthplace from the enrichment add-ons of the base add-on [base]: the biography order is the
     * base add-on in the metadata language → enrichment in the metadata language → base in English → enrichment in English.
     * null = an enrichment add-on error (the person is retried next time).
     */
    internal fun enriched(
        details: PersonDetails,
        base: String,
        language: String,
    ): PersonDetails? {
        val qid = details.wikidataId ?: return details
        return registry.enrichers(base).fold(details as PersonDetails?) { acc, (ext, context) ->
            acc?.let { enrichedBy(it, ext, context, qid, language) }
        }
    }

    private fun enrichedBy(
        details: PersonDetails,
        ext: EnrichmentProvider,
        context: ExtensionContext,
        qid: String,
        language: String,
    ): PersonDetails? {
        fun ask(lang: String) =
            registry.call(ext, EventText.of("addon.op.person", "Person: {name}", "name" to details.name)) {
                Optional.ofNullable(ext.enrich(EnrichmentRequest("person", mapOf("wikidata" to qid), lang), context))
            }
        val needsLocal = details.biographyLanguage != language
        val local = (if (needsLocal || language != "en") ask(language) else Optional.empty()) ?: return null
        var out = details
        local.orElse(null)?.let { e ->
            if (needsLocal && e.text != null) out = out.withBiography(e)
            if (e.birthplace != null) out = out.copy(birthplace = e.birthplace)
        }
        val english = if (out.biography == null && language != "en") ask("en") else Optional.empty()
        return english?.let { found -> found.orElse(null)?.takeIf { it.text != null }?.let { out.withBiography(it) } ?: out }
    }

    private fun PersonDetails.withBiography(e: Enrichment) =
        copy(biography = e.text, biographyLanguage = e.language, biographySource = e.source, biographyUrl = e.url)

    private fun download(
        context: ExtensionContext,
        url: String,
        person: PersonCandidate,
    ): String? {
        val r = context.http.get(url)
        val ext =
            when {
                r.status != OK -> null
                r.contentType?.startsWith("image/jpeg") == true -> "jpg"
                r.contentType?.startsWith("image/png") == true -> "png"
                r.contentType?.startsWith("image/webp") == true -> "webp"
                else -> null
            } ?: return null
        Files.createDirectories(dir)
        val name = "${person.provider}-${person.providerId.filter { it.isLetterOrDigit() }}"
        val target = dir.resolve("$name.$ext")
        val tmp = dir.resolve("$name.tmp")
        Files.write(tmp, r.body)
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        return target.toString()
    }

    private companion object {
        const val BATCH = 200
        const val PARALLEL = 4

        /** A safeguard; the regular pass is started by the task scheduler through [wake]. */
        const val INTERVAL_HOURS = 168L
        const val OK = 200
    }
}

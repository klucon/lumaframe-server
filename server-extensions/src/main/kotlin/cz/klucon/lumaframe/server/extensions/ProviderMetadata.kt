/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions

import cz.klucon.lumaframe.server.domain.Library
import cz.klucon.lumaframe.server.storage.EventText
import cz.klucon.lumaframe.server.storage.MetadataCandidate
import cz.klucon.lumaframe.server.storage.PersonStore
import cz.klucon.lumaframe.server.storage.ProviderMetadataStore
import cz.klucon.lumaframe.server.storage.ProviderRecord
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.slf4j.LoggerFactory
import java.util.Optional
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Metadata from add-ons: fills in the description, genres, ratings… of movies and series in the library's metadata language.
 * Runs in the background after a scan, after an add-on change and once every 6 hours; stores into the server database (the scan
 * does not delete it), writes nothing to the media folders.
 */
class ProviderMetadata(
    private val registry: ExtensionRegistry,
    private val store: ProviderMetadataStore,
    private val libraries: () -> List<Library>,
    /** Cast and crew; null = no people. */
    private val people: PersonStore? = null,
    /** After a pass (loading person details). */
    private val onFilled: () -> Unit = {},
) {
    private val log = LoggerFactory.getLogger(ProviderMetadata::class.java)
    private val wake = Semaphore(0)

    @Volatile private var running = false

    fun start() {
        running = true
        val previous = registry.onChanged
        registry.onChanged = { id ->
            previous(id)
            store.markStale(id)
            wake()
        }
        Thread(::loop, "provider-metadata")
            .apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }.start()
    }

    fun wake() = wake.release()

    private fun loop() {
        while (running) {
            runCatching { runOnce() }.onFailure { log.warn("Add-on metadata failed: {}", it.toString()) }
            runCatching(onFilled)
            wake.tryAcquire(INTERVAL_HOURS, TimeUnit.HOURS)
            wake.drainPermits()
        }
    }

    /** One pass through the libraries; returns the number of items with metadata found. */
    fun runOnce(): Int {
        val down = mutableSetOf<String>()
        return libraries().sumOf { library ->
            val providers = registry.active(MetadataProvider::class.java, library).filter { (p, ctx) -> p.metadataEnabled(ctx) }
            if (providers.isEmpty()) 0 else fill(library, providers, down)
        }
    }

    private fun fill(
        library: Library,
        providers: List<Pair<MetadataProvider, ExtensionContext>>,
        down: MutableSet<String>,
    ): Int {
        val language = providers.first().second.language
        var found = 0
        // In batches while something remains; an item without a stored result (outage) is not retried in the same pass.
        val done = mutableSetOf<Long>()
        var batch = store.candidates(library.id, language, BATCH)
        while (batch.isNotEmpty() && providers.any { it.first.manifest.id !in down }) {
            for (candidate in batch) {
                done += candidate.itemId
                if (fillItem(candidate, providers, down, language)) found++
            }
            batch = if (batch.size < BATCH) emptyList() else store.candidates(library.id, language, BATCH).filter { it.itemId !in done }
        }
        if (found > 0) log.info("Add-on metadata: library {}, found {}", library.name, found)
        return found
    }

    /** Loads the metadata of one item right away (after a manual assignment); true = the provider knows the title. */
    fun refresh(itemId: Long): Boolean {
        val found = store.candidate(itemId)
        val library = found?.let { (libraryId, _) -> libraries().firstOrNull { it.id == libraryId } }
        val providers =
            library
                ?.let {
                    registry.active(MetadataProvider::class.java, it).filter { (p, ctx) ->
                        p.metadataEnabled(ctx)
                    }
                }.orEmpty()
        val language = providers.firstOrNull()?.second?.language
        val result = found != null && language != null && fillItem(found.second, providers, mutableSetOf(), language)
        runCatching(onFilled)
        return result
    }

    /** The first provider that knows the title stores its metadata; when none does, "not found" is stored. */
    private fun fillItem(
        candidate: MetadataCandidate,
        providers: List<Pair<MetadataProvider, ExtensionContext>>,
        down: MutableSet<String>,
        language: String,
    ): Boolean {
        val seasons = if (candidate.kind == "series") store.seasons(candidate.itemId) else emptyList()
        val request = MetadataRequest(candidate.kind, candidate.title, candidate.year, candidate.ids, seasons, candidate.creator)
        var failed = false
        for ((provider, context) in providers) {
            val id = provider.manifest.id
            if (id in down) {
                failed = true
                continue
            }
            val result =
                registry.call(
                    provider,
                    EventText.of("addon.op.metadata", "Metadata: {title}", "title" to candidate.title),
                ) { Optional.ofNullable(provider.metadata(request, context)) }
            if (result == null) {
                failed = true
                down += id // the error is already in the add-on log
            } else if (result.isPresent) {
                // A description from an enrichment add-on; its outage = retry next time, like a provider outage.
                val described = described(result.get(), id, candidate.kind, language)
                if (described == null) {
                    failed = true
                    down += id
                } else {
                    save(
                        candidate.itemId,
                        ProviderRecord(id, described.providerId, language, provider.overrideNfo(context), "{}"),
                        described,
                    )
                    return true
                }
            }
        }
        // A service error is not remembered as "not found" – it is retried at the next run.
        if (!failed) {
            store.save(
                candidate.itemId,
                ProviderRecord(
                    providers
                        .first()
                        .first.manifest.id,
                    null,
                    language,
                    false,
                    "{}",
                ),
            )
        }
        return false
    }

    /**
     * Description of an artist or album from the enrichment add-ons of the base add-on [base] by Wikidata ID,
     * in the metadata language, otherwise in English; a description from the provider or the NFO wins. null = enrichment error.
     */
    internal fun described(
        result: MetadataResult,
        base: String,
        kind: String,
        language: String,
    ): MetadataResult? {
        val qid = (result.fields["wikidata"] as? JsonPrimitive)?.contentOrNull
        return if (qid == null || kind !in DESCRIBED || "plot" in result.fields) result else describe(result, base, kind, language, qid)
    }

    private fun describe(
        result: MetadataResult,
        base: String,
        kind: String,
        language: String,
        qid: String,
    ): MetadataResult? {
        var found: Enrichment? = null
        for ((ext, context) in registry.enrichers(base)) {
            for (lang in listOf(language, "en").distinct()) {
                if (found != null) break
                val answer =
                    registry.call(ext, EventText.of("addon.op.plot", "Plot: {id}", "id" to result.providerId)) {
                        Optional.ofNullable(ext.enrich(EnrichmentRequest(kind, mapOf("wikidata" to qid), lang), context))
                    } ?: return null
                found = answer.orElse(null)?.takeIf { it.text != null }
            }
        }
        return found?.let { e ->
            result.copy(
                fields =
                    result.fields +
                        listOfNotNull(
                            "plot" to JsonPrimitive(e.text),
                            "plotSource" to JsonPrimitive(e.source),
                            "plotLanguage" to JsonPrimitive(e.language),
                            e.url?.let { "plotUrl" to JsonPrimitive(it) },
                        ),
            )
        } ?: result
    }

    private fun save(
        itemId: Long,
        base: ProviderRecord,
        result: MetadataResult,
    ) {
        store.save(itemId, base.copy(fieldsJson = json(result.fields)))
        val children = result.seasons.isNotEmpty() || result.episodes.isNotEmpty() || result.episodeCredits.isNotEmpty()
        val targets = if (children) store.episodeTargets(itemId) else emptyList()
        if (result.seasons.isNotEmpty() || result.episodes.isNotEmpty()) {
            val fields = mutableMapOf<Long, String>()
            store.seasonIds(itemId).forEach { (number, ids) -> result.seasons[number]?.let { f -> ids.forEach { fields[it] = json(f) } } }
            // An episode by manual assignment or by the numbers from the file; a file with several episodes gets joined data.
            targets.forEach { t -> EpisodeFields.merge(t.numbers.mapNotNull(result.episodes::get))?.let { fields[t.itemId] = json(it) } }
            store.saveFields(base, fields)
            store.clear(targets.map { it.itemId }.filter { it !in fields })
        }
        val people = people ?: return
        people.saveCredits(itemId, base.provider, result.credits)
        targets.forEach { t ->
            val credits =
                t.numbers.flatMap { result.episodeCredits[it].orEmpty() }.distinctBy {
                    listOf(
                        it.providerId,
                        it.kind,
                        it.job,
                        it.character,
                    )
                }
            if (credits.isNotEmpty()) people.saveCredits(t.itemId, base.provider, credits)
        }
    }

    private fun json(fields: Map<String, JsonElement>) = JsonObject(fields).toString()

    private companion object {
        /** Item kinds for which enrichment add-ons provide a description. */
        val DESCRIBED = setOf("artist", "album")
        const val BATCH = 200

        /** A safeguard; the regular pass is started by the task scheduler through [wake]. */
        const val INTERVAL_HOURS = 168L
    }
}

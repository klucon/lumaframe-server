/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.ProfileService
import cz.klucon.lumaframe.server.storage.PersonCredit
import cz.klucon.lumaframe.server.storage.PersonStore
import cz.klucon.lumaframe.server.storage.StoredPersonRecord
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

@Serializable
data class PersonDetailResponse(
    val id: Long,
    val name: String,
    val image: String?,
    /** ISO date (YYYY-MM-DD) */
    val birthday: String?,
    val deathday: String?,
    val birthplace: String?,
    val biography: String?,
    /** The main department (TMDB: Acting, Directing …) */
    val knownFor: String?,
    /** 0 not specified, 1 female, 2 male, 3 non-binary */
    val gender: Int?,
    /** The person's TMDB ID (link to the profile) */
    val providerId: String,
    val credits: List<PersonCreditResponse>,
    /** The biography language (ISO 639-1). */
    val biographyLanguage: String?,
    /** The biography is not in the metadata language (English fallback). */
    val biographyFallback: Boolean,
    /** tmdb | wikipedia */
    val biographySource: String?,
    /** A link to the biography source (Wikipedia). */
    val biographyUrl: String?,
    /** The complete filmography (including titles outside the library); empty when the add-on does not provide it. */
    val filmography: List<FilmographyResponse>,
)

@Serializable
data class FilmographyResponse(
    /** movie | tv */
    val mediaType: String,
    val providerId: String,
    val title: String,
    val year: Int?,
    val roles: List<String>,
    val jobs: List<String>,
    /** The number of series episodes with a credit (null = not specified). */
    val episodes: Int?,
    /** The title in the library (null = outside the library). */
    val itemId: Long?,
)

@Serializable
data class PersonCreditResponse(
    val item: ItemSummaryResponse,
    /** Roles the person plays in the title. */
    val roles: List<String>,
    /** Crew jobs (TMDB: Director, Screenplay …). */
    val jobs: List<String>,
    /** The number of series episodes with the person's credit (0 = the title itself). */
    val episodes: Int,
)

/** The person page: details and titles from libraries the session may see. */
fun Route.personRoutes(
    catalog: CatalogContext,
    people: PersonStore,
    profiles: ProfileService,
    auth: AuthService,
) {
    get("/api/v1/people/{id}") {
        val visible = call.visibleLibraries(auth, profiles) ?: return@get
        val person = call.parameters["id"]?.toLongOrNull()?.let(people::person)
        val credits = person?.let { people.credits(it.id, visible) }.orEmpty()
        if (person == null || credits.isEmpty()) {
            return@get call.respondProblem(HttpStatusCode.NotFound, "not-found", "The person does not exist", "person")
        }
        val titles = people.titles(credits.map { it.titleId }.toSet()).associateBy { it.id }
        val grouped =
            credits.groupBy { it.titleId }.mapNotNull { (id, list) -> titles[id]?.let { it to list } }.sortedWith(
                compareByDescending<Pair<cz.klucon.lumaframe.server.storage.ItemSummary, List<PersonCredit>>> { it.first.year ?: 0 }
                    .thenBy { it.first.title },
            )
        call.respond(
            PersonDetailResponse(
                person.id,
                person.name,
                person.photoPath?.let { "/api/v1/people/${person.id}/image" },
                person.birthday?.toString(),
                person.deathday?.toString(),
                person.birthplace,
                person.biography,
                person.knownFor,
                person.gender,
                person.providerId,
                grouped.map { (summary, list) ->
                    PersonCreditResponse(
                        summary.toResponse(),
                        list.filter { it.kind != "crew" }.mapNotNull { it.character?.takeIf(String::isNotBlank) }.distinct(),
                        list.filter { it.kind == "crew" }.mapNotNull { it.job }.distinct(),
                        list.sumOf { it.episodes },
                    )
                },
                person.biographyLanguage,
                person.biographyLanguage != null && person.language != null && person.biographyLanguage != person.language,
                person.biographySource,
                person.biographyUrl,
                filmography(catalog, person, visible),
            ),
        )
    }
    get("/api/v1/people/{id}/image") {
        val visible = call.visibleLibraries(auth, profiles) ?: return@get
        val id = call.parameters["id"]?.toLongOrNull()
        val path = id?.takeIf { people.libraries(it).any(visible::contains) }?.let(people::photoPath)
        call.serveImage(catalog, path, call.request.queryParameters["width"]?.toIntOrNull())
    }
}

/** The complete filmography: stored (7 days, same language), otherwise fresh from the add-on; when unavailable even an older one. */
private suspend fun filmography(
    catalog: CatalogContext,
    person: StoredPersonRecord,
    visible: Set<Long>,
): List<FilmographyResponse> {
    val store = catalog.filmographies ?: return emptyList()
    val cached = store.get(person.id)
    val entries =
        if (cached != null && cached.fresh(person.language, FILMOGRAPHY_MAX_AGE)) {
            cached.entries
        } else {
            val loaded = withContext(Dispatchers.IO) { catalog.filmography?.invoke(person.provider, person.providerId) }
            loaded?.let { (language, list) -> store.save(person.id, language, list) }
            loaded?.second ?: cached?.entries.orEmpty()
        }
    val library = store.inLibrary(entries, visible, person.provider)
    return entries
        .groupBy { it.mediaType to it.providerId }
        .map { (key, list) ->
            val first = list.first()
            FilmographyResponse(
                first.mediaType,
                first.providerId,
                first.title,
                first.year,
                list.mapNotNull { it.character?.takeIf(String::isNotBlank) }.distinct(),
                list.mapNotNull { it.job }.distinct(),
                list.mapNotNull { it.episodes }.maxOrNull(),
                library[key],
            )
        }.sortedWith(compareByDescending<FilmographyResponse> { it.year ?: 0 }.thenBy { it.title })
}

private val FILMOGRAPHY_MAX_AGE = java.time.Duration.ofDays(7)

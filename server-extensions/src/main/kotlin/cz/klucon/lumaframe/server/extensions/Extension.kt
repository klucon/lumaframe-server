/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions

import cz.klucon.lumaframe.server.domain.LibraryType
import cz.klucon.lumaframe.server.domain.MetadataLocale

/** An extension point (EXTENSIONS.md); an add-on can have several. */
enum class ExtensionPoint(
    val code: String,
) {
    METADATA("metadata"),
    IMAGES("images"),
    SUBTITLES("subtitles"),
    NOTIFICATIONS("notifications"),
    VIDEO_ON_DEMAND("video-on-demand"),

    /** Live TV: channels, categories and streams from a separate add-on. */
    LIVE_TV("live-tv"),

    /** Enrichment of other add-ons' data: descriptions and biographies by the IDs a base add-on provides. */
    ENRICHMENT("enrichment"),

    /** Song lyrics: synchronised (LRC) or plain. */
    LYRICS("lyrics"),

    /** Downloads into the library: a separate add-on downloads into selected library folders at the server's command. */
    DOWNLOADS("downloads"),
}

/** Kind of an add-on setting; SECRET is stored encrypted and the API never returns it. */
enum class SettingType(
    val code: String,
) {
    TEXT("text"),
    SECRET("secret"),
    BOOLEAN("boolean"),
    NUMBER("number"),
    CHOICE("choice"),

    /** Address of the provider's server (http/https, any port); the add-on gets network access to it. */
    URL("url"),

    /** Several addresses (each on its own line) – for example several playlists or XMLTV guides; the same rules as [URL]. */
    URLS("urls"),

    /** A folder in a server library, only in the item settings of a download add-on; the add-on may write into it. */
    FOLDER("folder"),
}

/** A setting option with a label and help in several languages (cs, en). */
data class SettingOption(
    val value: String,
    val label: Map<String, String>,
    val help: Map<String, String> = emptyMap(),
)

/** Settings section in the admin (display order). */
enum class SettingSection(
    val code: String,
) {
    CONNECTION("connection"),
    FEATURES("features"),
    RULES("rules"),
    GENERAL("general"),
}

/**
 * A settings page of the add-on in the admin: the add-on itself decides the menu parts – name, icon, help and what is on them
 * (its settings with `page` = [id] and optionally server blocks [widgets]). Updates, Log and About are always added
 * by the server. Without declared pages the admin derives them from [SettingSection] and the add-on's points.
 */
data class SettingsPage(
    val id: String,
    val label: Map<String, String>,
    /** An icon from the web's built-in set; the web replaces an unknown one with a generic one. */
    val icon: String = "general",
    val help: Map<String, String> = emptyMap(),
    /** Server blocks: `vod-categories`, `live-categories`, `live-stream`, `libraries`. */
    val widgets: List<String> = emptyList(),
)

/** Server blocks the add-on may place on its page (according to the points it provides). */
object PageWidgets {
    /** Points that do not serve libraries (the add-on's own content), hence without a library choice. */
    private val SERVICE_POINTS = setOf(ExtensionPoint.VIDEO_ON_DEMAND, ExtensionPoint.LIVE_TV, ExtensionPoint.DOWNLOADS)

    const val VOD_CATEGORIES = "vod-categories"
    const val LIVE_CATEGORIES = "live-categories"
    const val LIVE_STREAM = "live-stream"
    const val LIBRARIES = "libraries"

    /** Items of a download add-on, for example watched channels – each with its own settings. */
    const val ITEMS = "items"

    fun allowed(points: Set<ExtensionPoint>): Set<String> =
        buildSet {
            if (ExtensionPoint.VIDEO_ON_DEMAND in points) add(VOD_CATEGORIES)
            if (ExtensionPoint.LIVE_TV in points) addAll(listOf(LIVE_CATEGORIES, LIVE_STREAM))
            if (points.any { it !in SERVICE_POINTS }) add(LIBRARIES)
            if (ExtensionPoint.DOWNLOADS in points) add(ITEMS)
        }
}

/** Server options for a single add-on: stored with the add-on, but the add-on neither sets nor reads them. */
object ServerOptions {
    /** "false" = automatic add-on update disabled. */
    const val AUTO_UPDATE = "server.autoUpdate"

    /** "highest" = always the highest quality for adaptive HLS (up to 1080p). */
    const val LIVE_QUALITY = "server.live.quality"

    /** Maximum concurrent streams from the provider (overrides the add-on's value). */
    const val LIVE_CONNECTIONS = "server.live.maxConnections"

    /** "false" = the add-on's channels are not recorded. */
    const val LIVE_RECORDING = "server.live.recording"

    private const val MAX_CONNECTIONS = 20

    /** A valid option value; a null value = the default, always valid. */
    fun valid(
        key: String,
        value: String?,
    ): Boolean =
        value == null ||
            when (key) {
                AUTO_UPDATE, LIVE_RECORDING -> value == "true" || value == "false"
                LIVE_QUALITY -> value == "addon" || value == "highest"
                LIVE_CONNECTIONS -> value.toIntOrNull() in 1..MAX_CONNECTIONS
                else -> false
            }
}

/**
 * Description of one setting. The add-on itself carries the label, help and option labels (cs, en), so the admin never
 * shows a bare key – this also applies to add-ons from the catalog.
 */
data class SettingSpec(
    val key: String,
    val type: SettingType,
    val required: Boolean = false,
    val default: String? = null,
    val options: List<SettingOption> = emptyList(),
    val choices: List<String> = options.map { it.value },
    val section: SettingSection = SettingSection.GENERAL,
    val label: Map<String, String> = emptyMap(),
    val help: Map<String, String> = emptyMap(),
    /** The add-on page ([SettingsPage.id]); null = by [section]. */
    val page: String? = null,
)

/** A changelog entry: version, date (ISO) and changes per language (cs, en). */
data class ChangelogEntry(
    val version: String,
    val date: String,
    val changes: Map<String, List<String>>,
)

/**
 * The add-on manifest: who wrote it, what it can do, where it may go on the network and what is configured. After installation
 * the add-on sends nothing – it stays disabled until the administrator enables it.
 */
data class ExtensionManifest(
    /** A permanent identifier (lower case letters, digits, hyphen), for example `musicbrainz`. */
    val id: String,
    val name: String,
    val version: String,
    val author: String,
    val homepage: String?,
    /** A short description per language (cs, en). */
    val description: Map<String, String>,
    val points: Set<ExtensionPoint>,
    /** Library types the add-on serves; empty = all. */
    val libraryTypes: Set<LibraryType>,
    /** Network domains the add-on may reach (including their subdomains); the HTTP client refuses others. */
    val domains: List<String>,
    val settings: List<SettingSpec> = emptyList(),
    /** Licence (SPDX), for example AGPL-3.0-or-later. */
    val license: String = "AGPL-3.0-or-later",
    /** An icon from the web's built-in set (film, music, image, globe …). */
    val icon: String = "plug",
    /** Changes per version, newest first. */
    val changelog: List<ChangelogEntry> = emptyList(),
    /**
     * Live TV from streams at any public address (M3U playlist): the server accepts a stream and guide address
     * on any public server, not only at the address from the settings. The local network stays forbidden.
     */
    val publicStreams: Boolean = false,
    /**
     * Internet radio (`"liveKind": "radio"`, big test 28. 12.): the stations of the live TV add-on belong to the Radio library,
     * not to live TV – no guide, no recordings, no channel administration.
     */
    val radio: Boolean = false,
    /**
     * An enrichment add-on: the IDs of base add-ons whose data it enriches (for example Wikipedia → TMDB). It does not search
     * itself – it works only with IDs from an enabled base add-on.
     */
    val extends: List<String> = emptyList(),
    /**
     * A feature taken over from another add-on: on the first start without a stored state it takes over the enabled state of
     * the add-on with this ID, so an update does not change behaviour (earlier administrator consent). A new installation = disabled.
     */
    val inheritsStateFrom: String? = null,
    /** Settings pages in menu order; empty = derived by the admin. */
    val pages: List<SettingsPage> = emptyList(),
    /** Items with their own settings (for example watched channels); null = the add-on has no items. */
    val items: ItemsSpec? = null,
)

/**
 * Items of a download add-on: a list managed by the administrator (for example watched channels). Each item has
 * its own setting values according to [settings]; a new item takes the default values. The server stores the items and,
 * on schedule, hands them to the add-on for downloading.
 */
data class ItemsSpec(
    val label: Map<String, String>,
    /** Key of the setting that is the item's name in the list. */
    val titleKey: String,
    /** Key of the numeric setting with the check interval in hours; null = once a day. */
    val intervalKey: String?,
    val settings: List<SettingSpec>,
    /** Groups of item settings in the form (a setting belongs to a group by `page`); empty = no groups. */
    val groups: List<SettingsPage> = emptyList(),
)

/** A built-in add-on: a module in the server code with a common interface (no foreign code is loaded). */
interface Extension {
    val manifest: ExtensionManifest

    /** Checks the settings and the connection (for example API key validity); null = fine, otherwise the reason. */
    fun test(context: ExtensionContext): String? = null
}

/** An item for which the provider searches images. */
data class ImageRequest(
    /** movie | series | season | episode | album | artist | audiobook */
    val kind: String,
    val title: String,
    val year: Int?,
    /** Album artist / book author. */
    val creator: String?,
    /** IDs in databases (tmdb, imdb, tvdb, musicbrainz …). */
    val ids: Map<String, String>,
)

/** An image found at the provider. */
data class RemoteImage(
    /** poster | fanart | logo | thumb */
    val kind: String,
    val url: String,
    val width: Int? = null,
    val height: Int? = null,
    val language: String? = null,
)

/** Extension point: image provider (Cover Art Archive, fanart.tv, TMDB). */
interface ImageProvider : Extension {
    fun images(
        request: ImageRequest,
        context: ExtensionContext,
    ): List<RemoteImage>
}

/** Environment of one add-on call: its settings (secrets decrypted only at run time), network and log. */
class ExtensionContext(
    val settings: Map<String, String>,
    val http: ExtensionHttp,
    private val logger: (String) -> Unit,
    /** Metadata language of the library the add-on works with (library override, otherwise the server's). */
    val language: String = MetadataLocale.DEFAULT_LANGUAGE,
    /** Metadata country (age ratings, release dates). */
    val country: String = MetadataLocale.DEFAULT_COUNTRY,
) {
    fun log(message: String) = logger(message)

    fun setting(key: String): String? = settings[key]?.takeIf { it.isNotEmpty() }
}

/** A metadata query for a movie or series. */
data class MetadataRequest(
    /** movie | series | artist | album */
    val kind: String,
    val title: String,
    val year: Int?,
    /** IDs from the NFO (tmdb, imdb …). */
    val ids: Map<String, String>,
    /** Season numbers of the series in the folder (episodes are loaded only for them). */
    val seasons: List<Int> = emptyList(),
    /** Album artist. */
    val creator: String? = null,
)

/**
 * Metadata from the provider. The fields have the same names as the scan fields (title, originalTitle, plot, tagline,
 * genres, runtime, rating, certification, premiered, year, studios, countries, collection); `genreKeys` is
 * an object canonical genre → label.
 */
data class MetadataResult(
    val providerId: String,
    val fields: Map<String, kotlinx.serialization.json.JsonElement>,
    val seasons: Map<Int, Map<String, kotlinx.serialization.json.JsonElement>> = emptyMap(),
    val episodes: Map<Pair<Int, Int>, Map<String, kotlinx.serialization.json.JsonElement>> = emptyMap(),
    /** Cast and crew of the title. */
    val credits: List<cz.klucon.lumaframe.server.storage.CreditRow> = emptyList(),
    /** Guests and crew of individual episodes: (season, episode) → credits. */
    val episodeCredits: Map<Pair<Int, Int>, List<cz.klucon.lumaframe.server.storage.CreditRow>> = emptyMap(),
)

/** A series season at the provider. */
data class SeasonInfo(
    val number: Int,
    val name: String?,
    val episodes: Int,
)

/** A series episode at the provider. */
data class EpisodeInfo(
    val number: Int,
    val title: String?,
    val airDate: String?,
)

/** A title search result at the provider. */
data class SearchHit(
    val providerId: String,
    val title: String,
    val originalTitle: String?,
    val year: Int?,
    val overview: String?,
    /** A small poster preview (provider URL). */
    val imageUrl: String?,
)

/** Metadata provider (TMDB …); null = title not found, exception = service error (retried next time). */
interface MetadataProvider : Extension {
    fun metadata(
        request: MetadataRequest,
        context: ExtensionContext,
    ): MetadataResult?

    /** Should the add-on fetch metadata according to its settings? */
    fun metadataEnabled(context: ExtensionContext): Boolean = true

    /** May the metadata overwrite NFO data? (add-on setting) */
    fun overrideNfo(context: ExtensionContext): Boolean = false

    /** Does the add-on fetch cast and crew? */
    fun peopleEnabled(context: ExtensionContext): Boolean = false

    /** Person details by their ID at the provider; null = unknown person. */
    fun person(
        providerId: String,
        context: ExtensionContext,
    ): cz.klucon.lumaframe.server.storage.PersonDetails? = null

    /** Title search for manual identification: by name and year, or directly by ID (TMDB, IMDb). */
    fun search(
        kind: String,
        query: String,
        year: Int?,
        context: ExtensionContext,
    ): List<SearchHit> = emptyList()

    /** Series seasons at the provider: number, name, episode count. */
    fun seasons(
        providerId: String,
        context: ExtensionContext,
    ): List<SeasonInfo> = emptyList()

    /** Episodes of one series season at the provider. */
    fun seasonEpisodes(
        providerId: String,
        season: Int,
        context: ExtensionContext,
    ): List<EpisodeInfo> = emptyList()

    /** The person's complete filmography (including titles outside the library); null = not supported or unknown person. */
    fun filmography(
        providerId: String,
        context: ExtensionContext,
    ): List<cz.klucon.lumaframe.server.storage.FilmographyEntry>? = null
}

/** What an enrichment add-on enriches: a person, artist or album by an ID from the base add-on. */
data class EnrichmentRequest(
    /** person | artist | album */
    val kind: String,
    /** IDs in databases (wikidata, tmdb, musicbrainz …). */
    val ids: Map<String, String>,
    /** The requested description language. */
    val language: String,
)

/** A description from an enrichment add-on: text in [language] with source and link (the licence requires attribution). */
data class Enrichment(
    val text: String?,
    val language: String,
    /** wikipedia … */
    val source: String,
    val url: String?,
    /** Birthplace in the requested language (people). */
    val birthplace: String? = null,
)

/** Enrichment add-on: adds a description to a person, artist or album matched by the base add-on. */
interface EnrichmentProvider : Extension {
    /** null = nothing for the ID in the requested language; exception = service error (retried next time). */
    fun enrich(
        request: EnrichmentRequest,
        context: ExtensionContext,
    ): Enrichment?
}

/** A track for which the provider searches lyrics. */
data class LyricsRequest(
    val artist: String?,
    val title: String,
    val album: String?,
    val durationSeconds: Int?,
)

/** Song lyrics: [synced] = the content is in LRC format with line times. */
data class LyricsResult(
    val content: String,
    val synced: Boolean,
    val url: String? = null,
)

/** Lyrics provider; null = lyrics unknown, exception = service error (retried next time). */
interface LyricsProvider : Extension {
    fun lyrics(
        request: LyricsRequest,
        context: ExtensionContext,
    ): LyricsResult?
}

/** A subtitle query for a video file. */
data class SubtitleRequest(
    /** movie | episode */
    val kind: String,
    /** Movie title, for an episode the series title. */
    val title: String,
    val year: Int?,
    /** Movie ID, for an episode the series ID (tmdb, imdb). */
    val ids: Map<String, String>,
    val season: Int? = null,
    val episode: Int? = null,
    /** ISO 639-1 languages; empty = according to the add-on settings. */
    val languages: List<String> = emptyList(),
    /** File hash according to OpenSubtitles (16 hex characters); null = the file is smaller than 128 kB. */
    val hash: String? = null,
)

/** Found subtitles: [id] = the identifier for downloading at the add-on. */
data class SubtitleHit(
    val id: String,
    val language: String,
    val name: String,
    val downloads: Int,
    /** Subtitles timed exactly to this file (hash match). */
    val hashMatch: Boolean,
    val forced: Boolean,
    val sdh: Boolean,
)

/** Downloaded subtitles (content in UTF-8) and their format (srt). */
class SubtitleFile(
    val content: ByteArray,
    val format: String,
)

/** Subtitle provider; exception = service error (the message is shown to the administrator, for example an exhausted limit). */
interface SubtitleProvider : Extension {
    fun subtitles(
        request: SubtitleRequest,
        context: ExtensionContext,
    ): List<SubtitleHit>

    fun download(
        id: String,
        context: ExtensionContext,
    ): SubtitleFile
}

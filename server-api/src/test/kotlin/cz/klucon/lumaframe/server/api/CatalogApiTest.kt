/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AdminService
import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.ProfileService
import cz.klucon.lumaframe.server.domain.LibraryAccess
import cz.klucon.lumaframe.server.domain.LibraryType
import cz.klucon.lumaframe.server.domain.Role
import cz.klucon.lumaframe.server.domain.ServerInfo
import cz.klucon.lumaframe.server.extensions.ExtensionRegistry
import cz.klucon.lumaframe.server.library.ImageService
import cz.klucon.lumaframe.server.library.LibraryScanner
import cz.klucon.lumaframe.server.platform.FolderBrowser
import cz.klucon.lumaframe.server.platform.PasswordHasher
import cz.klucon.lumaframe.server.platform.SecretBox
import cz.klucon.lumaframe.server.storage.AccountStore
import cz.klucon.lumaframe.server.storage.CatalogQueries
import cz.klucon.lumaframe.server.storage.CatalogStore
import cz.klucon.lumaframe.server.storage.Database
import cz.klucon.lumaframe.server.storage.ExtensionStore
import cz.klucon.lumaframe.server.storage.FavoriteStore
import cz.klucon.lumaframe.server.storage.ItemSort
import cz.klucon.lumaframe.server.storage.ProfileStore
import cz.klucon.lumaframe.server.storage.ScanStore
import cz.klucon.lumaframe.server.storage.SetupStore
import cz.klucon.lumaframe.server.storage.SortCollation
import cz.klucon.lumaframe.server.storage.StreamletQueries
import cz.klucon.lumaframe.server.storage.TestDatabase
import cz.klucon.lumaframe.server.storage.UserAdminStore
import cz.klucon.lumaframe.server.storage.UserDataStore
import io.ktor.client.HttpClient
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Suppress("LargeClass") // one shared test library (movies, series, user) for the whole catalog API
class CatalogApiTest {
    private val root: Path = createTempDirectory("lumaframe-catalog")
    private lateinit var db: Database
    private lateinit var auth: AuthService
    private lateinit var profiles: ProfileService
    private lateinit var admin: AdminService
    private lateinit var catalog: CatalogContext
    private var films = 0L
    private var shows = 0L

    private fun touch(rel: String) {
        val p = root.resolve(rel)
        Files.createDirectories(p.parent)
        Files.writeString(p, "")
    }

    @BeforeTest
    fun setUp() {
        SortCollation.use("cs") // the sample titles are Czech and the tests check Czech sorting
        db = TestDatabase.fresh()
        val hasher = PasswordHasher(memoryKib = 1024, iterations = 1)
        auth = AuthService(AccountStore(db.dataSource), hasher = hasher)
        val setupStore = SetupStore(db.dataSource)
        admin = AdminService(UserAdminStore(db.dataSource), setupStore, auth, hasher)
        profiles = ProfileService(ProfileStore(db.dataSource), setupStore, auth, hasher)
        auth.createUser("ondrej", "Ondřej", "dlouheheslo", Role.ADMIN)
        // sorting: "Cesta" < "Čáp" < "Hora" < "Chata" (ch after h)
        for (title in listOf("Chata", "Hora", "Čáp", "Cesta")) touch("filmy/$title (2000)/$title (2000).mkv")
        Files.writeString(
            root.resolve("filmy/Hora (2000)/Hora (2000).nfo"),
            "<movie><title>Hora</title><genre>Fantazy</genre>" +
                "<uniqueid type=\"imdb\">tt0000042</uniqueid><uniqueid type=\"tmdb\">4242</uniqueid></movie>",
        )
        Files.writeString(
            root.resolve("filmy/Čáp (2000)/Čáp (2000).nfo"),
            "<movie><title>Čáp</title><genre>Fantasy</genre><genre>Komedie</genre>" +
                "<actor><name>Jan Novák</name><role>Myslivec</role></actor></movie>",
        )
        val poster = BufferedImage(1000, 1500, BufferedImage.TYPE_INT_RGB)
        ImageIO.write(poster, "jpg", root.resolve("filmy/Hora (2000)/Hora (2000)-poster.jpg").toFile())
        touch("serialy/Rodina (2022)/Season 1/Rodina - S01E01 - Pilot.mkv")
        touch("serialy/Rodina (2022)/Season 1/Rodina - S01E02 - Druhý.mkv")
        films = setupStore.createLibrary("Filmy", LibraryType.MOVIES, listOf(root.resolve("filmy").toString())).id
        shows = setupStore.createLibrary("Seriály", LibraryType.SHOWS, listOf(root.resolve("serialy").toString())).id
        val scanStore = ScanStore(db.dataSource)
        val scanner = LibraryScanner(CatalogStore(db.dataSource), scanStore, setupStore)
        for (lib in listOf(films, shows)) scanner.scan(lib, scanStore.requestScan(lib).first)
        catalog =
            CatalogContext(
                CatalogQueries(db.dataSource),
                ImageService(root.resolve("cache")),
                favorites = FavoriteStore(db.dataSource),
                userData = UserDataStore(db.dataSource),
                folders =
                    cz.klucon.lumaframe.server.storage
                        .FolderQueries(db.dataSource),
                queue =
                    cz.klucon.lumaframe.server.storage
                        .QueueQueries(db.dataSource),
                search =
                    cz.klucon.lumaframe.server.storage
                        .SearchQueries(db.dataSource),
                history =
                    cz.klucon.lumaframe.server.storage
                        .PlaybackHistoryStore(db.dataSource),
                nextUp =
                    cz.klucon.lumaframe.server.storage
                        .NextUpQueries(db.dataSource),
                streamlet =
                    StreamletContext(
                        cz.klucon.lumaframe.server.platform.MediaSigner
                            .openOrCreate(Files.createDirectories(root.resolve("config"))),
                        "https://media.example",
                        StreamletQueries(db.dataSource),
                    ),
            )
    }

    @AfterTest
    fun tearDown() {
        SortCollation.use(null)
        if (::db.isInitialized) db.close()
        root.toFile().deleteRecursively() // only the test's own temporary folder
    }

    private fun ApplicationTestBuilder.app(vod: Boolean = false) {
        val env = SetupEnvironment(8095, "0.0.0.0", null, FolderBrowser(emptyList()) { "" })
        application {
            lumaframeApi(
                ServerInfo("Test", "0", "id"),
                auth = auth,
                admin = admin to AdminContext(ServerInfo("Test", "0", "id"), env, emptyList()) { true },
                profiles = profiles,
                catalog = catalog,
                extensions =
                    if (vod) {
                        ExtensionRegistry(emptyList(), ExtensionStore(db.dataSource), SecretBox.openOrCreate(root), "test")
                    } else {
                        null
                    },
            )
        }
    }

    private suspend fun HttpClient.signIn(
        username: String = "ondrej",
        password: String = "dlouheheslo",
    ): Pair<String, String> {
        val r =
            post("/api/v1/auth/login") {
                contentType(ContentType.Application.Json)
                setBody("""{"username":"$username","password":"$password"}""")
            }
        val cookie =
            r.headers
                .getAll(HttpHeaders.SetCookie)!!
                .first { it.startsWith(SESSION_COOKIE) }
                .substringBefore(';')
        return cookie to Regex("\"csrfToken\":\"([^\"]+)\"").find(r.bodyAsText())!!.groupValues[1]
    }

    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

    /** extended (big test 27. 12.): Remove from Continue watching and the administration of an administrator. */
    private suspend fun io.ktor.server.testing.ApplicationTestBuilder.extendedActions(
        film: Long,
        cookie: String,
        csrf: String,
        actions: suspend (String) -> List<String>,
    ) {
        // extended (big test 27. 12.): Remove from Continue watching and the administration of an administrator
        assertEquals(
            listOf(
                "resume",
                "restart",
                "play-from-here",
                "cast",
                "together",
                "favorite-remove",
                "mark-played",
                "continue-remove",
                "info",
                "media-info",
                "download",
                "edit-metadata",
                "metadata-history",
                "subtitles",
                "identify",
                "refresh-metadata",
                "lock-metadata",
                "open-media-manager",
            ),
            actions("item=$film&extended=1"),
        )
        val removed =
            client.delete("/api/v1/items/$film/progress") {
                header(HttpHeaders.Cookie, cookie)
                header(CSRF_HEADER, csrf)
            }
        assertEquals(HttpStatusCode.OK, removed.status)
        assertEquals(listOf("play", "favorite-remove", "mark-played", "info"), actions("item=$film"))
    }

    /** The context menu: actions by title kind, watch state and favourites. */
    @Test
    fun titleActionsByKindAndState() =
        testApplication {
            app()
            val (cookie, csrf) = client.signIn()
            val user = AccountStore(db.dataSource).findByUsername("ondrej")!!.user.id
            val film =
                catalog.queries
                    .page(films, null, ItemSort.TITLE, null, 10)
                    .items
                    .first()
                    .id
            val series =
                catalog.queries
                    .page(shows, null, ItemSort.TITLE, null, 10)
                    .items
                    .first()
                    .id
            val season =
                catalog.queries
                    .detail(series)!!
                    .children
                    .first()
                    .id
            val episodes =
                catalog.queries
                    .detail(season)!!
                    .children
                    .map { it.id }

            suspend fun actions(query: String) =
                Json
                    .parseToJsonElement(client.get("/api/v1/actions?$query") { header(HttpHeaders.Cookie, cookie) }.bodyAsText())
                    .let { r ->
                        r.jsonArray.map {
                            it.jsonObject
                                .getValue("id")
                                .jsonPrimitive.content
                        }
                    }

            assertEquals(listOf("play", "favorite-add", "mark-played", "info"), actions("item=$film"))
            client.put("/api/v1/favorites/items/$film") {
                header(HttpHeaders.Cookie, cookie)
                header(CSRF_HEADER, csrf)
            }
            catalog.userData!!.saveProgress(user, null, film, 600_000, 6_000_000)
            assertEquals(listOf("resume", "restart", "favorite-remove", "mark-played", "info"), actions("item=$film"))
            extendedActions(film, cookie, csrf, ::actions)
            catalog.userData!!.saveProgress(user, null, film, 600_000, 6_000_000)
            assertEquals(listOf("play", "favorite-add", "mark-played", "info"), actions("item=$series"))
            assertEquals(listOf("play", "mark-played", "open-series", "info"), actions("item=${episodes.first()}"))
            episodes.forEach { catalog.userData!!.setPlayed(user, null, it, true) }
            assertEquals(listOf("play", "mark-unplayed", "open-series", "info"), actions("item=$season"))
            for (query in listOf("item=999999", "station=1", "")) {
                val r = client.get("/api/v1/actions?$query") { header(HttpHeaders.Cookie, cookie) }
                assertEquals(HttpStatusCode.NotFound, r.status, query)
            }
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/actions?item=$film").status)
        }

    @Test
    fun programmeActionsByTime() {
        val now = java.time.Instant.parse("2026-12-13T20:00:00Z")

        fun ids(
            from: Long,
            to: Long,
            reminded: Boolean = false,
            evening: Boolean = false,
        ) = programmeActions(now.plusSeconds(from), now.plusSeconds(to), reminded, now, evening = evening).map { it.id }
        assertEquals(listOf("watch", "search", "info"), ids(-60, 60))
        assertEquals(listOf("remind", "evening-add", "search", "info"), ids(60, 120))
        assertEquals(listOf("forget", "evening-add", "search", "info"), ids(60, 120, reminded = true))
        assertEquals(listOf("forget", "evening-remove", "search", "info"), ids(60, 120, reminded = true, evening = true))
        assertEquals(listOf("search", "info"), ids(-120, -60))
    }

    @Test
    fun vodRespectsAccountAndProfile() =
        testApplication {
            app(vod = true)
            val user = auth.createUser("viewer", "Divák", "dlouheheslo", Role.USER)
            val (cookie, csrf) = client.signIn("viewer")
            val (adminCookie, adminCsrf) = client.signIn()

            suspend fun playback() =
                client
                    .post("/api/v1/admin/external-video/oneplay/playback") {
                        header(HttpHeaders.Cookie, cookie)
                        header(CSRF_HEADER, csrf)
                    }.status

            suspend fun access(body: String) =
                client
                    .put("/api/v1/admin/users/${user.id}/libraries") {
                        header(HttpHeaders.Cookie, adminCookie)
                        header(CSRF_HEADER, adminCsrf)
                        contentType(ContentType.Application.Json)
                        setBody(body)
                    }.status

            // VOD is a library: access = a visible library of the VOD type.
            val vod = SetupStore(db.dataSource).createLibrary("VOD", LibraryType.VOD, emptyList()).id
            assertEquals(HttpStatusCode.NoContent, access("""{"allLibraries":false,"libraryIds":[$films]}"""))
            assertEquals(HttpStatusCode.Forbidden, playback())
            assertEquals(HttpStatusCode.NoContent, access("""{"allLibraries":false,"libraryIds":[$films,$vod]}"""))
            assertEquals(HttpStatusCode.NotFound, playback()) // access passed, the provider is not installed in the test
            val profile = profiles.create(user, "Děti", null, LibraryAccess(false, setOf(films)))
            client.post("/api/v1/me/profile") {
                header(HttpHeaders.Cookie, cookie)
                header(CSRF_HEADER, csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"profileId":${profile.id}}""")
            }
            assertEquals(HttpStatusCode.Forbidden, playback())
            profiles.update(user, profile.id, null, null, LibraryAccess(true, emptySet()))
            assertEquals(HttpStatusCode.NotFound, playback())
            assertEquals(HttpStatusCode.NoContent, access("""{"allLibraries":false,"libraryIds":[$films]}"""))
            assertEquals(HttpStatusCode.Forbidden, playback())
        }

    @Test
    fun pagingInCzechCollation() =
        testApplication {
            app()
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/libraries/$films/items").status)
            val (cookie, _) = client.signIn()
            val titles = mutableListOf<String>()
            var cursor: String? = null
            do {
                val page =
                    json(
                        client
                            .get(
                                "/api/v1/libraries/$films/items?limit=3" + (
                                    cursor?.let {
                                        "&cursor=$it"
                                    } ?: ""
                                ),
                            ) { header(HttpHeaders.Cookie, cookie) }
                            .bodyAsText(),
                    )
                titles += page["items"]!!.jsonArray.map { it.jsonObject["title"]!!.jsonPrimitive.content }
                cursor = page["nextCursor"]?.jsonPrimitive?.takeIf { it.isString }?.content
            } while (cursor != null)
            assertEquals(listOf("Cesta", "Čáp", "Hora", "Chata"), titles, "Czech sorting across pages")
            val genres = client.get("/api/v1/libraries/$films/genres") { header(HttpHeaders.Cookie, cookie) }.bodyAsText()
            assertTrue("\"key\":\"fantasy\",\"name\":\"Fantasy\",\"count\":2" in genres, genres)
            val fantasy =
                json(client.get("/api/v1/libraries/$films/items?genre=fantasy") { header(HttpHeaders.Cookie, cookie) }.bodyAsText())
            assertEquals(listOf("Čáp", "Hora"), fantasy["items"]!!.jsonArray.map { it.jsonObject["title"]!!.jsonPrimitive.content })
            val recent = client.get("/api/v1/recent") { header(HttpHeaders.Cookie, cookie) }.bodyAsText()
            assertTrue("Rodina" in recent && "Chata" in recent)
        }

    @Test
    fun seriesAndSeasonDetailAndImages() =
        testApplication {
            app()
            val (cookie, _) = client.signIn()
            val series =
                json(
                    client
                        .get("/api/v1/libraries/$shows/items") {
                            header(HttpHeaders.Cookie, cookie)
                        }.bodyAsText(),
                )["items"]!!.jsonArray.single().jsonObject
            assertEquals(2, series["episodeCount"]!!.jsonPrimitive.int)
            val detail =
                json(client.get("/api/v1/items/${series["id"]!!.jsonPrimitive.long}") { header(HttpHeaders.Cookie, cookie) }.bodyAsText())
            val season = detail["children"]!!.jsonArray.single().jsonObject
            val seasonDetail =
                json(client.get("/api/v1/items/${season["id"]!!.jsonPrimitive.long}") { header(HttpHeaders.Cookie, cookie) }.bodyAsText())
            assertEquals(
                listOf("Pilot", "Druhý"),
                seasonDetail["children"]!!.jsonArray.map { it.jsonObject["title"]!!.jsonPrimitive.content },
            )
            assertEquals("Rodina", seasonDetail["seriesTitle"]!!.jsonPrimitive.content)

            val hora =
                json(client.get("/api/v1/libraries/$films/items") { header(HttpHeaders.Cookie, cookie) }.bodyAsText())["items"]!!
                    .jsonArray
                    .map { it.jsonObject }
                    .first { it["title"]!!.jsonPrimitive.content == "Hora" }
            val url = hora["image"]!!.jsonPrimitive.content
            val small = client.get("$url?width=300") { header(HttpHeaders.Cookie, cookie) }
            assertEquals(HttpStatusCode.OK, small.status)
            assertEquals(320, ImageIO.read(small.bodyAsBytes().inputStream()).width, "the width is rounded to 320")
            val etag = small.headers[HttpHeaders.ETag]!!
            val again =
                client.get("$url?width=300") {
                    header(HttpHeaders.Cookie, cookie)
                    header(HttpHeaders.IfNoneMatch, etag)
                }
            assertEquals(HttpStatusCode.NotModified, again.status)
            assertNull(
                json(
                    client
                        .get("/api/v1/items/${hora["id"]!!.jsonPrimitive.long}") {
                            header(HttpHeaders.Cookie, cookie)
                        }.bodyAsText(),
                )["images"]!!.jsonObject["fanart"],
            )
        }

    @Test
    fun directPlaybackAndWatchPosition() =
        testApplication {
            app()
            val (cookie, csrf) = client.signIn()
            Files.write(root.resolve("filmy/Hora (2000)/Hora (2000).mkv"), ByteArray(1000) { it.toByte() })
            val hora =
                json(client.get("/api/v1/libraries/$films/items") { header(HttpHeaders.Cookie, cookie) }.bodyAsText())["items"]!!
                    .jsonArray
                    .map { it.jsonObject }
                    .first { it["title"]!!.jsonPrimitive.content == "Hora" }
            val id = hora["id"]!!.jsonPrimitive.long
            val detail = json(client.get("/api/v1/items/$id") { header(HttpHeaders.Cookie, cookie) }.bodyAsText())
            assertTrue(detail["userData"] is kotlinx.serialization.json.JsonNull)
            val fileId =
                detail["files"]!!
                    .jsonArray
                    .single()
                    .jsonObject["id"]!!
                    .jsonPrimitive.long
            val part =
                client.get("/api/v1/files/$fileId/stream") {
                    header(HttpHeaders.Cookie, cookie)
                    header(HttpHeaders.Range, "bytes=100-199")
                }
            assertEquals(HttpStatusCode.PartialContent, part.status)
            assertEquals(100, part.bodyAsBytes().size)
            assertEquals(100.toByte(), part.bodyAsBytes()[0])
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/files/$fileId/stream").status)

            suspend fun progress(
                ms: Long,
                duration: Long,
            ) = client.put("/api/v1/items/$id/progress") {
                header(HttpHeaders.Cookie, cookie)
                header(CSRF_HEADER, csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"positionMs":$ms,"durationMs":$duration}""")
            }
            assertEquals(HttpStatusCode.OK, progress(600_000, 6_000_000).status)
            val cont = client.get("/api/v1/continue") { header(HttpHeaders.Cookie, cookie) }.bodyAsText()
            assertTrue("\"title\":\"Hora\"" in cont && "\"positionMs\":600000" in cont, cont)
            assertTrue("\"durationMs\":6000000" in cont, "the stored duration, not the file duration from the summary: $cont")
            // finished (past 90 %): watched, position 0, disappears from Continue
            val done = json(progress(5_500_000, 6_000_000).bodyAsText())
            assertEquals(true, done["played"]!!.jsonPrimitive.content.toBoolean())
            assertEquals(1, done["playCount"]!!.jsonPrimitive.int)
            assertEquals("[]", client.get("/api/v1/continue") { header(HttpHeaders.Cookie, cookie) }.bodyAsText())
            // another profile has its own state
            val p = profiles.create(auth.session(cookie.substringAfter('='))!!.user, "Host", null, LibraryAccess.ALL)
            client.post("/api/v1/me/profile") {
                header(HttpHeaders.Cookie, cookie)
                header(CSRF_HEADER, csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"profileId":${p.id}}""")
            }
            assertTrue(
                json(
                    client
                        .get("/api/v1/items/$id") {
                            header(HttpHeaders.Cookie, cookie)
                        }.bodyAsText(),
                )["userData"] is kotlinx.serialization.json.JsonNull,
            )
        }

    @Test
    fun profileDoesNotSeeOtherLibrary() =
        testApplication {
            app()
            val (cookie, csrf) = client.signIn()
            val kidsProfile =
                profiles.create(
                    auth.session(cookie.substringAfter('='))!!.user,
                    "Děti",
                    null,
                    LibraryAccess(false, setOf(shows)),
                )
            client.post("/api/v1/me/profile") {
                header(HttpHeaders.Cookie, cookie)
                header(CSRF_HEADER, csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"profileId":${kidsProfile.id}}""")
            }
            assertEquals(
                HttpStatusCode.NotFound,
                client.get("/api/v1/libraries/$films/items") { header(HttpHeaders.Cookie, cookie) }.status,
            )
            val anyFilm =
                CatalogQueries(
                    db.dataSource,
                ).page(films, null, cz.klucon.lumaframe.server.storage.ItemSort.TITLE, null, 1).items.single()
            assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/items/${anyFilm.id}") { header(HttpHeaders.Cookie, cookie) }.status)
            assertEquals(
                HttpStatusCode.NotFound,
                client.get("/api/v1/items/${anyFilm.id}/images/poster") { header(HttpHeaders.Cookie, cookie) }.status,
            )
            assertTrue("Chata" !in client.get("/api/v1/recent") { header(HttpHeaders.Cookie, cookie) }.bodyAsText())
        }

    @Test
    fun videoLibraryByFolders() =
        testApplication {
            touch("youtube/Bing/Season 2025/Bing - S2025E0101 - Náplasti [a1].mp4")
            touch("youtube/Bing/Season 2026/Bing - S2026E0101 - Gumáky [b2].mp4")
            touch("youtube/Bing/Season 2026/Bing - S2026E0102 - Pápá [c3].mp4")
            touch("youtube/Štístko a Poupěnka/Běží liška [d4].mp4")
            touch("youtube/Úvod [e5].mp4")
            val setupStore = SetupStore(db.dataSource)
            val videos = setupStore.createLibrary("YouTube", LibraryType.VIDEOS, listOf(root.resolve("youtube").toString())).id
            val scanStore = ScanStore(db.dataSource)
            LibraryScanner(CatalogStore(db.dataSource), scanStore, setupStore).scan(videos, scanStore.requestScan(videos).first)
            app()
            val (cookie, _) = client.signIn()

            suspend fun get(q: String) = client.get("/api/v1/libraries/$videos/folders$q") { header(HttpHeaders.Cookie, cookie) }
            val top = get("").bodyAsText()
            // channels sorted with Czech collation (B < Š), with video counts; in the root only the file lying directly in it
            assertTrue(Regex("\"name\":\"Bing\",\"path\":\"Bing\",\"count\":3.*\"name\":\"Štístko a Poupěnka\"").containsMatchIn(top), top)
            assertTrue("\"total\":1" in top && "Úvod" in top, top)
            val bing = get("?path=Bing&recursive=true").bodyAsText()
            assertTrue("\"total\":3" in bing && "Season 2025" in bing && "Season 2026" in bing, bing)
            val season = get("?path=Bing/Season%202026").bodyAsText()
            assertTrue("\"total\":2" in season && "\"folders\":[]" in season, season)
            val paged = get("?path=Bing&recursive=true&limit=2").bodyAsText()
            assertTrue("\"nextOffset\":2" in paged, paged)
            assertEquals(HttpStatusCode.NotFound, get("?path=../filmy").status)

            // channel queue: from the newest, shuffled and from the chosen item
            suspend fun queue(q: String) = client.get("/api/v1/queue$q") { header(HttpHeaders.Cookie, cookie) }.bodyAsText()
            val channel = queue("?library=$videos&path=Bing")
            assertEquals(3, Regex("\"kind\":\"video\"").findAll(channel).count(), channel)
            assertTrue(channel.indexOf("Pápá") < channel.indexOf("Náplasti"), channel)
            assertEquals(3, Regex("\"kind\":\"video\"").findAll(queue("?library=$videos&path=Bing&shuffle=true")).count())
            assertEquals(
                HttpStatusCode.NotFound,
                get("?path=Bing&id=x")
                    .let {
                        client.get("/api/v1/libraries/999/folders") { header(HttpHeaders.Cookie, cookie) }
                    }.status,
            )
        }

    @Test
    fun seriesAndLibraryQueue() =
        testApplication {
            app()
            val (cookie, _) = client.signIn()

            suspend fun get(path: String) = client.get(path) { header(HttpHeaders.Cookie, cookie) }
            val series = Regex("\"id\":(\\d+)").find(get("/api/v1/libraries/$shows/items").bodyAsText())!!.groupValues[1]
            val all = get("/api/v1/queue?item=$series").bodyAsText()
            assertTrue(all.indexOf("Pilot") in 0 until all.indexOf("Druhý"), all)
            val second = Regex("\"id\":(\\d+),[^}]*\"title\":\"Druhý\"").find(all)!!.groupValues[1]
            val fromSecond = get("/api/v1/queue?item=$series&start=$second").bodyAsText()
            assertTrue("Druhý" in fromSecond && "Pilot" !in fromSecond, fromSecond)
            val shuffled = get("/api/v1/queue?item=$series&shuffle=true&start=$second").bodyAsText()
            assertTrue(shuffled.indexOf("Druhý") < shuffled.indexOf("Pilot"), "the chosen item first even with shuffled order")
            // library movies by title (Czech collation), only items with a file
            val films = get("/api/v1/queue?library=$films").bodyAsText()
            assertTrue(films.indexOf("Cesta") < films.indexOf("Čáp") && films.indexOf("Hora") < films.indexOf("Chata"), films)
            assertEquals(HttpStatusCode.NotFound, get("/api/v1/queue?library=999").status)
            assertEquals(HttpStatusCode.NotFound, get("/api/v1/queue?item=999999").status)
        }

    @Test
    fun listContainsIdsForMerging() =
        testApplication {
            app()
            val (cookie, _) = client.signIn()
            val list = client.get("/api/v1/libraries/$films/items") { header(HttpHeaders.Cookie, cookie) }.bodyAsText()
            assertTrue(Regex("\"title\":\"Hora\"[^}]*\"ids\":\\{\"imdb\":\"tt0000042\",\"tmdb\":\"4242\"\\}").containsMatchIn(list), list)
            assertTrue(Regex("\"title\":\"Chata\"[^}]*\"ids\":\\{\\}").containsMatchIn(list), "without IDs an empty object")
            assertTrue(Regex("\"title\":\"Čáp\"[^{]*\"ids\":\\{[^}]*\\},\"backdrop\":null,\"plot\":null").containsMatchIn(list), list)
        }

    @Test
    fun searchWithoutDiacritics() =
        testApplication {
            app()
            val (cookie, _) = client.signIn()

            suspend fun search(q: String) = client.get("/api/v1/search?$q") { header(HttpHeaders.Cookie, cookie) }
            val cap = search("q=CAP").bodyAsText()
            assertTrue("\"title\":\"Čáp\"" in cap && "Cesta" !in cap, cap)
            val rod = search("q=rodin").bodyAsText()
            assertTrue("\"kind\":\"series\"" in rod && "Pilot" !in rod, "the series yes, episodes no: $rod")
            val people = search("q=novak").bodyAsText()
            assertTrue("\"name\":\"Jan Novák\",\"count\":1" in people, people)
            val credits = search("person=Jan%20Nov%C3%A1k").bodyAsText()
            assertTrue("Čáp" in credits && "Hora" !in credits, credits)
            val short = search("q=c")
            assertEquals(HttpStatusCode.BadRequest, short.status)
            assertTrue("\"reason\":\"search-too-short\"" in short.bodyAsText(), "reason for translation in the client")
            assertTrue("\"items\":[]" in search("q=100%25_").bodyAsText(), "LIKE wildcards are not evaluated")
        }

    @Test
    fun adminShowsWhatIsPlaying() =
        testApplication {
            app()
            val (cookie, csrf) = client.signIn()
            val film =
                Regex("\"id\":(\\d+)")
                    .find(
                        client
                            .get("/api/v1/libraries/$films/items") {
                                header(HttpHeaders.Cookie, cookie)
                            }.bodyAsText(),
                    )!!
                    .groupValues[1]
            client.put("/api/v1/items/$film/progress") {
                header(HttpHeaders.Cookie, cookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"positionMs":61000,"durationMs":5400000}""")
            }
            val playing = client.get("/api/v1/admin/playing") { header(HttpHeaders.Cookie, cookie) }.bodyAsText()
            assertTrue("\"id\":$film" in playing && "\"positionMs\":61000" in playing && "\"method\":\"direct\"" in playing, playing)
            assertTrue("\"user\":\"Ondřej\"" in playing, "user name: $playing")
            assertEquals(HttpStatusCode.OK, client.get("/api/v1/admin/transcoding") { header(HttpHeaders.Cookie, cookie) }.status)
            auth.createUser("eva", "Eva", "evaheslo123", Role.USER)
            val (evaCookie, _) = client.signIn("eva", "evaheslo123")
            assertEquals(HttpStatusCode.Forbidden, client.get("/api/v1/admin/playing") { header(HttpHeaders.Cookie, evaCookie) }.status)
        }

    @Test
    fun seasonDetailHasEpisodeWatchState() =
        testApplication {
            app()
            val (cookie, csrf) = client.signIn()
            val series =
                Regex("\"id\":(\\d+)")
                    .find(
                        client
                            .get("/api/v1/libraries/$shows/items") {
                                header(HttpHeaders.Cookie, cookie)
                            }.bodyAsText(),
                    )!!
                    .groupValues[1]
            val season =
                Regex("\"children\":\\[\\{\"id\":(\\d+)")
                    .find(
                        client
                            .get("/api/v1/items/$series") {
                                header(HttpHeaders.Cookie, cookie)
                            }.bodyAsText(),
                    )!!
                    .groupValues[1]
            val episode =
                Regex("\"children\":\\[\\{\"id\":(\\d+)")
                    .find(
                        client
                            .get("/api/v1/items/$season") {
                                header(HttpHeaders.Cookie, cookie)
                            }.bodyAsText(),
                    )!!
                    .groupValues[1]
            client.put("/api/v1/items/$episode/progress") {
                header(HttpHeaders.Cookie, cookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"positionMs":120000,"durationMs":1500000}""")
            }
            val detail = client.get("/api/v1/items/$season") { header(HttpHeaders.Cookie, cookie) }.bodyAsText()
            assertTrue("\"childrenUserData\":{\"$episode\":{\"positionMs\":120000" in detail, detail)
        }

    @Test
    fun playbackHistoryWithQuality() =
        testApplication {
            app()
            val (cookie, csrf) = client.signIn()
            val film =
                Regex("\"id\":(\\d+)")
                    .find(
                        client
                            .get("/api/v1/libraries/$films/items") {
                                header(HttpHeaders.Cookie, cookie)
                            }.bodyAsText(),
                    )!!
                    .groupValues[1]

            suspend fun report(body: String) =
                client.put("/api/v1/items/$film/progress") {
                    header(HttpHeaders.Cookie, cookie)
                    header("X-CSRF-Token", csrf)
                    contentType(ContentType.Application.Json)
                    setBody(body)
                }
            report("""{"positionMs":1000,"durationMs":5400000,"stats":{"startupMs":850}}""")
            val stats = """{"startupMs":850,"stalls":2,"stallMs":3400,"droppedFrames":5,"bandwidthKbps":18000}"""
            report("""{"positionMs":11000,"durationMs":5400000,"stats":$stats}""")
            val history = client.get("/api/v1/admin/playback-history") { header(HttpHeaders.Cookie, cookie) }.bodyAsText()
            assertEquals(1, Regex("\"id\":").findAll(history).count(), "two reports = one watch: $history")
            for (part in listOf(
                "\"startupMs\":850",
                "\"stalls\":2",
                "\"stallMs\":3400",
                "\"bandwidthKbps\":18000",
                "\"positionMs\":11000",
                "\"user\":\"Ondřej\"",
            )) {
                assertTrue(part in history, "$part: $history")
            }
            assertTrue(
                Regex("\"watchedMs\":(\\d+)").find(history)!!.groupValues[1].toLong() <= 10_000,
                "watched at most the position advance",
            )
        }

    @Test
    fun nextSeriesEpisodes() =
        testApplication {
            app()
            val (cookie, csrf) = client.signIn()

            suspend fun get(path: String) = client.get(path) { header(HttpHeaders.Cookie, cookie) }.bodyAsText()
            val series = Regex("\"id\":(\\d+)").find(get("/api/v1/libraries/$shows/items"))!!.groupValues[1]
            // nothing watched: the row is empty, for the series the first episode
            assertTrue(get("/api/v1/next-up") == "[]")
            assertTrue("\"title\":\"Pilot\"" in get("/api/v1/next-up?series=$series"))
            val queue = get("/api/v1/queue?item=$series")
            val pilot = Regex("\"id\":(\\d+),[^}]*\"title\":\"Pilot\"").find(queue)!!.groupValues[1]

            suspend fun progress(
                id: String,
                pos: Long,
            ) = client.put("/api/v1/items/$id/progress") {
                header(HttpHeaders.Cookie, cookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"positionMs":$pos,"durationMs":1000000}""")
            }
            // Pilot in progress: not on Home (it is in Continue), for the series continue Pilot
            progress(pilot, 300000)
            assertEquals("[]", get("/api/v1/next-up"))
            assertTrue(Regex("\"title\":\"Pilot\".*\"positionMs\":300000").containsMatchIn(get("/api/v1/next-up?series=$series")))
            // Pilot finished: the next one is Druhý
            progress(pilot, 990000)
            val next = get("/api/v1/next-up")
            assertTrue("\"title\":\"Druhý\"" in next && "\"seriesTitle\"" in next, next)
        }

    @Test
    fun streamletCatalogsDetailsAndSignedStreams() =
        testApplication {
            app()
            // form sign-in (Streamlet sends auth steps as x-www-form-urlencoded)
            val login =
                client.post("/api/v1/auth/token") {
                    contentType(ContentType.Application.FormUrlEncoded)
                    setBody("username=ondrej&password=dlouheheslo&device=Streamlet")
                }
            assertEquals(HttpStatusCode.OK, login.status)
            val token = json(login.bodyAsText())["token"]!!.jsonPrimitive.content

            suspend fun get(path: String) = client.get(path) { header(HttpHeaders.Authorization, "Bearer $token") }
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/streamlet/catalogues").status)
            val catalogues = get("/api/v1/streamlet/catalogues").bodyAsText()
            assertTrue("\"id\":\"$films-movie\"" in catalogues && "\"id\":\"$shows-series\"" in catalogues, catalogues)

            fun titles(body: String) = json(body)["results"]!!.jsonArray.map { it.jsonObject["title"]!!.jsonPrimitive.content }
            assertEquals(listOf("Cesta", "Čáp"), titles(get("/api/v1/streamlet/catalogues/$films-movie?offset=0&limit=2").bodyAsText()))
            assertEquals(listOf("Hora", "Chata"), titles(get("/api/v1/streamlet/catalogues/$films-movie?offset=2&limit=2").bodyAsText()))
            val hora = json(get("/api/v1/streamlet/search?q=hora&type=movie").bodyAsText())["results"]!!.jsonArray.single().jsonObject
            assertTrue(hora["poster"]!!.jsonPrimitive.content.startsWith("https://media.example/api/v1/s/"), hora.toString())
            val id = hora["id"]!!.jsonPrimitive.content
            val movie = json(get("/api/v1/streamlet/movies/$id").bodyAsText())
            assertEquals("4242", movie["tmdbId"]!!.jsonPrimitive.content)
            val streamsPath = "/api/v1/streamlet/streams"
            val stream = json(get("$streamsPath?id=$id").bodyAsText())["results"]!!.jsonArray.single().jsonObject
            val file = stream["id"]!!.jsonPrimitive.content
            assertEquals(JsonNull, stream["link"])
            val externalPath = "$streamsPath?direct=1&type=movie&tmdb=4242"
            assertEquals(HttpStatusCode.Unauthorized, client.get(externalPath).status)
            val direct = get(externalPath)
            assertEquals("private, no-store", direct.headers[HttpHeaders.CacheControl])
            val directStream = json(direct.bodyAsText())["results"]!!.jsonArray.single().jsonObject
            val directPath = directStream["link"]!!.jsonPrimitive.content.removePrefix("https://media.example")
            assertTrue(directPath.endsWith("/files/$file"), directPath)
            val link = json(get("/api/v1/streamlet/link/$file").bodyAsText())["link"]!!.jsonPrimitive.content
            val path = link.removePrefix("https://media.example")
            Files.write(root.resolve("filmy/Hora (2000)/Hora (2000).mkv"), ByteArray(1000) { it.toByte() })
            for (streamPath in listOf(path, directPath)) {
                val part = client.get(streamPath) { header(HttpHeaders.Range, "bytes=10-19") }
                assertEquals(HttpStatusCode.PartialContent, part.status, "signed stream without sign-in, with Range")
                assertEquals(10.toByte(), part.bodyAsBytes()[0])
            }
            assertEquals(
                HttpStatusCode.NotFound,
                client.get(path.replace("/files/$file", "/files/${file.toLong() + 1}")).status,
                "the signature only for its own file",
            )
            assertEquals(HttpStatusCode.OK, client.get(hora["poster"]!!.jsonPrimitive.content.removePrefix("https://media.example")).status)
            // series: seasons, episodes and the episode stream by season and number
            val series =
                json(
                    get("/api/v1/streamlet/search?q=rodina&type=series").bodyAsText(),
                )["results"]!!.jsonArray.single().jsonObject["id"]!!.jsonPrimitive.content
            assertEquals(1, json(get("/api/v1/streamlet/series/$series").bodyAsText())["numberOfSeasons"]!!.jsonPrimitive.int)
            val episodes = json(get("/api/v1/streamlet/series/$series/seasons/1").bodyAsText())["episodes"]!!.jsonArray
            assertEquals(listOf("Pilot", "Druhý"), episodes.map { it.jsonObject["name"]!!.jsonPrimitive.content })
            val episodeStream =
                json(get("$streamsPath?id=$series&season=1&episode=2").bodyAsText())["results"]!!.jsonArray.single().jsonObject
            val externalEpisode = get("$streamsPath?direct=1&type=series&title=Rodina%20S01E02&year=2022&season=1&episode=2")
            val directEpisode = json(externalEpisode.bodyAsText())["results"]!!.jsonArray.single().jsonObject
            val episodeFile = episodeStream["id"]!!.jsonPrimitive.content
            assertEquals(episodeFile, directEpisode["id"]!!.jsonPrimitive.content)
            assertTrue(directEpisode["link"]!!.jsonPrimitive.content.endsWith("/files/$episodeFile"))
            assertEquals(HttpStatusCode.NotFound, get("/api/v1/streamlet/streams?id=$series&season={seasonNumber}").status)
        }

    @Test
    fun streamletChannelWithSeasonsByYear() =
        testApplication {
            // a YouTube channel in its own library: seasons by year, two videos from the same day
            listOf("2021/Kanál - S2021E1001 - Ráno [a1]", "2021/Kanál - S2021E1001 - Večer [b2]", "2023/Kanál - S2023E0105 - Leden [c3]")
                .forEach { touch("youtube/Kanál/Season $it.mp4") }
            val setupStore = SetupStore(db.dataSource)
            val youtube = setupStore.createLibrary("YouTube", LibraryType.SHOWS, listOf(root.resolve("youtube").toString())).id
            val scanStore = ScanStore(db.dataSource)
            LibraryScanner(CatalogStore(db.dataSource), scanStore, setupStore).scan(youtube, scanStore.requestScan(youtube).first)
            app()
            val login =
                client.post("/api/v1/auth/token") {
                    contentType(ContentType.Application.FormUrlEncoded)
                    setBody("username=ondrej&password=dlouheheslo&device=Streamlet")
                }
            val token = json(login.bodyAsText())["token"]!!.jsonPrimitive.content

            suspend fun get(path: String) = client.get(path) { header(HttpHeaders.Authorization, "Bearer $token") }
            val streamsPath = "/api/v1/streamlet/streams"
            // a channel with seasons by year: Streamlet only knows the season count, it gets seasons and episodes by order
            val channel =
                json(
                    get("/api/v1/streamlet/search?q=kan%C3%A1l&type=series").bodyAsText(),
                )["results"]!!.jsonArray.single().jsonObject["id"]!!.jsonPrimitive.content
            val channelDetail = json(get("/api/v1/streamlet/series/$channel").bodyAsText())
            assertEquals(2, channelDetail["numberOfSeasons"]!!.jsonPrimitive.int)
            val channelSeasons = channelDetail["seasons"]!!.jsonArray.map { it.jsonObject }
            assertEquals(listOf(1, 2), channelSeasons.map { it["seasonNumber"]!!.jsonPrimitive.int })
            assertEquals(listOf("2021", "2023"), channelSeasons.map { it["name"]!!.jsonPrimitive.content })
            val videos = json(get("/api/v1/streamlet/series/$channel/seasons/1").bodyAsText())["episodes"]!!.jsonArray.map { it.jsonObject }
            assertEquals(
                listOf(1, 2),
                videos.map { it["episodeNumber"]!!.jsonPrimitive.int },
                "videos from the same day have their own number",
            )
            assertEquals(listOf(1, 1), videos.map { it["seasonNumber"]!!.jsonPrimitive.int })
            val evening = json(get("$streamsPath?id=$channel&season=1&episode=2").bodyAsText())["results"]!!.jsonArray.single().jsonObject
            assertTrue("Večer" in evening["title"]!!.jsonPrimitive.content, evening.toString())
            // Streamlet matches a stream with an episode by SxxEyy in the title – an ordinal tag instead of the year
            assertEquals("S01E02 - Kanál - Večer [b2].mp4", evening["title"]!!.jsonPrimitive.content)
            val january = json(get("$streamsPath?id=$channel&season=2&episode=1").bodyAsText())["results"]!!.jsonArray.single().jsonObject
            assertTrue("Leden" in january["title"]!!.jsonPrimitive.content, january.toString())
            assertEquals(HttpStatusCode.NotFound, get("$streamsPath?id=$channel&season=3&episode=1").status)
        }

    @Test
    fun streamletLibraryAndWatchWriting() =
        testApplication {
            app()
            val login =
                client.post("/api/v1/auth/token") {
                    contentType(ContentType.Application.FormUrlEncoded)
                    setBody("username=ondrej&password=dlouheheslo&device=Streamlet")
                }
            val token = json(login.bodyAsText())["token"]!!.jsonPrimitive.content

            suspend fun get(path: String) = client.get(path) { header(HttpHeaders.Authorization, "Bearer $token") }

            suspend fun post(path: String) = client.post(path) { header(HttpHeaders.Authorization, "Bearer $token") }

            fun titles(body: String) = json(body)["results"]!!.jsonArray.map { it.jsonObject["title"]!!.jsonPrimitive.content }
            // resolve: TMDB id → item id; unknown ("null") → 404
            val hora = json(get("/api/v1/streamlet/search?q=hora&type=movie").bodyAsText())["results"]!!.jsonArray.single().jsonObject
            val id = hora["id"]!!.jsonPrimitive.content
            assertEquals(id, json(get("/api/v1/streamlet/resolve/movie?tmdb=4242&imdb=null").bodyAsText())["id"]!!.jsonPrimitive.content)
            assertEquals(HttpStatusCode.NotFound, get("/api/v1/streamlet/resolve/movie?tmdb=null&imdb=null").status)
            // stream_search_external: streams by TMDB id (Streamlet routes Library items through TMDB)
            val external = json(get("/api/v1/streamlet/streams?tmdb=4242&imdb=null&type=movie").bodyAsText())["results"]!!.jsonArray
            assertEquals(1, external.size)
            assertEquals(HttpStatusCode.NotFound, get("/api/v1/streamlet/streams?tmdb=4242&type=series").status)
            // without a TMDB/IMDb id by title and year (Streamlet {title}, {year})
            val byTitle = get("/api/v1/streamlet/streams?tmdb=null&imdb=null&title=Hora&year=2000&type=movie")
            assertEquals(1, json(byTitle.bodyAsText())["results"]!!.jsonArray.size)
            assertEquals(HttpStatusCode.NotFound, get("/api/v1/streamlet/streams?tmdb=null&title=Hora&year=1999&type=movie").status)
            // without type (a single stream_search_external for movies and series)
            assertEquals(
                1,
                json(get("/api/v1/streamlet/streams?tmdb=4242&imdb=null&title=null&year=null").bodyAsText())["results"]!!.jsonArray.size,
            )
            assertEquals(HttpStatusCode.Unauthorized, client.post("/api/v1/streamlet/track/progress?item=$id&position=1").status)
            // progress → In progress
            val progress = post("/api/v1/streamlet/track/progress?item=$id&action=pause&position=60000&duration=600000")
            assertEquals(HttpStatusCode.NoContent, progress.status)
            assertEquals(listOf("Hora"), titles(get("/api/v1/streamlet/library/watching?type=movie").bodyAsText()))
            // watched (parameters in the form) → Watched, disappears from In progress
            val watched =
                client.post("/api/v1/streamlet/track/watched") {
                    header(HttpHeaders.Authorization, "Bearer $token")
                    contentType(ContentType.Application.FormUrlEncoded)
                    setBody("item=$id&on=1")
                }
            assertEquals(HttpStatusCode.NoContent, watched.status)
            assertEquals(listOf("Hora"), titles(get("/api/v1/streamlet/library/watched?type=movie").bodyAsText()))
            assertEquals(emptyList(), titles(get("/api/v1/streamlet/library/watching?type=movie").bodyAsText()))
            // favourites there and back
            assertEquals(HttpStatusCode.NoContent, post("/api/v1/streamlet/track/favorite?item=$id&on=1").status)
            assertEquals(listOf("Hora"), titles(get("/api/v1/streamlet/library/favorites").bodyAsText()))
            assertEquals(HttpStatusCode.NoContent, post("/api/v1/streamlet/track/favorite?item=$id&on=0").status)
            assertEquals(emptyList(), titles(get("/api/v1/streamlet/library/favorites").bodyAsText()))
            // an episode by series, season and number → in the Library as a series
            val series =
                json(
                    get("/api/v1/streamlet/search?q=rodina&type=series").bodyAsText(),
                )["results"]!!.jsonArray.single().jsonObject
            val show = series["id"]!!.jsonPrimitive.content
            assertEquals(HttpStatusCode.NoContent, post("/api/v1/streamlet/track/watched?show=$show&season=1&episode=2&on=1").status)
            val watchedSeries = titles(get("/api/v1/streamlet/library/watched?type=series").bodyAsText())
            assertEquals(listOf(series["title"]!!.jsonPrimitive.content), watchedSeries)
            assertEquals(HttpStatusCode.NotFound, post("/api/v1/streamlet/track/watched?show=$show&season=1&episode=99&on=1").status)
            assertEquals(HttpStatusCode.NotFound, get("/api/v1/streamlet/library/nic").status)
        }
}

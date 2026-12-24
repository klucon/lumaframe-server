/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library

import cz.klucon.lumaframe.server.domain.LibraryType
import cz.klucon.lumaframe.server.library.renamer.MediaRenamer
import cz.klucon.lumaframe.server.storage.CatalogStore
import cz.klucon.lumaframe.server.storage.Database
import cz.klucon.lumaframe.server.storage.FileToProbe
import cz.klucon.lumaframe.server.storage.ProbeStore
import cz.klucon.lumaframe.server.storage.RenamePlanStore
import cz.klucon.lumaframe.server.storage.ScanStore
import cz.klucon.lumaframe.server.storage.SetupStore
import cz.klucon.lumaframe.server.storage.TestDatabase
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MediaNamesTest {
    @Test
    fun canonicalMovieName() {
        val p = MediaNames.parseTitle("Pelíšky (1999) [tmdbid-8834] - 2160p")
        assertEquals("Pelíšky", p.title)
        assertEquals(1999, p.year)
        assertEquals(mapOf("tmdb" to "8834"), p.ids)
        assertEquals("2160p", p.version)
        assertEquals(2, MediaNames.parseTitle("Dlouhá cesta (2021) part2").part)
        assertTrue(p.canonical)
    }

    @Test
    fun idInNameInAllNotations() {
        val cases =
            mapOf(
                "Pelíšky (1999) [tmdbid-8834]" to mapOf("tmdb" to "8834"),
                "Pelíšky (1999) {tmdb-8834}" to mapOf("tmdb" to "8834"),
                "Pelíšky (1999) [tmdb=8834]" to mapOf("tmdb" to "8834"),
                "Pelíšky (1999) [tmdbid=8834]" to mapOf("tmdb" to "8834"),
                "Pelíšky (1999) {imdb-tt0167115}" to mapOf("imdb" to "tt0167115"),
                "Pelíšky (1999) [imdbid-tt0167115] [tmdbid-8834]" to mapOf("imdb" to "tt0167115", "tmdb" to "8834"),
                "Přátelé (1994) {tvdb-79168}" to mapOf("tvdb" to "79168"),
                "Přátelé (1994) [tvdbid-79168]" to mapOf("tvdb" to "79168"),
            )
        for ((name, ids) in cases) {
            val p = MediaNames.parseTitle(name)
            assertEquals(ids, p.ids, name)
            assertTrue(p.canonical, name)
            assertEquals(name.substringBefore(" ("), p.title, name)
        }
        val file = MediaNames.parseTitle("Pelíšky (1999) {tmdb-8834} - 2160p")
        assertEquals(mapOf("tmdb" to "8834"), file.ids)
        assertEquals("2160p", file.version)
    }

    @Test
    fun youtubeChannelAsSeriesByYear() {
        val e = MediaNames.parseEpisode("Kanál - S2021E1001 - Video ｜ Kanál [abc]")!!
        assertEquals(listOf(2021, 1001), listOf(e.season, e.episode))
        assertEquals(2021, MediaNames.seasonFolder("Season 2021"))
        assertNull(MediaNames.seasonFolder("Season Unknown"))
        assertNull(MediaNames.parseEpisode("Serial - S123E01"), "a three-digit season is not a year")
        assertEquals(listOf(1, 2), MediaNames.parseEpisode("Serial - S01E02 - Pilot")!!.let { listOf(it.season, it.episode) })
        val dir = createTempDirectory("lumaframe-youtube")
        val season = Files.createDirectories(dir.resolve("Kanál/Season 2021"))
        Files.writeString(dir.resolve("Kanál/tvshow.nfo"), "<tvshow><title>Kanál</title></tvshow>")
        for (name in listOf("Kanál - S2021E1001 - Ráno [a1]", "Kanál - S2021E1001 - Večer [b2]", "Kanál - S2021E1105 - Jiné [c3]")) {
            Files.write(season.resolve("$name.mp4"), ByteArray(1))
        }
        Files.createDirectories(dir.resolve("Kanál/Season Unknown"))
        Files.createDirectories(dir.resolve("archives"))
        Files.writeString(dir.resolve("archives/index.tsv"), "x")
        val stats = WalkStats()
        val series = LibraryWalker(stats).walk(dir, LibraryType.SHOWS).single()
        assertEquals(listOf(dir.resolve("archives").toString()), stats.emptyFolders, "a folder without video is not a series")
        val episodes = series.children.single().children
        assertEquals(2021, series.children.single().season)
        assertEquals(listOf(1001, 1001, 1105), episodes.map { it.episode }, "two videos from the same day are two episodes")
        assertTrue(episodes.all { it.files.size == 1 })
        dir.toFile().deleteRecursively()
    }

    @Test
    fun nonCanonicalNameIsReadableButUnidentified() {
        val p = MediaNames.parseTitle("Nekanonicky.Nazev.2023.2160p.WEB.H264-Skupina")
        assertFalse(p.canonical)
        assertEquals("Nekanonicky Nazev", p.title)
        assertEquals(2023, p.year)
    }

    @Test
    fun seriesEpisode() {
        val e = MediaNames.parseEpisode("Rodina Novákových - S01E02-E03 - Dvojdíl")!!
        assertEquals(listOf(1, 2, 3), listOf(e.season, e.episode, e.episodeEnd))
        assertEquals("Dvojdíl", e.title)
        assertNull(MediaNames.parseEpisode("Film (2001)"))
        // The 01x01 notation (Okresní přebor), also a double episode 01x03-04; the resolution 1920x1080 is not an episode
        val op = MediaNames.parseEpisode("Okresní přebor - 01x01 - Pohřeb")!!
        assertEquals(listOf(1, 1, null), listOf(op.season, op.episode, op.episodeEnd))
        assertEquals("Pohřeb", op.title)
        assertEquals(listOf(2, 3, 4), MediaNames.parseEpisode("Show.2x03-04.Konec")!!.let { listOf(it.season, it.episode, it.episodeEnd) })
        assertNull(MediaNames.parseEpisode("Film 1920x1080"))
        assertEquals(0, MediaNames.seasonFolder("Specials"))
        assertEquals(12, MediaNames.seasonFolder("Season 12"))
        // An episode in a season folder with just a number at the start (30 případů majora Zemana)
        val z = EpisodeNames.parseNumberedEpisode("27 Rukojmí v Bella Vista", 1)!!
        assertEquals(listOf(1, 27), listOf(z.season, z.episode))
        assertEquals("Rukojmí v Bella Vista", z.title)
        assertEquals(4, EpisodeNames.parseNumberedEpisode("04  Rubínové kříže", 1)?.episode)
        assertEquals(5, EpisodeNames.parseNumberedEpisode("E05 - Konec", 2)?.episode)
        assertEquals(3, EpisodeNames.parseNumberedEpisode("Díl 3", 1)?.episode)
        assertNull(EpisodeNames.parseNumberedEpisode("bonus", 1))
        assertNull(EpisodeNames.parseNumberedEpisode("1984 Orwell", 1), "a year is not an episode")
        // Bakaláři: folders S01 (1972), several episodes in a file, the number at the start wins; Arabela: (E03)
        assertEquals(1, MediaNames.seasonFolder("S01 (1972)"))
        assertEquals(16, MediaNames.seasonFolder("S16"))
        val tri = EpisodeNames.parseNumberedEpisode("E22 Sázka + E23 Karty + E24 Pokuta", 4)!!
        assertEquals(listOf(22, 24), listOf(tri.episode, tri.episodeEnd))
        assertEquals("Sázka + Karty + Pokuta", tri.title)
        val mix = EpisodeNames.parseNumberedEpisode("E40 - Babička + S14E12 - Boty ", 4)!!
        assertEquals(listOf(40, null), listOf(mix.episode, mix.episodeEnd))
        assertEquals("Babička + Boty", mix.title)
        assertEquals("Manželská hra", EpisodeNames.parseNumberedEpisode("E01 - Manželská hra", 1)?.title)
        val arabela = EpisodeNames.parseTaggedEpisode("Rumburak letí na Pultanelu (E03)", 1)!!
        assertEquals(3, arabela.episode)
        assertEquals("Rumburak letí na Pultanelu", arabela.title)
        assertNull(EpisodeNames.parseTaggedEpisode("Obraz (1977)", 6))
        assertEquals(
            "Ve znameni delfina",
            EpisodeNames
                .parseNumberedEpisode(
                    "E08 Vltava nase reka - Ve znameni delfina (2022)(CZ)[WebDL][1080p]",
                    1,
                )?.title
                ?.substringAfter(" - "),
        )
    }
}

class NormalizeTest {
    @Test
    fun czechAndEnglishGenresToOneKey() {
        assertEquals("fantasy", Genres.key("Fantazy"))
        assertEquals("fantasy", Genres.key("Fantasy"))
        assertEquals("science-fiction", Genres.key("Sci-Fi"))
        assertEquals("crime", Genres.key("Krimi"))
        assertEquals("kids", Genres.key("Kids"))
        assertEquals("reality", Genres.key("Reality TV"))
        assertEquals("x-loutkovymuzikal", Genres.key("Loutkový muzikál"), "unknown genre: key from the matching form")
        assertNull(Genres.key(" / "))
    }

    @Test
    fun languagesToIso6391() {
        assertEquals("cs", Languages.normalize("cze"))
        assertEquals("cs", Languages.normalize("Čeština"))
        assertEquals("en", Languages.normalize("eng"))
        assertEquals("pt", Languages.normalize("pt-BR"))
        assertNull(Languages.normalize("forced"))
        assertNull(Languages.normalize("sdh"))
        assertNull(Languages.normalize("hi"), "hi on subtitles = hearing impaired, not Hindi")
    }
}

class SubtitlesTest {
    @Test
    fun srtAAssDoWebVtt() {
        val srt = Subtitles.srt("1\n00:00:01,500 --> 00:00:03,000\nAhoj\n")
        assertTrue(srt.startsWith("WEBVTT\n\n") && "00:00:01.500 --> 00:00:03.000" in srt, srt)
        val ass =
            Subtitles.ass(
                "[Script Info]\n[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n" +
                    "Dialogue: 0,0:00:01.50,0:00:03.00,Default,,0,0,0,,{\\i1}Ahoj{\\i0}\\Nsvěte, jak se máš\n",
            )
        assertTrue("00:00:01.500 --> 00:00:03.000\nAhoj\nsvěte, jak se máš" in ass, ass)
        val cp1250 = "Žluťoučký kůň".toByteArray(charset("windows-1250"))
        assertEquals("Žluťoučký kůň", Subtitles.decode(cp1250))
        assertEquals("Žluťoučký kůň", Subtitles.decode("\uFEFFŽluťoučký kůň".toByteArray()))
    }
}

class MediaProbeTest {
    @Test
    fun summaryFromFfprobeOutput() {
        val raw =
            """
            {"streams":[
              {"codec_type":"video","codec_name":"hevc","profile":"Main 10","width":3840,"height":2160,"pix_fmt":"yuv420p10le",
               "avg_frame_rate":"24000/1001","color_transfer":"smpte2084",
               "side_data_list":[{"side_data_type":"DOVI configuration record"}],"disposition":{"default":1,"attached_pic":0}},
              {"codec_type":"audio","codec_name":"eac3","profile":"Dolby Digital Plus + Dolby Atmos","channels":6,
               "tags":{"language":"cze"},"disposition":{"default":1}},
              {"codec_type":"audio","codec_name":"eac3","channels":6,"tags":{"language":"eng"},"disposition":{"default":0}},
              {"codec_type":"subtitle","codec_name":"subrip","tags":{"language":"cze","title":"Czech [ForcedNarrative]"},"disposition":{"forced":1}},
              {"codec_type":"video","codec_name":"mjpeg","disposition":{"attached_pic":1}}],
             "format":{"format_name":"matroska,webm","duration":"6540.123","bit_rate":"20100000"},
             "chapters":[{},{},{}]}
            """.trimIndent()
        val json = MediaProbe.summarize(raw)
        listOf(
            "\"container\":\"matroska\"",
            "\"durationMs\":6540123",
            "\"codec\":\"hevc\"",
            "\"bitDepth\":10",
            "\"frameRate\":23.98",
            "\"hdr\":\"Dolby Vision + HDR10\"",
            "\"profile\":\"Dolby Digital Plus + Dolby Atmos\"",
            "\"forced\":true",
            "\"chapters\":3",
        ).forEach { assertTrue(it in json, "$it v $json") }
        assertFalse("mjpeg" in json, "a cover (attached_pic) is not video")
    }

    @Test
    fun realFfprobeOn4kHdrClip() {
        val dir = createTempDirectory("lumaframe-probe")
        try {
            val ffmpeg = runCatching { ProcessBuilder("ffmpeg", "-version").start().waitFor() == 0 }.getOrDefault(false)
            org.junit.jupiter.api.Assumptions
                .assumeTrue(ffmpeg, "ffmpeg/ffprobe není nainstalovaný – test přeskočen")
            val clip = dir.resolve("hdr.mkv")
            val p =
                ProcessBuilder(
                    "ffmpeg",
                    "-v",
                    "error",
                    "-f",
                    "lavfi",
                    "-i",
                    "testsrc2=s=1280x720:d=1:r=24",
                    "-c:v",
                    "libx265",
                    "-pix_fmt",
                    "yuv420p10le",
                    "-x265-params",
                    "log-level=error:colorprim=bt2020:transfer=smpte2084:colormatrix=bt2020nc",
                    clip.toString(),
                ).start()
            check(p.waitFor() == 0)
            val out =
                ProcessBuilder(
                    "ffprobe",
                    "-v",
                    "error",
                    "-print_format",
                    "json",
                    "-show_format",
                    "-show_streams",
                    "-show_chapters",
                    clip.toString(),
                ).start()
                    .inputStream
                    .bufferedReader()
                    .readText()
            val json = MediaProbe.summarize(out)
            assertTrue("\"hdr\":\"HDR10\"" in json && "\"width\":1280" in json, json)
        } finally {
            dir.toFile().deleteRecursively() // only the test's own temporary folder
        }
    }
}

class PlaybackDecisionTest {
    private val browser =
        ClientCapabilities(
            containers = setOf("mp4", "webm"),
            videoCodecs = setOf("h264", "vp9", "av1"),
            audioCodecs = setOf("aac", "opus", "mp3"),
            languages = listOf("cs"),
        )

    private fun file(
        container: String,
        video: String,
        hdr: String = "SDR",
        vararg audio: Pair<String, String>,
    ) = FileTech(container, video, 1920, hdr, audio.toList())

    @Test
    fun decisionByClientCapabilities() {
        assertEquals(PlaybackMode.DIRECT, PlaybackDecider.decide(file("matroska", "vp9", "SDR", "opus" to "cze"), browser).mode)
        val mkv = PlaybackDecider.decide(file("matroska", "h264", "SDR", "aac" to "cze"), browser.copy(containers = setOf("mp4")))
        assertEquals(PlaybackMode.REMUX, mkv.mode)
        assertEquals(listOf("container"), mkv.reasons)
        val hevc = PlaybackDecider.decide(file("matroska", "hevc", "HDR10", "eac3" to "cze"), browser)
        assertEquals(PlaybackMode.TRANSCODE, hevc.mode)
        assertEquals(listOf("video-codec", "hdr", "audio-codec"), hevc.reasons)
        val tv =
            browser.copy(
                videoCodecs = setOf("hevc", "h264"),
                audioCodecs = setOf("eac3", "aac"),
                containers = setOf("mkv", "mp4"),
                hdr = true,
            )
        assertEquals(
            PlaybackMode.DIRECT,
            PlaybackDecider.decide(file("matroska", "hevc", "Dolby Vision + HDR10", "eac3" to "cze"), tv).mode,
        )
        assertEquals(PlaybackMode.UNKNOWN, PlaybackDecider.decide(null, browser).mode)
    }

    @Test
    fun audioTrackInPreferredLanguage() {
        val d = PlaybackDecider.decide(file("mov", "h264", "SDR", "eac3" to "cze", "aac" to "eng", "aac" to "cze"), browser)
        assertEquals(PlaybackMode.DIRECT, d.mode)
        assertEquals(2, d.audioTrack, "the Czech track the browser supports (AAC), not the Czech E-AC-3")
    }
}

class NfoTest {
    @Test
    fun movieNfoWithIdAndTextAfterRoot() {
        val nfo =
            Nfo.parse(
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <movie><title>Pelíšky</title><year>1999</year><plot>Vánoce 1967.</plot>
                  <uniqueid type="tmdb" default="true">8834</uniqueid><uniqueid type="imdb">tt0167115</uniqueid>
                  <actor><name>Jiří Kodet</name><title>herecká role</title></actor>
                </movie>
                https://www.themoviedb.org/movie/8834
                """.trimIndent(),
            )!!
        assertEquals("Pelíšky", nfo.title, "the title from <actor> must not be used")
        assertEquals(1999, nfo.year)
        assertEquals(mapOf("tmdb" to "8834", "imdb" to "tt0167115"), nfo.ids)
    }

    @Test
    fun fullMetadataFromNfo() {
        val nfo =
            Nfo
                .parse(
                    """
                    <movie><title>Pelíšky</title><tagline>Vánoce 1967</tagline><runtime>115</runtime><mpaa>12</mpaa>
                      <genre>Komedie / Drama</genre><genre>Komedie</genre><studio>Bonton</studio><country>Česko</country>
                      <premiered>1999-03-04</premiered><set><name>Hřebejk</name></set>
                      <ratings><rating name="imdb" max="10"><value>8,1</value></rating><rating name="csfd" max="100" default="true"><value>90</value></rating></ratings>
                      <actor><name>Jiří Kodet</name><role>Kraus</role><order>1</order></actor><actor><name>Emília Vášáryová</name><order>0</order></actor>
                      <director>Jan Hřebejk</director><credits>Petr Šabach</credits>
                    </movie>
                    """.trimIndent(),
                )!!
                .extra
        assertEquals(listOf("Komedie", "Drama"), nfo.genres)
        assertEquals(115, nfo.runtimeMinutes)
        assertEquals("Hřebejk", nfo.collection)
        assertEquals(9.0, nfo.rating, "the default rating converted to 0–10")
        assertEquals(8.1, nfo.ratings["imdb"])
        assertEquals(
            listOf("Emília Vášáryová", "Jiří Kodet", "Jan Hřebejk", "Petr Šabach"),
            nfo.people.map { it.name },
            "actors by order",
        )
        assertFalse(nfo.mojibake)
        assertTrue(Nfo.parse("<movie><title>PelÃ­Å¡ky</title></movie>")!!.extra.mojibake)
    }

    @Test
    fun externalEntityIsNotLoaded() {
        val xxe = """<?xml version="1.0"?><!DOCTYPE movie [<!ENTITY x SYSTEM "file:///etc/passwd">]><movie><title>&x;</title></movie>"""
        assertNull(Nfo.parse(xxe), "an NFO with a DTD is rejected entirely (XXE protection)")
    }

    @Test
    fun nfoWithLinkOnly() {
        assertEquals(mapOf("imdb" to "tt0111161"), Nfo.parse("https://www.imdb.com/title/tt0111161/")!!.ids)
    }
}

/** A scan against a real database and a temporary library of empty files. */
class ScannerTest {
    private val root: Path = createTempDirectory("lumaframe-library")
    private lateinit var db: Database

    @AfterTest
    fun cleanUp() {
        if (::db.isInitialized) db.close()
        root.toFile().deleteRecursively() // only the test's own temporary folder
    }

    private fun file(
        rel: String,
        text: String = "",
    ) {
        val p = root.resolve(rel)
        Files.createDirectories(p.parent)
        Files.writeString(p, text)
    }

    private lateinit var scanStore: ScanStore

    private fun setup(): Triple<CatalogStore, SetupStore, LibraryScanner> {
        db = TestDatabase.fresh()
        val catalog = CatalogStore(db.dataSource)
        val setup = SetupStore(db.dataSource)
        scanStore = ScanStore(db.dataSource)
        return Triple(catalog, setup, LibraryScanner(catalog, scanStore, setup, batchSize = 3))
    }

    private fun count(
        sql: String,
        vararg args: Any,
    ): Int =
        db.dataSource.connection.use { c ->
            c.prepareStatement(sql).use { st ->
                args.forEachIndexed { i, a -> st.setObject(i + 1, a) }
                st.executeQuery().use { rs -> rs.next().let { rs.getInt(1) } }
            }
        }

    @Test
    fun nfoWithWrongRootIsNotUsed() {
        // tvshow.nfo with episode metadata (<episodedetails>) – the series must not be named after the episode
        file(
            "serialy/Bluey (2018)/tvshow.nfo",
            "<episodedetails><title>Bazén</title><season>1</season><episode>22</episode></episodedetails>",
        )
        file("serialy/Bluey (2018)/Season 1/Bluey - S01E22 - Bazén.mkv")
        file("serialy/Bluey (2018)/Season 1/Bluey - S01E22 - Bazén.nfo", "<tvshow><title>Bluey</title></tvshow>")
        val (_, setup, scanner) = setup()
        val shows = setup.createLibrary("Seriály", LibraryType.SHOWS, listOf(root.resolve("serialy").toString())).id
        val (scan, _) = scanStore.requestScan(shows)
        scanner.scan(shows, scan)
        assertEquals("done", scanStore.scan(scan)!!.state, scanStore.scan(scan)!!.error)
        assertEquals(1, count("SELECT count(*) FROM item WHERE kind = 'series' AND title = 'Bluey'"), "title from the folder")
        assertEquals(0, count("SELECT count(*) FROM item WHERE kind = 'series' AND title = 'Bazén'"))
        assertEquals(
            2,
            count("SELECT count(*) FROM item_issue WHERE code = 'nfo-wrong-kind'"),
            "the check reports tvshow.nfo with <episodedetails> and an episode NFO with <tvshow>",
        )
        assertEquals(1, count("SELECT count(*) FROM item WHERE kind = 'episode' AND title = 'Bazén'"), "no NFO: title from the file")
    }

    /** A scan of the [folder] library and the rename tools. */
    private fun renaming(
        folder: String,
        type: LibraryType,
    ): Triple<Long, cz.klucon.lumaframe.server.storage.RenamePlanStore, cz.klucon.lumaframe.server.library.renamer.MediaRenamer> {
        val (_, setup, scanner) = setup()
        val lib = setup.createLibrary(folder, type, listOf(root.resolve(folder).toString())).id
        val (scan, _) = scanStore.requestScan(lib)
        scanner.scan(lib, scan)
        val store =
            cz.klucon.lumaframe.server.storage
                .RenamePlanStore(db.dataSource)
        return Triple(
            lib,
            store,
            cz.klucon.lumaframe.server.library.renamer
                .MediaRenamer(store),
        )
    }

    @Test
    fun ingestAddsTitlesToLibrary() {
        // inbox – a loose file gets a new folder, its own folder is moved as a whole, a title already in the library
        // (same TMDB ID) goes into its folder; an unidentified file stays
        val nfo = {
            title: String,
            year: Int,
            id: Int,
            ->
            "<movie><title>$title</title><year>$year</year><uniqueid type=\"tmdb\">$id</uniqueid></movie>"
        }
        file("filmy/Starý (2001) {tmdb-5}/Starý (2001) {tmdb-5} - 1080p.mkv")
        file("filmy/Starý (2001) {tmdb-5}/Starý (2001) {tmdb-5} - 1080p.nfo", nfo("Starý", 2001, 5))
        file("prijem/Pelisky.1999.mkv")
        file("prijem/Pelisky.1999.nfo", nfo("Pelíšky", 1999, 8834))
        file("prijem/stary 2160p/Stary.2001.2160p.mkv")
        file("prijem/stary 2160p/Stary.2001.2160p.nfo", nfo("Starý", 2001, 5))
        file("prijem/nova slozka/Novy.2005.mkv")
        file("prijem/nova slozka/Novy.2005.nfo", nfo("Nový", 2005, 7))
        file("prijem/nova slozka/poster.jpg")
        file("prijem/neznamy.mkv")
        val (_, setup, scanner) = setup()
        val lib = setup.createLibrary("Filmy", LibraryType.MOVIES, listOf(root.resolve("filmy").toString())).id
        assertTrue(setup.setInbox(lib, root.resolve("prijem").toString()))
        assertEquals(listOf(root.resolve("filmy").toString()), setup.libraries().single().libraryFolders)
        val (scan, _) = scanStore.requestScan(lib)
        scanner.scan(lib, scan)
        val store = RenamePlanStore(db.dataSource)
        val renamer = MediaRenamer(store)
        assertEquals(3, renamer.checkInboxes(), "three identified titles in the inbox")
        assertEquals(0, renamer.checkInboxes(), "no new proposals without an inbox change")
        val plan = store.proposals.autoPlans(lib).single()
        val ops = store.ops(plan).filter { it.reason == "inbox" || it.source.contains("/prijem/") }
        val filmy = root.resolve("filmy").toString()
        val pelisky = ops.filter { it.title == "Pelíšky" }.map { it.target }
        assertEquals(
            listOf(
                "$filmy/Pelíšky (1999) {tmdb-8834}/Pelíšky (1999) {tmdb-8834}.mkv",
                "$filmy/Pelíšky (1999) {tmdb-8834}/Pelíšky (1999) {tmdb-8834}.nfo",
            ),
            pelisky,
        )
        val stary = ops.filter { it.title == "Starý" }
        assertTrue(stary.all { it.target.startsWith("$filmy/Starý (2001) {tmdb-5}/Starý (2001) {tmdb-5}") }, stary.toString())
        assertEquals("$filmy/Nový (2005) {tmdb-7}", ops.single { it.title == "Nový" && it.kind == "folder" }.target)
        assertTrue(ops.none { it.source.endsWith("neznamy.mkv") } && ops.all { it.status == "planned" }, ops.toString())
        assertEquals(ops.size, renamer.apply(plan))
        assertTrue(Files.exists(root.resolve("filmy/Nový (2005) {tmdb-7}/poster.jpg")), "the inbox folder including images")
        assertTrue(Files.exists(root.resolve("filmy/Starý (2001) {tmdb-5}/Starý (2001) {tmdb-5} - 1080p.mkv")), "original stays")
        assertEquals(
            2,
            Files.list(root.resolve("filmy/Starý (2001) {tmdb-5}")).use { s ->
                s.filter { it.toString().endsWith(".mkv") }.count()
            },
        )
        assertTrue(Files.exists(root.resolve("prijem/neznamy.mkv")))
        assertEquals(ops.size, renamer.undo(plan))
        assertTrue(
            Files.exists(root.resolve("prijem/nova slozka/poster.jpg")) && Files.exists(root.resolve("prijem/Pelisky.1999.nfo")),
            "undo",
        )
    }

    @Test
    fun movieRenamePlanApplyRevert() {
        // a movie with companion files → before → after plan, a collision blocks the title, apply, undo
        file("filmy/pelisky 1999/Pelisky.1999.1080p.mkv")
        file(
            "filmy/pelisky 1999/Pelisky.1999.1080p.nfo",
            "<movie><title>Pelíšky</title><year>1999</year><uniqueid type=\"tmdb\">8834</uniqueid></movie>",
        )
        file("filmy/pelisky 1999/Pelisky.1999.1080p.cs.forced.srt")
        file("filmy/pelisky 1999/poster.jpg")
        file("filmy/Kolize (2000)/Kolize (2000).mkv")
        file(
            "filmy/Kolize (2000)/Kolize (2000).nfo",
            "<movie><title>Kolize</title><year>2000</year><uniqueid type=\"tmdb\">1</uniqueid></movie>",
        )
        file("filmy/Kolize (2000) {tmdb-1}/jine.txt")
        val (films, store, renamer) = renaming("filmy", LibraryType.MOVIES)
        val plan = renamer.plan(films)
        val pelisky = store.ops(plan).filter { it.title == "Pelíšky" }
        val base = "Pelíšky (1999) {tmdb-8834}"
        assertEquals(
            listOf("$base.mkv", "$base.cs.forced.srt", "$base.nfo", base),
            pelisky.map { it.target.substringAfterLast('/') },
        )
        assertTrue(
            store.ops(plan).filter { it.title == "Kolize" }.all { it.status == "blocked" },
            "the target folder exists → title blocked",
        )
        assertEquals(0, renamer.apply(plan, setOf(-1L)), "another title – nothing is applied")
        assertEquals("planned", store.plan(plan)?.status, "the plan stays open")
        assertEquals(pelisky.size, renamer.apply(plan, setOf(pelisky.first().itemId!!)))
        assertEquals("applied", store.plan(plan)?.status)
        val movieDir = root.resolve("filmy/$base")
        assertTrue(Files.exists(movieDir.resolve("$base.cs.forced.srt")))
        assertTrue(Files.exists(movieDir.resolve("poster.jpg")), "the folder's files go with the folder")
        assertTrue(Files.exists(root.resolve("filmy/Kolize (2000)/Kolize (2000).mkv")), "a blocked title does not change")
        assertEquals(pelisky.size, renamer.undo(plan))
        assertTrue(Files.exists(root.resolve("filmy/pelisky 1999/Pelisky.1999.1080p.cs.forced.srt")), "undo including companion files")
        assertEquals("undone", store.plan(plan)?.status)
    }

    @Test
    fun mediaCheckProposalsRejectionAndAgain() {
        // Media check prepares a proposal, a rejected one is not offered at the next check, Offer again brings it back
        file("filmy/pelisky 1999/Pelisky.1999.mkv")
        file(
            "filmy/pelisky 1999/Pelisky.1999.nfo",
            "<movie><title>Pelíšky</title><year>1999</year><uniqueid type=\"tmdb\">8834</uniqueid></movie>",
        )
        val (films, store, renamer) = renaming("filmy", LibraryType.MOVIES)
        assertEquals(1, renamer.check(films))
        val (plan, _, op) = store.proposals.proposalOps(films, listOf("planned")).first()
        renamer.reject(plan, setOf(op.itemId!!))
        assertEquals(0, renamer.check(films), "the same rejected proposal is not offered again")
        assertEquals(
            1,
            store.proposals
                .proposalOps(films, listOf("rejected"))
                .map { it.third.itemId }
                .distinct()
                .size,
        )
        assertTrue(store.proposals.proposalOps(films, listOf("planned")).isEmpty())
        val (newPlan, _, rejected) = store.proposals.proposalOps(films, listOf("rejected")).first()
        renamer.reject(newPlan, setOf(rejected.itemId!!), restore = true)
        assertEquals(1, renamer.check(films), "a proposal again after Offer again")
        val (last, _, open) = store.proposals.proposalOps(films, listOf("planned")).first()
        assertTrue(renamer.apply(last, setOf(open.itemId!!)) > 0)
        assertEquals(0, renamer.check(films), "nothing proposed after applying")
    }

    @Test
    fun seriesRename() {
        // a series without SxxEyy in the folder S01 (1976) → episodes, season folder and series folder according to the template
        file(
            "serialy/Zeman/tvshow.nfo",
            "<tvshow><title>Major Zeman</title><year>1976</year><uniqueid type=\"tmdb\">3064</uniqueid></tvshow>",
        )
        file("serialy/Zeman/S01 (1976)/02 Vyznavači ohně.mp4")
        file("serialy/Zeman/S01 (1976)/02 Vyznavači ohně.nfo", "<episodedetails><title>Vyznavači ohně</title></episodedetails>")
        val (shows, store, renamer) = renaming("serialy", LibraryType.SHOWS)
        // The episode title from TMDB (numbered differently than ČSFD) is not carried into the file – the title from the file is used.
        db.dataSource.connection.use { c ->
            c.createStatement().execute("UPDATE item SET title = 'Cizí díl z TMDB' WHERE kind = 'episode'")
            c.createStatement().execute(
                "UPDATE item_field SET source = 'provider' WHERE field = 'title' " +
                    "AND item_id IN (SELECT id FROM item WHERE kind = 'episode')",
            )
        }
        val plan = renamer.plan(shows)
        assertEquals(
            listOf(
                "S01 (1976)/Major Zeman - S01E02 - Vyznavači ohně.mp4",
                "S01 (1976)/Major Zeman - S01E02 - Vyznavači ohně.nfo",
                "Zeman/Season 01",
                "serialy/Major Zeman (1976) {tmdb-3064}",
            ),
            store.ops(plan).map {
                it.target
                    .split('/')
                    .takeLast(2)
                    .joinToString("/")
            },
        )
        renamer.apply(plan)
        assertTrue(Files.exists(root.resolve("serialy/Major Zeman (1976) {tmdb-3064}/Season 01/Major Zeman - S01E02 - Vyznavači ohně.mp4")))
    }

    @Test
    fun moviesSeriesAndMixedLibrary() {
        file("filmy/Pelíšky (1999)/Pelíšky (1999).mkv")
        file("filmy/Pelíšky (1999)/Pelíšky (1999).nfo", "<movie><title>Pelíšky</title><uniqueid type=\"tmdb\">8834</uniqueid></movie>")
        file("filmy/Pelíšky (1999)/Pelíšky (1999)-poster.jpg")
        file("filmy/Dlouhá cesta (2021)/Dlouhá cesta (2021) part1.mkv")
        file("filmy/Dlouhá cesta (2021)/Dlouhá cesta (2021) part2.mkv")
        file("filmy/Avatar (2009)/Avatar (2009) - 1080p.mkv")
        file("filmy/Avatar (2009)/Avatar (2009) - 2160p.mkv")
        file("filmy/Avatar (2009)/extras/Natáčení.mkv")
        file("filmy/@eaDir/Smetí (2000).mkv")
        file("filmy/Nekanonicky.Nazev.2023.mkv")
        file("serialy/Rodina (2022)/tvshow.nfo", "<tvshow><title>Rodina Novákových</title></tvshow>")
        file("serialy/Rodina (2022)/Season 1/Rodina - S01E01 - Pilot.mkv")
        file("serialy/Rodina (2022)/Season 1/Rodina - S01E02-E03 - Dvojdíl.mkv")
        file("serialy/Rodina (2022)/Season 0/Rodina - S00E01 - Speciál.mkv")
        file("serialy/Rodina (2022)/Season 1/bonus.mkv")
        file("serialy/Zeman (1976)/Season 01/27 Rukojmí v Bella Vista.mp4")
        file("serialy/Zeman (1976)/Season 01/04  Rubínové kříže.avi")
        file("deti/Tlapky (2023)/Tlapky (2023).mkv")
        file("deti/Kamarádi (2020)/Season 1/Kamarádi - S01E01 - Klíč.mkv")
        val (catalog, setup, scanner) = setup()
        val films = setup.createLibrary("Filmy", LibraryType.MOVIES, listOf(root.resolve("filmy").toString())).id
        val shows = setup.createLibrary("Seriály", LibraryType.SHOWS, listOf(root.resolve("serialy").toString())).id
        val kids = setup.createLibrary("Děti", LibraryType.MIXED, listOf(root.resolve("deti").toString())).id
        for (lib in listOf(films, shows, kids)) {
            val (scan, _) = scanStore.requestScan(lib)
            scanner.scan(lib, scan)
            assertEquals("done", scanStore.scan(scan)!!.state, scanStore.scan(scan)!!.error)
        }
        val counts = catalog.counts()
        assertEquals(4, counts.getValue(films).movies, "Pelíšky, Dlouhá cesta (2 parts), Avatar (2 versions), non-canonical")
        assertEquals(1, counts.getValue(films).unidentified)
        assertEquals(2, count("SELECT count(*) FROM media_file f JOIN item i ON i.id = f.item_id WHERE i.title = 'Avatar'"))
        assertEquals(1, count("SELECT count(*) FROM item WHERE title = 'Pelíšky' AND metadata_from = 'nfo'"))
        assertEquals(1, count("SELECT count(*) FROM external_id WHERE provider = 'tmdb' AND value = '8834'"))
        assertEquals(1, count("SELECT count(*) FROM item_image WHERE kind = 'poster'"))
        assertEquals(2, counts.getValue(shows).series)
        assertEquals(5, counts.getValue(shows).episodes, "Rodina 3 episodes + Zeman 2 episodes with just a number in the season folder")
        assertEquals(
            1,
            count("SELECT count(*) FROM item WHERE kind = 'episode' AND episode_number = 27 AND title = 'Rukojmí v Bella Vista'"),
        )
        assertEquals(1, count("SELECT count(*) FROM item WHERE kind = 'series' AND title = 'Rodina Novákových'"))
        assertEquals(3, count("SELECT count(*) FROM item WHERE kind = 'season' AND library_id = ?", shows))
        assertEquals(1, count("SELECT count(*) FROM item WHERE kind = 'episode' AND episode_end = 3"))
        assertEquals(1, counts.getValue(kids).movies, "mixed library: movie")
        assertEquals(1, counts.getValue(kids).series, "mixed library: series by Season 1")
    }

    @Test
    fun musicArtistsAlbumsTracks() {
        file("hudba/Kryštof/Inzerát (2003)/01 - Atlantida.mp3")
        file("hudba/Kryštof/Inzerát (2003)/02 - Obchod s iluzemi.mp3")
        file("hudba/Kryštof/Inzerát (2003)/cover.jpg")
        file("hudba/Kryštof/Rubikon (2019)/CD 1/01 Úvod.flac")
        file("hudba/Kryštof/Rubikon (2019)/CD 2/01 Závěr.flac")
        file("hudba/Kryštof/artist.jpg")
        file("hudba/Olympic - Želva (1968)/1-03 Dej mi víc své lásky.mp3")
        file("hudba/volná skladba.mp3")
        val (catalog, setup, scanner) = setup()
        val lib = setup.createLibrary("Hudba", LibraryType.MUSIC, listOf(root.resolve("hudba").toString())).id

        fun scan() {
            val (id, _) = scanStore.requestScan(lib)
            scanner.scan(lib, id)
            assertEquals("done", scanStore.scan(id)!!.state, scanStore.scan(id)!!.error)
        }
        scan()
        val counts = catalog.counts().getValue(lib)
        assertEquals(listOf(1, 4, 6), listOf(counts.artists, counts.albums, counts.tracks), "Kryštof; Inzerát, Rubikon, Želva, root")
        assertEquals(
            2,
            count("SELECT count(*) FROM item a JOIN item r ON r.id = a.parent_id WHERE a.kind = 'album' AND r.title = 'Kryštof'"),
        )
        assertEquals(1, count("SELECT count(*) FROM item WHERE kind = 'album' AND title = 'Inzerát' AND year = 2003"))
        assertEquals(1, count("SELECT count(*) FROM item WHERE kind = 'track' AND title = 'Atlantida' AND episode_number = 1"))
        val atlantida = count("SELECT id FROM item WHERE title = 'Atlantida'").toLong()
        assertTrue(
            cz.klucon.lumaframe.server.storage
                .CatalogQueries(db.dataSource)
                .imagePath(atlantida, "poster")
                ?.second
                ?.endsWith("Inzerát (2003)/cover.jpg") == true,
            "the track takes over the album cover",
        )
        assertEquals(
            1,
            count("SELECT count(*) FROM item WHERE kind = 'track' AND title = 'Závěr' AND season_number = 2"),
            "disc from the CD 2 folder",
        )
        val zelva = "SELECT count(*) FROM item_person p JOIN item a ON a.id = p.item_id WHERE a.title = 'Želva' AND p.name = 'Olympic'"
        assertEquals(1, count(zelva), "artist from the Artist - Album name")
        assertEquals(1, count("SELECT count(*) FROM item WHERE kind = 'track' AND season_number = 1 AND episode_number = 3"))
        val images = "SELECT count(*) FROM item_image i JOIN item a ON a.id = i.item_id WHERE a.kind IN ('artist', 'album')"
        assertEquals(2, count("$images AND i.path NOT LIKE 'embedded:%'"), "artist.jpg, cover.jpg")
        assertEquals(3, count("$images AND i.path LIKE 'embedded:%'"), "Rubikon, Želva and root: embedded cover")
        // tags from the analysis replace the title and track number and a repeated scan does not overwrite them
        val fileId = count("SELECT f.id FROM media_file f JOIN item i ON i.id = f.item_id WHERE i.title = 'Obchod s iluzemi'").toLong()
        ProbeStore(db.dataSource).save(
            FileToProbe(fileId, "", 0, java.time.Instant.EPOCH),
            "{\"tags\": {\"title\": \"Obchod s iluzemi (live)\", \"track\": \"7/12\"}}",
            null,
        )
        scan()
        assertEquals(
            1,
            count("SELECT count(*) FROM item WHERE title = 'Obchod s iluzemi (live)' AND episode_number = 7 AND metadata_from = 'tag'"),
        )
    }

    @Test
    fun trackTitle() {
        assertEquals(ParsedTrack("Atlantida", 1, null), AudioNames.parseTrack("01 - Atlantida"))
        assertEquals(ParsedTrack("Dej mi víc", 3, 1), AudioNames.parseTrack("1-03 Dej mi víc"))
        assertEquals(ParsedTrack("Intro", 2, null), AudioNames.parseTrack("02. Intro"))
        assertEquals(ParsedTrack("Bez čísla", null, null), AudioNames.parseTrack("Bez čísla"))
        assertEquals(2, AudioNames.discNumber("CD 2"))
    }

    @Test
    fun spokenWord() {
        file("audio/Karel Čapek/Válka s mloky (1936)/02 Kapitola.mp3")
        file("audio/Karel Čapek/Válka s mloky (1936)/10 Kapitola.mp3")
        file("audio/Karel Čapek/Válka s mloky (1936)/01 Kapitola.mp3")
        file("audio/Karel Čapek/Válka s mloky (1936)/cover.jpg")
        file("audio/Karel Čapek/Válka s mloky (1936)/desc.txt", "Satirický román.")
        file("audio/Pohádky/O pejskovi/CD 2/01.mp3")
        file("audio/Pohádky/O pejskovi/CD 1/01.mp3")
        file("audio/Pohádky/O pejskovi/CD 1/02.mp3")
        file("audio/Jaroslav Hašek - Švejk.m4b")
        file("audio/Jaroslav Hašek - Švejk.jpg")
        file("audio/Prázdná složka/poznámka.txt")
        val (catalog, setup, scanner) = setup()
        val lib = setup.createLibrary("Mluvené slovo", LibraryType.AUDIOBOOKS, listOf(root.resolve("audio").toString())).id
        val (scan, _) = scanStore.requestScan(lib)
        scanner.scan(lib, scan)
        assertEquals("done", scanStore.scan(scan)!!.state, scanStore.scan(scan)!!.error)
        assertEquals(3, catalog.counts().getValue(lib).audiobooks, "Válka s mloky, O pejskovi (2 CD), Švejk (M4B)")
        val parts =
            "SELECT string_agg(substring(f.path from '[^/]+/[^/]+$'), ',' ORDER BY f.part) " +
                "FROM media_file f JOIN item i ON i.id = f.item_id"
        assertEquals(
            1,
            count(
                "SELECT count(*) FROM ($parts WHERE i.title = 'Válka s mloky') x(p) " +
                    "WHERE p LIKE '%01 Kapitola.mp3,%02 Kapitola.mp3,%10 Kapitola.mp3'",
            ),
            "chapters in natural order",
        )
        assertEquals(
            1,
            count("SELECT count(*) FROM ($parts WHERE i.title = 'O pejskovi') x(p) WHERE p = 'CD 1/01.mp3,CD 1/02.mp3,CD 2/01.mp3'"),
        )
        assertEquals(1, count("SELECT count(*) FROM item WHERE title = 'Válka s mloky' AND year = 1936 AND plot = 'Satirický román.'"))
        assertEquals(1, count("SELECT count(*) FROM item_person WHERE kind = 'author' AND name = 'Karel Čapek'"))
        assertEquals(
            1,
            count(
                "SELECT count(*) FROM item_person p JOIN item i ON i.id = p.item_id WHERE i.title = 'Švejk' AND p.name = 'Jaroslav Hašek'",
            ),
        )
        assertEquals(
            2,
            count("SELECT count(*) FROM item_image WHERE kind = 'poster' AND path NOT LIKE 'embedded:%'"),
            "cover.jpg and the M4B image",
        )
        assertEquals(
            1,
            count("SELECT count(*) FROM item_image WHERE path LIKE 'embedded:%/CD 1/01.mp3'"),
            "without an image: embedded cover",
        )
    }

    @Test
    fun naturalSorting() {
        assertEquals(
            listOf("1.mp3", "2.mp3", "10.mp3", "Cd 11"),
            listOf("10.mp3", "Cd 11", "2.mp3", "1.mp3").sortedWith(AudioNames.NATURAL),
        )
        assertTrue(AudioNames.isDiscFolder("CD 1") && AudioNames.isDiscFolder("Disc2") && !AudioNames.isDiscFolder("Kapitola 1"))
    }

    @Test
    fun rescanRemovesMissingButUnavailableDiskNothing() {
        file("filmy/A (2001)/A (2001).mkv")
        file("filmy/B (2002)/B (2002).mkv")
        val (catalog, setup, scanner) = setup()
        val lib = setup.createLibrary("Filmy", LibraryType.MOVIES, listOf(root.resolve("filmy").toString())).id

        fun rescan(): String {
            val (scan, _) = scanStore.requestScan(lib)
            scanner.scan(lib, scan)
            return scanStore.scan(scan)!!.state
        }
        assertEquals("done", rescan())
        val added = count("SELECT count(*) FROM item WHERE title = 'A' AND added_at < now() + interval '1 hour'")
        Files.delete(root.resolve("filmy/B (2002)/B (2002).mkv"))
        assertEquals("done", rescan())
        assertEquals(1, catalog.itemCount(lib), "a vanished movie is removed")
        assertEquals(added, count("SELECT count(*) FROM item WHERE title = 'A'"), "a remaining item is not created again")

        // an empty mount point (disk not mounted): nothing is deleted
        Files.delete(root.resolve("filmy/A (2001)/A (2001).mkv"))
        assertEquals("failed", rescan())
        assertEquals(1, catalog.itemCount(lib))
        // the folder is missing entirely: nothing either
        root.resolve("filmy").toFile().deleteRecursively()
        assertEquals("failed", rescan())
        assertEquals(1, catalog.itemCount(lib))
    }

    @Test
    fun lockedFieldsSubtitlesPeopleAndInconsistencies() {
        file("filmy/Pelíšky (1999)/Pelíšky (1999).mkv")
        file("filmy/Pelíšky (1999)/Pelíšky (1999).cs.srt")
        file("filmy/Pelíšky (1999)/Pelíšky (1999).cs.forced.srt")
        file("filmy/Pelíšky (1999)/Pelíšky (1999).en.sdh.ass")
        file("filmy/Pelíšky (1999)/Pelíšky (1999).cze.srt")
        file("filmy/Pelíšky (1999)/.actors/Jiří_Kodet.jpg")
        file(
            "filmy/Pelíšky (1999)/Pelíšky (1999).nfo",
            "<movie><title>Pelíšky</title><year>1998</year><genre>Komedie</genre><actor><name>Jiří Kodet</name></actor></movie>",
        )
        val (catalog, setup, scanner) = setup()
        val lib = setup.createLibrary("Filmy", LibraryType.MOVIES, listOf(root.resolve("filmy").toString())).id

        fun rescan() = scanner.scan(lib, scanStore.requestScan(lib).first)
        rescan()
        assertEquals(4, count("SELECT count(*) FROM subtitle_file"))
        assertEquals(3, count("SELECT count(*) FROM subtitle_file WHERE language = 'cs'"), "cze → cs")
        assertEquals(1, count("SELECT count(*) FROM item_genre WHERE genre = 'comedy' AND label = 'Komedie'"))
        assertEquals(1, count("SELECT count(*) FROM subtitle_file WHERE language = 'cs' AND forced"))
        assertEquals(1, count("SELECT count(*) FROM subtitle_file WHERE language = 'en' AND sdh AND format = 'ass'"))
        assertEquals(1, count("SELECT count(*) FROM item_person WHERE name = 'Jiří Kodet' AND image_path LIKE '%.actors/Jiří_Kodet.jpg'"))
        assertEquals(1, count("SELECT count(*) FROM item_issue WHERE code = 'year-mismatch'"), "year 1998 in the NFO, 1999 in the folder")
        assertEquals(
            1,
            count("SELECT count(*) FROM item_field WHERE field = 'genres' AND value = '[\"Komedie\"]'::jsonb AND source = 'nfo'"),
        )
        // the user locks the title; the next scan does not overwrite it
        db.dataSource.connection.use { c ->
            c.createStatement().use {
                it.executeUpdate("UPDATE item SET title = 'Pelíšky (můj název)'")
                it.executeUpdate(
                    "UPDATE item_field SET value = '\"Pelíšky (můj název)\"', source = 'user', locked = true WHERE field = 'title'",
                )
            }
        }
        rescan()
        assertEquals(1, count("SELECT count(*) FROM item WHERE title = 'Pelíšky (můj název)'"))
        assertEquals(1, count("SELECT count(*) FROM item_field WHERE field = 'title' AND locked AND source = 'user'"))
        assertEquals(1, catalog.itemCount(lib))
    }

    @Test
    fun incrementalScanChangesOnlyAffectedFolders() {
        file("filmy/A (2001)/A (2001).mkv")
        file("filmy/B (2002)/B (2002).mkv")
        val (catalog, setup, scanner) = setup()
        val lib = setup.createLibrary("Filmy", LibraryType.MOVIES, listOf(root.resolve("filmy").toString())).id
        scanner.scan(lib, scanStore.requestScan(lib).first)
        // A disappears but the scan does not cover it; B disappears and the scan covers it; C is added
        Files.delete(root.resolve("filmy/A (2001)/A (2001).mkv"))
        Files.delete(root.resolve("filmy/B (2002)/B (2002).mkv"))
        file("filmy/C (2003)/C (2003).mkv")
        val paths = listOf("filmy/B (2002)", "filmy/C (2003)").map { root.resolve(it).toString() }
        val scan = scanStore.requestScan(lib, paths).first
        scanner.scan(lib, scan)
        assertEquals("done", scanStore.scan(scan)!!.state)
        assertEquals(1, count("SELECT count(*) FROM item WHERE title = 'A'"), "nothing outside the scanned folders is deleted")
        assertEquals(0, count("SELECT count(*) FROM item WHERE title = 'B'"))
        assertEquals(1, count("SELECT count(*) FROM item WHERE title = 'C'"))
        assertEquals(2, catalog.itemCount(lib))
    }

    @Test
    fun libraryHealthCheck() {
        file("filmy/Dobrý (2001)/Dobrý (2001).mkv")
        file("filmy/Dobrý (2001)/Dobrý (2001).nfo", "<movie><title>Dobrý</title></movie>")
        file("filmy/Dobrý (2001)/Dobrý (2001)-poster.jpg")
        file("filmy/Dobrý (2001)/Starý název (2001).cs.srt")
        file("filmy/Bez NFO (2002)/Bez NFO (2002).mkv")
        file("filmy/Prázdná (2003)/Prázdná (2003).nfo", "<movie/>")
        file("filmy/divny.nazev.mkv")
        file("serialy/Seriál (2020)/Season 1/bonus.mkv")
        val (_, setup, scanner) = setup()
        val films = setup.createLibrary("Filmy", LibraryType.MOVIES, listOf(root.resolve("filmy").toString())).id
        val shows = setup.createLibrary("Seriály", LibraryType.SHOWS, listOf(root.resolve("serialy").toString())).id
        for (lib in listOf(films, shows)) scanner.scan(lib, scanStore.requestScan(lib).first)
        val health =
            cz.klucon.lumaframe.server.storage
                .HealthQueries(db.dataSource)
        val f = health.health(films)
        assertEquals(1, f.counts["non-canonical"], f.counts.toString())
        assertEquals(1, f.counts["missing-nfo"], "Without NFO; a non-canonical one is not counted twice")
        assertEquals(2, f.counts["missing-poster"])
        assertEquals(1, f.counts["orphan-subtitle"])
        assertEquals(1, f.counts["empty-folder"])
        assertTrue(f.problems.any { it.code == "empty-folder" && it.path.endsWith("Prázdná (2003)") })
        val s = health.health(shows)
        assertEquals(1, s.counts["unplaced-file"])
        assertEquals(1, s.counts["no-episodes"])
        assertTrue(s.scannedAt != null)
    }

    @Test
    fun pendingScansAreMerged() {
        val (_, setup, _) = setup()
        file("filmy/A (2001)/A (2001).mkv")
        val lib = setup.createLibrary("Filmy", LibraryType.MOVIES, listOf(root.resolve("filmy").toString())).id
        val first = scanStore.requestScan(lib, listOf("/x"))
        val second = scanStore.requestScan(lib, listOf("/y", "/x"))
        assertEquals(first.first, second.first)
        assertEquals(listOf("/x", "/y"), scanStore.scan(first.first)!!.paths)
        scanStore.requestScan(lib)
        assertNull(scanStore.scan(first.first)!!.paths, "a full scan absorbs an incremental one")
        assertEquals(root.resolve("filmy/A"), LibraryWatcher.topLevel(root.resolve("filmy"), root.resolve("filmy/A/Season 1/x.mkv")))
        assertNull(LibraryWatcher.topLevel(root.resolve("filmy"), root.resolve("filmy")))
        assertNull(LibraryWatcher.topLevel(root.resolve("filmy"), root.resolve("filmy/.skryte/x")))
    }

    @Test
    fun fileChangeShowsWithinFiveSeconds() {
        file("filmy/A (2001)/A (2001).mkv")
        val (catalog, setup, scanner) = setup()
        val lib = setup.createLibrary("Filmy", LibraryType.MOVIES, listOf(root.resolve("filmy").toString())).id
        val scans =
            ScanService(
                catalog,
                scanStore,
                cz.klucon.lumaframe.server.storage
                    .JobQueue(db.dataSource),
                scanner,
            )
        scans.start()
        scans.request(lib)
        val watcher = LibraryWatcher(scans, { setup.libraries() }, quietMillis = 300)
        watcher.start()
        try {
            waitUntil { catalog.itemCount(lib) == 1 }
            val t0 = System.nanoTime()
            file("filmy/Nový (2024)/Nový (2024).mkv")
            waitUntil { count("SELECT count(*) FROM item WHERE title = 'Nový'") == 1 }
            val seconds = (System.nanoTime() - t0) / 1e9
            assertTrue(seconds < 5, "new movie in the catalog after $seconds s (budget < 5 s)")
        } finally {
            watcher.stop()
            scans.stop()
        }
    }

    private fun waitUntil(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!condition()) {
            check(System.nanoTime() < deadline) { "condition not met within 10 s" }
            Thread.sleep(50)
        }
    }

    @Test
    fun concurrentRequestsForTwoScansReturnSameOne() {
        val (catalog, setup, _) = setup()
        file("filmy/A (2001)/A (2001).mkv")
        val lib = setup.createLibrary("Filmy", LibraryType.MOVIES, listOf(root.resolve("filmy").toString())).id
        val first = scanStore.requestScan(lib)
        val second = scanStore.requestScan(lib)
        assertTrue(first.second)
        assertEquals(first.first, second.first)
        assertFalse(second.second)
    }
}

class EmbeddedCoversTest {
    private val dir: Path = createTempDirectory("lumaframe-covers")

    @AfterTest
    fun cleanUp() {
        dir.toFile().deleteRecursively() // only the test's own temporary folder
    }

    @Test
    fun regularImageAndEmbeddedCover() {
        val covers = EmbeddedCovers(dir, ffmpeg = null)
        assertEquals(Path.of("/media/a/cover.jpg"), covers.resolve("/media/a/cover.jpg"))
        assertNull(covers.resolve(EmbeddedCovers.of(dir.resolve("chybí.mp3"))), "no cover without ffmpeg and without a file")
        val ffmpeg = System.getenv("LUMAFRAME_FFMPEG") ?: return
        val song = dir.resolve("píseň.mp3")
        val made =
            ProcessBuilder(
                ffmpeg,
                "-v",
                "error",
                "-f",
                "lavfi",
                "-i",
                "anullsrc=r=44100:cl=mono",
                "-f",
                "lavfi",
                "-i",
                "color=c=red:s=64x64",
                "-t",
                "1",
                "-map",
                "0:a",
                "-map",
                "1:v",
                "-frames:v",
                "1",
                "-c:v",
                "mjpeg",
                "-disposition:v",
                "attached_pic",
                "-id3v2_version",
                "3",
                song.toString(),
            ).redirectErrorStream(true).start().waitFor() == 0
        if (!made) return
        val cover = EmbeddedCovers(dir, ffmpeg).resolve(EmbeddedCovers.of(song))
        assertTrue(cover != null && Files.size(cover) > 0, "cover extracted from the file")
    }
}

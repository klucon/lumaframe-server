/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LiveDashTest {
    private val mpd =
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="dynamic">
          <Location>https://cdn.example/tok_SECRET/live/manifest.mpd</Location>
          <Period id="1">
            <AdaptationSet contentType="audio" lang="ads">
              <Accessibility schemeIdUri="urn:mpeg:dash:role:2011" value="description"/>
              <SegmentTemplate initialization="a-${'$'}RepresentationID${'$'}-init.mp4" media="a-${'$'}Time${'$'}.mp4"/>
            </AdaptationSet>
            <AdaptationSet contentType="text" lang="cs">
              <BaseURL>subs/</BaseURL>
              <BaseURL>https://backup.example/subs/</BaseURL>
              <SegmentTemplate media="https://cdn2.example/x/t-${'$'}Time${'$'}.mp4"/>
            </AdaptationSet>
          </Period>
        </MPD>
        """.trimIndent()

    @Test
    fun manifestWithoutProviderUrls() {
        val sessions = LiveDashSessions()
        val session = sessions.open("viewer", "oneplay", "https://cdn.example/tok_SECRET/live/manifest.mpd", null)
        val out = DashManifest.rewrite(mpd, URI(session.manifest), "/api/v1/live/dash/${session.id}/b/", session::register)
        assertFalse("SECRET" in out, out)
        assertFalse("cdn.example" in out || "cdn2.example" in out || "backup.example" in out, out)
        assertFalse("<Location" in out)
        assertTrue("<BaseURL>/api/v1/live/dash/${session.id}/b/1/</BaseURL>" in out, out)
        assertTrue("value=\"description\"" in out, "the audio description role stays")
        assertEquals("https://cdn.example/tok_SECRET/live/", session.bases["1"])
        assertEquals("https://cdn.example/tok_SECRET/live/subs/", session.bases["2"])
        assertEquals("https://cdn2.example/x/", session.bases["3"])
        assertTrue("/b/3/t-\$Time\$.mp4" in out, out)
    }

    @Test
    fun segmentOnlyUnderRegisteredUrl() {
        val session = LiveDashSessions().open("viewer", "oneplay", "https://cdn.example/live/manifest.mpd?token=abc", null)
        val base = session.register("https://cdn.example/live/?token=abc")
        assertEquals("https://cdn.example/live/a-1.mp4?token=abc", session.target(base, "a-1.mp4", null))
        assertEquals("https://cdn.example/live/a-1.mp4?x=1", session.target(base, "a-1.mp4", "x=1"))
        assertNull(session.target(base, "../../etc", null))
        assertNull(session.target(base, "//evil.example/x", null))
        assertNull(session.target("99", "a.mp4", null))
    }

    @Test
    fun onlyOneViewerSession() {
        val sessions = LiveDashSessions()
        val first = sessions.open("viewer", "oneplay", "https://cdn.example/a.mpd", null)
        sessions.open("viewer", "oneplay", "https://cdn.example/b.mpd", null)
        assertNull(sessions.get(first.id))
        assertEquals(1, sessions.active("oneplay"))
        assertEquals(0, sessions.active("oneplay", except = "viewer"))
    }

    @Test
    fun rejectsDoctype() {
        assertFailsWith<Exception> {
            DashManifest.rewrite(
                "<?xml version=\"1.0\"?><!DOCTYPE x [<!ENTITY e SYSTEM \"file:///etc/passwd\">]><MPD>&e;</MPD>",
                URI("https://a/b.mpd"),
                "/p/",
            ) {
                "1"
            }
        }
    }
}

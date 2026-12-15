package com.example.shindenpocket.ui

import com.example.shindenpocket.data.EpisodeSource
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackWebScriptTest {

    private val source = EpisodeSource(
        service = "Cda",
        quality = "1080p",
        languages = listOf("Polski", "Japoński"),
        addedAt = null,
        playerId = "98765"
    )

    @Test
    fun `strict selection uses exact online id and records click without marking it as proof`() {
        val js = playbackSourceSelectionScript(source)

        assertTrue(js.contains("\"98765\""))
        assertTrue(js.contains("\"Cda\""))
        assertTrue(js.contains("__ppSelection"))
        assertTrue(js.contains("rowIds(row).indexOf(onlineId)"))
        assertTrue(js.contains("rows.filter(metadataMatches)"))
        // Stan kliknięcia jest tylko zapisywany; gotowość potwierdza sonda.
        assertTrue(js.contains("clicked: !!clicked"))
    }

    @Test
    fun `legacy helper never uses an ordinal fallback`() {
        val js = playerSelectionScript(source, 2)

        assertTrue(js.contains("\"98765\""))
        assertTrue(js.contains("\"Cda\""))
        assertEquals(playbackSourceSelectionScript(source), js)
    }

    @Test
    fun `source key is stable and matches the probe key format`() {
        assertEquals("98765|cda|1080p|Polski,Japoński", playbackSourceKey(source))
        assertEquals(
            "|brak||",
            playbackSourceKey(
                EpisodeSource(
                    service = " Brak ",
                    quality = null,
                    languages = emptyList(),
                    addedAt = null,
                    playerId = null
                )
            )
        )
    }

    @Test
    fun `pocket script exposes the player finder shared with the probe`() {
        assertTrue(pocketScript(true).contains("__pocketFindPlayer"))
        assertTrue(playbackProbeScript().contains("__ppProbe"))
        assertTrue(playbackProbeScript().contains("selectionClicked"))
        assertTrue(playbackProbeCall.contains("__ppProbe"))
    }

    @Test
    fun `probe parser accepts direct and evaluateJavascript quoted JSON`() {
        val json = """
            {"hasPlayer":true,"kind":"iframe","targetKey":"pp1","targetLoads":1,
             "selectionKey":"98765|cda|1080p|Polski,Japoński","selectionClicked":true,
             "videoPresent":false,"videoPlaying":false}
        """.trimIndent()

        val direct = parsePlaybackProbe(json)
        assertNotNull(direct)
        assertTrue(direct!!.hasPlayer)
        assertEquals("iframe", direct.kind)
        assertEquals(1, direct.targetLoads)
        assertTrue(direct.selectionClicked)

        val quoted = JSONObject.quote(json)
        val fromWebView = parsePlaybackProbe(quoted)
        assertNotNull(fromWebView)
        assertEquals(direct.selectionKey, fromWebView!!.selectionKey)
    }

    @Test
    fun `probe parser rejects errors and malformed payloads`() {
        assertNull(parsePlaybackProbe(null))
        assertNull(parsePlaybackProbe(""))
        assertNull(parsePlaybackProbe("null"))
        assertNull(parsePlaybackProbe("{\"hasPlayer\":false,\"error\":\"boom\"}"))
        assertNull(parsePlaybackProbe("not-json"))
    }

    @Test
    fun `click alone never makes the player ready`() {
        val clickedOnly = PlaybackProbeState(
            hasPlayer = false,
            selectionClicked = true,
            selectionKey = "key"
        )
        assertFalse(isPlaybackPlayerReady(clickedOnly, baseline = null))
    }

    @Test
    fun `iframe load permits early interaction but does not confirm playback`() {
        val probe = PlaybackProbeState(
            hasPlayer = true,
            kind = "iframe",
            targetKey = "pp1",
            targetLoads = 0,
            selectionClicked = true
        )
        assertFalse(isPlaybackPlayerReady(probe, baseline = null))

        val loaded = probe.copy(targetLoads = 1)
        assertTrue(isPlaybackPlayerReady(loaded, baseline = null))
        assertFalse(isVerifiedPlayback(loaded, baseline = null))
    }

    @Test
    fun `stable fresh iframe tolerates missed load but not a stale switch or errors`() {
        val frame = PlaybackProbeState(hasPlayer = true, kind = "iframe", targetKey = "pp1",
            iframeUrl = "https://player.invalid/video", selectionClicked = true)
        assertFalse(isPlaybackPlayerReady(frame, null, 2_499, freshDocument = true))
        assertTrue(isPlaybackPlayerReady(frame, null, 2_500, freshDocument = true))
        assertTrue(isPlaybackPlayerReady(frame, frame, 2_500, freshDocument = true))
        assertFalse(isPlaybackPlayerReady(frame, frame, 2_500))
        assertFalse(isPlaybackPlayerReady(frame.copy(videoError = 3), null, 3_000, true))
        assertFalse(isPlaybackPlayerReady(frame.copy(selectionAmbiguous = true), null, 3_000, true))
        assertFalse(isVerifiedPlayback(frame, null))
    }

    @Test
    fun `same iframe without a new load is not proof of a source switch`() {
        val baseline = PlaybackProbeState(
            hasPlayer = true,
            kind = "iframe",
            targetKey = "pp1",
            targetLoads = 3
        )
        val unchanged = baseline.copy(selectionClicked = true)
        assertFalse(isPlaybackPlayerReady(unchanged, baseline))
        val navigating = unchanged.copy(iframeUrl = "https://player.invalid/video", videoReadyState = 4)
        assertTrue(isChangedPlayer(navigating, baseline))
        assertFalse(isPlaybackPlayerReady(navigating, baseline))

        val reloaded = unchanged.copy(targetLoads = 4)
        assertTrue(isPlaybackPlayerReady(reloaded, baseline))
    }

    @Test
    fun `new iframe target or changed video source is evidence of readiness`() {
        val iframeBaseline = PlaybackProbeState(hasPlayer = true, kind = "iframe", targetKey = "pp1")
        val newFrame = iframeBaseline.copy(targetKey = "pp2", selectionClicked = true, targetLoads = 1)
        assertTrue(isPlaybackPlayerReady(newFrame, iframeBaseline))

        val videoBaseline = PlaybackProbeState(
            hasPlayer = true,
            kind = "video",
            videoPresent = true,
            videoReadyState = 4,
            videoKey = "a.mp4"
        )
        val newVideo = videoBaseline.copy(videoKey = "b.mp4", videoReadyState = 1, selectionClicked = true)
        assertTrue(isPlaybackPlayerReady(newVideo, videoBaseline))

        val playing = videoBaseline.copy(videoPlaying = true, selectionClicked = true)
        assertFalse(isVerifiedPlayback(playing, videoBaseline))
        val progressing = newVideo.copy(videoReadyState = 4, videoPlaying = true, videoPaused = false)
        assertTrue(isVerifiedPlayback(progressing, videoBaseline))
        assertFalse(isVerifiedPlayback(progressing, null))
        assertFalse(isVerifiedPlayback(progressing.copy(videoPaused = true), videoBaseline))
    }

    @Test
    fun `page url validation keeps the existing shinden-only contract`() {
        assertTrue(isPlaybackPageUrlAllowed("https://shinden.pl/episode/1234-slug/view/5678"))
        assertTrue(isPlaybackPageUrlAllowed("https://shinden.pl/epek/1234/view/5678/"))
        assertFalse(isPlaybackPageUrlAllowed("http://shinden.pl/episode/1234/view/5678"))
        assertFalse(isPlaybackPageUrlAllowed("https://shinden.pl/episode/1234/view/5678?x=1"))
        assertFalse(isPlaybackPageUrlAllowed("https://shinden.pl/episode/1234/view/5678#x"))
        assertFalse(isPlaybackPageUrlAllowed("https://user@shinden.pl/episode/1234/view/5678"))
        assertFalse(isPlaybackPageUrlAllowed("https://api.shinden.pl/episode/1234/view/5678"))
        assertFalse(isPlaybackPageUrlAllowed("https://shinden.pl/titles/1234"))
        assertFalse(isPlaybackPageUrlAllowed("https://evil.example/episode/1234/view/5678"))
    }

    @Test
    fun `default timeout budget finishes before the controller outer timeout`() {
        val timeouts = PlaybackWebTimeouts.Default
        val selectionMinimum = 14 * 750L + timeouts.probeIntervalMs
        assertTrue(timeouts.sourceSelectMs > selectionMinimum)
        assertTrue(timeouts.restartSourceSelectMs > selectionMinimum)
        assertTrue(timeouts.pageLoadMs + timeouts.sourceSelectMs + timeouts.playerReadyMs <= timeouts.overallMs)
        assertTrue(timeouts.sourceSelectMs + timeouts.restartPageLoadMs +
            timeouts.restartSourceSelectMs + timeouts.playerReadyMs <= timeouts.overallMs)
        assertTrue(timeouts.overallMs < 60_000L)
    }

    @Test
    fun `evaluateJavascript unwrapping tolerates plain and quoted values`() {
        assertEquals("{\"a\":1}", unwrapEvaluateJavascriptString("{\"a\":1}"))
        assertEquals("{\"a\":1}", unwrapEvaluateJavascriptString("\"{\\\"a\\\":1}\""))
        assertNull(unwrapEvaluateJavascriptString("null"))
        assertNull(unwrapEvaluateJavascriptString("  "))
    }
}

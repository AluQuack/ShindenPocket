package com.example.shindenpocket.ui

import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.example.shindenpocket.data.EpisodeSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class PlaybackComponentsInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun customFullscreenDetachesViewAndNotifiesWebExactlyOnce() {
        instrumentation.runOnMainSync {
            val surface = PlaybackCustomView()
            val parent = FrameLayout(instrumentation.targetContext)
            val view = View(instrumentation.targetContext)
            var hidden = 0
            surface.show(view, WebChromeClient.CustomViewCallback { hidden++ })
            parent.addView(view)
            assertTrue(surface.close())
            assertNull(surface.view)
            assertNull(view.parent)
            assertFalse(surface.close())
            surface.dispose()
            assertEquals(1, hidden)
        }
    }

    @Test
    fun realWebViewClicksExactIdButRejectsMissingIdAndAmbiguousMetadata() {
        val source = EpisodeSource("Cda", null, emptyList(), null, "23")
        val exact = runSelection(source)
        assertEquals("\"23\"", exact)
        assertEquals("\"none\"", runSelection(source.copy(playerId = "2")))
        assertEquals("\"none\"", runSelection(source.copy(playerId = null)))
        assertEquals("\"23\"", runSelection(source.copy(playerId = null, quality = "720")))
        assertEquals("\"none\"", runSelection(source.copy(playerId = "7", service = "Other")))
    }

    @Test
    fun reactWrapperAndLegacyIdsSelectOnlyThePlayAction() {
        val source = EpisodeSource("Cda", "720p", emptyList(), null, "23")
        val row = """
            <ol class="ep-pl-list"><li ATTR><div class="ep-pl-row">
              <a class="ep-pl-row__host" onclick="window.clickedId='host'">Cda</a>
              <span data-quality="720"></span>
              <button onclick="window.clickedId='play'">Play</button>
              REPORT
            </div></li></ol>
        """
        fun click(attr: String = "", report: String = "", script: String = "") =
            runSelection(source, row.replace("ATTR", attr).replace("REPORT", report) + script,
                "(window.clickedId || 'none') + ':' + window.__ppSelection.matchedBy")
        val report = """<a role="button" href="/report-player/23">Report</a>"""
        assertEquals("\"play:data-id\"", click("data-id='23'"))
        assertEquals("\"play:data-episode\"", click("""data-episode='{"online_id":23}'"""))
        assertEquals("\"play:report-player\"", click(report = report))
        val fiber = """
            <script>document.querySelector('li').__reactFiber${'$'}test = {key:null,return:{key:'23'}}</script>
        """
        val catalog = """<script type="application/json" id="episode-players-data">
            {"players":[{"online_id":23,"player":"Cda"}]}</script>"""
        assertEquals("\"play:react-key\"", click(script = fiber + catalog))
        assertEquals("\"none:\"", click(script = fiber + catalog.replace("23", "98")))
        assertEquals("\"none:\"", click("data-id='23'", script = catalog.replace("Cda", "Other")))
        assertEquals("\"play:metadata\"", click())
        assertEquals("\"none:\"", click("data-id='24'"))
        assertEquals("\"none:\"", click("data-online-id='24'", report))
        assertEquals("\"none\"", runSelection(source, row.replace("ATTR", "data-id='23'").replace("720", "480")))
        assertEquals("\"none\"", runSelection(source, row + row.replace("ATTR", "data-id='24' data-online-id='25'")))
        assertEquals("\"none\"", runSelection(source, row + row))
        assertEquals("\"none\"", runSelection(source, (row + row).replace("ATTR", "data-id='23'")))
        assertEquals("\"none\"", runSelection(source, row.replace("REPORT", "<button>Other</button>")))
    }

    private fun runSelection(
        source: EpisodeSource,
        html: String = HTML,
        resultScript: String = "window.clickedId || 'none'"
    ): String? {
        val done = CountDownLatch(1)
        lateinit var webView: WebView
        var result: String? = null
        instrumentation.runOnMainSync {
            webView = WebView(instrumentation.targetContext).apply {
                settings.javaScriptEnabled = true
                webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView, url: String?) {
                        view.evaluateJavascript(playbackSourceSelectionScript(source)) {
                            view.evaluateJavascript(resultScript) {
                                result = it
                                done.countDown()
                            }
                        }
                    }
                }
                loadDataWithBaseURL("https://fixture.invalid/", html, "text/html", "UTF-8", null)
            }
        }
        try {
            assertTrue("WebView did not finish loading the local fixture", done.await(10, TimeUnit.SECONDS))
            return result
        } finally {
            instrumentation.runOnMainSync { webView.destroy() }
        }
    }

    private companion object {
        const val HTML = """
            <ol class="ep-players">
              <li class="ep-pl-row" data-online-id="123"><a class="ep-pl-row__host" onclick="window.clickedId='123'">Cda</a></li>
              <li class="ep-pl-row" data-online-id="23"><a class="ep-pl-row__host" onclick="window.clickedId='23'">Cda</a><span data-quality="720p"></span></li>
              <li class="ep-pl-row" data-online-id="7" data-episode='{"online_id":8}'><a class="ep-pl-row__host" onclick="window.clickedId='7'">Other</a></li>
            </ol>
        """
    }
}

@RunWith(AndroidJUnit4::class)
class PlaybackWindowInstrumentedTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun videoTapsStayInWebViewAndManualMenuPreservesDocument() {
        val state = PlaybackState(
            title = "Test",
            episode = PlaybackEpisode(1, null, "1", "", false),
            sources = listOf(EpisodeSource("Cda", null, emptyList(), null, "23")),
            selectedIndex = 0
        )
        val phase = mutableStateOf<PlaybackPhase>(PlaybackPhase.LoadingPage(50))
        compose.setContent {
            EpisodePlayerDialog(state.copy(phase = phase.value), {}, {}, {}, {}, {}, {}, { _, _ -> })
        }
        compose.waitForIdle()
        val web = onView(isAssignableFrom(WebView::class.java)).inRoot(isDialog())
        val loaded = CountDownLatch(1)
        lateinit var player: WebView
        web.check { view, error ->
            if (error != null) throw error
            player = view as WebView
            player.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String?) {
                    view.postVisualStateCallback(1, object : WebView.VisualStateCallback() {
                        override fun onComplete(requestId: Long) { loaded.countDown() }
                    })
                }
            }
            player.loadData(
                """<meta name="viewport" content="width=device-width"><script>window.taps=0</script>
                    <button style="position:fixed;inset:0;background:magenta" onpointerdown="window.taps++">Page</button>
                    <div id="player-block"></div>""",
                "text/html", "UTF-8"
            )
        }
        fun evaluate(script: String): String? {
            val result = CountDownLatch(1)
            var value: String? = null
            compose.runOnIdle {
                player.evaluateJavascript(script) { value = it; result.countDown() }
            }
            assertTrue(result.await(5, TimeUnit.SECONDS))
            return value
        }
        fun assertTaps(expected: Int) = assertEquals(expected.toString(), evaluate("window.taps"))
        assertTrue(loaded.await(5, TimeUnit.SECONDS))
        val spinner = compose.onNodeWithContentDescription("Ładowanie odtwarzacza")
        spinner.assertIsDisplayed()
        phase.value = PlaybackPhase.SelectingSource
        spinner.assertIsDisplayed()
        phase.value = PlaybackPhase.LoadingPlayer
        spinner.assertIsDisplayed()
        if (Build.VERSION.SDK_INT >= 28) {
            assertEquals(Color.Black, spinner.captureToImage().toPixelMap()[0, 0])
        }
        web.perform(click())
        assertTaps(0)
        // Simulate a probe finding the new media before the debounced layout observer runs.
        evaluate(pocketScript(true))
        assertEquals("true", evaluate("""
            window.__ppCompactStop();
            document.getElementById('player-block').innerHTML = '<video onpointerdown="window.taps++"></video>';
            getComputedStyle(document.body).opacity === '0' && !window.__pocketTarget
        """.trimIndent()))
        phase.value = PlaybackPhase.Ready(null)
        compose.waitUntil(5_000) {
            compose.onAllNodesWithContentDescription("Ładowanie odtwarzacza").fetchSemanticsNodes().isEmpty()
        }
        assertEquals("true", evaluate("document.elementFromPoint(innerWidth/2,innerHeight/2) === document.querySelector('video.pp-player')"))
        web.perform(click())
        assertTaps(1)
        compose.onNodeWithText("Stan filmu: nieznany").assertDoesNotExist()
        compose.onNodeWithText("Źródło: Cda").assertDoesNotExist()
        compose.onNodeWithContentDescription("Opcje odtwarzacza").performClick()
        compose.onNodeWithText("Źródło: Cda").assertIsDisplayed()
        compose.onNodeWithText("Pokaż całą stronę").assertDoesNotExist()
        web.perform(click())
        assertTaps(2)
        compose.onNodeWithContentDescription("Pełny ekran").performClick()
        compose.onNodeWithText("Test").assertDoesNotExist()
        web.perform(click())
        compose.onNodeWithText("Źródło: Cda").assertDoesNotExist()
        compose.onNodeWithContentDescription("Opcje odtwarzacza").performClick()
        compose.onNodeWithText("Źródło: Cda").assertIsDisplayed().performClick()
        compose.onNodeWithText("Aktywne").assertIsDisplayed()
        compose.onNodeWithContentDescription("Zamknij menu odtwarzacza").performClick()
        compose.onNodeWithText("Test").assertDoesNotExist()
        web.check { view, _ -> assertTrue(view === player) }
        assertTaps(3)
        assertEquals("true", evaluate("""
            document.querySelector('video').remove();
            window.__pocketApply(true);
            getComputedStyle(document.body).opacity === '0' && !window.__pocketTarget
        """.trimIndent()))
    }

    @Test
    fun missingBaselineDoesNotBlockSelectionAndPreloadedCrossOriginFrameBecomesInteractive() {
        val url = mutableStateOf("")
        val source = mutableStateOf(EpisodeSource("Cda", null, emptyList(), null, "23"))
        val events = mutableListOf<PlaybackWebEvent>()
        val root = compose.activity.window.decorView
        val ready = CountDownLatch(1)
        val switched = CountDownLatch(1)
        compose.setContent {
            PlaybackWebView(
                source = source.value, episodePageUrl = url.value,
                modifier = Modifier.fillMaxSize(),
                requestId = if (url.value.isEmpty()) 1L else source.value.playerId!!.toLong(),
                onEvent = { id, event ->
                    if (id == 23L) {
                        events.add(event)
                        if (event is PlaybackWebEvent.Ready) ready.countDown()
                    }
                    if (id == 24L && event == PlaybackWebEvent.Ready(null)) switched.countDown()
                },
                onShowCustomView = { _, _ -> }, onHideCustomView = {}
            )
        }
        lateinit var player: WebView
        compose.runOnIdle {
            player = requireNotNull(findWebView(root))
            val client = player.webViewClient
            player.webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                    val html = if (request.isForMainFrame) """
                        <!doctype html><meta name="viewport" content="width=device-width, initial-scale=1">
                        <script>window.__ppProbeInit=true; window.__ppProbe=function(){return ''}</script>
                        <div id="player-block"><iframe src="https://player.invalid/fixture"></iframe></div>
                        <ol class="ep-players"><li data-online-id="23"><div class="ep-pl-row">
                          <button onclick="window.clicked=true">Play</button>
                        </div></li><li data-online-id="24"><button
                          onclick="document.querySelector('iframe').src='https://player.invalid/other'">Next</button>
                        </li></ol>
                    """ else "<video></video>"
                    return WebResourceResponse("text/html", "UTF-8", html.byteInputStream())
                }
                override fun onPageFinished(view: WebView, url: String?) = client.onPageFinished(view, url)
            }
            url.value = "https://shinden.pl/episode/1234-slug/view/5678"
        }
        compose.waitForIdle()
        assertTrue("No interactive frame", ready.await(10, TimeUnit.SECONDS))
        val done = CountDownLatch(1)
        var result: String? = null
        compose.runOnIdle {
            assertTrue(events.contains(PlaybackWebEvent.LoadingPlayer))
            assertEquals(PlaybackWebEvent.Ready(null), events.last())
            player.evaluateJavascript("""
                (function () {
                  var frame = window.__pocketTarget;
                  if (window.clicked && frame && frame.clientHeight > 0 &&
                      document.elementFromPoint(innerWidth / 2, innerHeight / 2) === frame) return $playbackProbeCall;
                  return [innerWidth, innerHeight, frame && frame.clientWidth, frame && frame.clientHeight];
                })()
            """.trimIndent()) {
                result = it
                done.countDown()
            }
        }
        assertTrue(done.await(3, TimeUnit.SECONDS))
        val probe = requireNotNull(parsePlaybackProbe(result)) { "Player not visible at center; viewport/frame: $result" }
        assertEquals("iframe", probe.kind)
        assertEquals(0, probe.targetLoads)
        assertFalse(probe.videoPresent)
        assertTrue(probe.selectionClicked)
        assertEquals(2, probe.rowCount)
        compose.runOnIdle {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.MUTE_AUDIO)) {
                assertFalse(WebViewCompat.isAudioMuted(player))
            }
            source.value = source.value.copy(playerId = "24")
        }
        compose.waitForIdle()
        assertTrue("Source switch did not finish", switched.await(10, TimeUnit.SECONDS))
        compose.runOnIdle {
            assertTrue(player === findWebView(root))
            if (WebViewFeature.isFeatureSupported(WebViewFeature.MUTE_AUDIO)) {
                assertFalse(WebViewCompat.isAudioMuted(player))
            }
        }
    }

    @Test
    fun keepsScreenOnOnlyWhilePlayerIsVisibleAndResumed() {
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry(this)
        }
        val visible = mutableStateOf(true)
        val flag = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        val window = compose.activity.window
        val originalOrientation = compose.activity.requestedOrientation
        compose.runOnUiThread {
            owner.lifecycle.currentState = Lifecycle.State.RESUMED
        }
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                if (visible.value) PlaybackWindowEffects(window, PlaybackOrientation.Auto, true)
            }
        }
        compose.runOnIdle {
            assertTrue(window.attributes.flags and flag != 0)
            owner.lifecycle.currentState = Lifecycle.State.STARTED
            assertFalse(window.attributes.flags and flag != 0)
            owner.lifecycle.currentState = Lifecycle.State.RESUMED
            assertTrue(window.attributes.flags and flag != 0)
            visible.value = false
        }
        compose.runOnIdle {
            assertFalse(window.attributes.flags and flag != 0)
            assertEquals(originalOrientation, compose.activity.requestedOrientation)
            owner.lifecycle.currentState = Lifecycle.State.DESTROYED
        }
    }

    @Test
    fun sourceUpdateReusesWebViewAndClosingDetachesIt() {
        val source = mutableStateOf(EpisodeSource("Cda", null, emptyList(), null, "23"))
        val visible = mutableStateOf(true)
        val root = compose.activity.window.decorView
        compose.setContent {
            if (visible.value) {
                PlaybackWebView(
                    source = source.value, episodePageUrl = "",
                    requestId = source.value.playerId!!.toLong(),
                    onEvent = { _, _ -> }, onShowCustomView = { _, _ -> },
                    onHideCustomView = {}
                )
            }
        }
        lateinit var player: WebView
        compose.runOnIdle {
            player = requireNotNull(findWebView(root))
            source.value = source.value.copy(service = "Sibnet", playerId = "43")
        }
        compose.runOnIdle {
            assertTrue(findWebView(root) === player)
            visible.value = false
        }
        compose.runOnIdle {
            assertNull(findWebView(root))
            assertNull(player.parent)
        }
    }

    private fun findWebView(view: View): WebView? {
        if (view is WebView) return view
        if (view !is ViewGroup) return null
        for (index in 0 until view.childCount) {
            findWebView(view.getChildAt(index))?.let { return it }
        }
        return null
    }
}

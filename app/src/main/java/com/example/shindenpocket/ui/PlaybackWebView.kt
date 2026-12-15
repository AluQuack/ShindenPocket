package com.example.shindenpocket.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.example.shindenpocket.data.EpisodeSource
import com.example.shindenpocket.data.ShindenAuth
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayInputStream
import java.net.URI
import java.util.Locale

/** Zdarzenia odtwarzacza przekazywane do kontrolera razem z identyfikatorem żądania. */
internal sealed interface PlaybackWebEvent {
    data class LoadingPage(val progress: Int? = null) : PlaybackWebEvent
    data object SelectingSource : PlaybackWebEvent
    data object LoadingPlayer : PlaybackWebEvent
    data class Ready(val playing: Boolean? = null) : PlaybackWebEvent
    data class Unconfirmed(val message: String) : PlaybackWebEvent
    data class Failure(
        val message: String,
        // false = strona/ sieć/ renderer; to nie jest dowód, że konkretny hosting zawiódł.
        val allowFallback: Boolean = true
    ) : PlaybackWebEvent
}

/** Only retry if the remaining budget covers another page, selection and embed. */
internal data class PlaybackWebTimeouts(
    val overallMs: Long = 55_000L,
    val pageLoadMs: Long = 24_000L,
    // JS retries 14 times at 750 ms; leave room for the next probe on both attempts.
    val sourceSelectMs: Long = 12_000L,
    val playerReadyMs: Long = 14_000L,
    val restartPageLoadMs: Long = 12_000L,
    val restartSourceSelectMs: Long = sourceSelectMs,
    val probeIntervalMs: Long = 400L,
    val probeWindowMs: Long = 15_000L
) {
    companion object {
        val Default = PlaybackWebTimeouts()
    }
}

/** Stan odczytany z sondy JS. Nie zawiera adresów mediów w zdarzeniach/logach. */
internal data class PlaybackProbeState(
    val hasPlayer: Boolean = false,
    val kind: String = "",
    val targetKey: String = "",
    val targetLoads: Int = 0,
    val selectionKey: String = "",
    val selectionClicked: Boolean = false,
    val selectionAmbiguous: Boolean = false,
    val rowCount: Int = 0,
    val matchedBy: String = "",
    val videoPresent: Boolean = false,
    val videoReadyState: Int = 0,
    val videoPaused: Boolean = true,
    val videoEnded: Boolean = false,
    val videoError: Int = 0,
    val videoKey: String = "",
    val videoPlaying: Boolean = false,
    val iframeUrl: String = ""
)

/**
 * Odtwarzacz WebView nowej generacji:
 * - zachowuje dotychczasową politykę bezpieczeństwa, adblock i zgodność z CDA/Sibnet,
 * - nie używa mostu JS (`addJavascriptInterface`),
 * - przy zmianie źródła w tym samym odcinku używa tego samego WebView i wybiera źródło przez JS,
 * - jedno pełne przeładowanie strony jest fallbackiem, nigdy pierwszym krokiem,
 * - ignoruje spóźnione callbacki po zmianie źródła/żądania.
 *
 * `episodePageUrl` jest osobnym parametrem, ponieważ `EpisodeSource` opisuje tylko hosting.
 */
@Composable
internal fun PlaybackWebView(
    source: EpisodeSource,
    episodePageUrl: String,
    requestId: Long,
    modifier: Modifier = Modifier,
    onEvent: (Long, PlaybackWebEvent) -> Unit,
    onShowCustomView: (View, WebChromeClient.CustomViewCallback) -> Unit,
    onHideCustomView: () -> Unit,
    compact: Boolean = true,
    timeouts: PlaybackWebTimeouts = PlaybackWebTimeouts.Default,
    onVisualReady: (() -> Unit)? = null
) {
    val latestOnEvent = rememberUpdatedState(onEvent)
    val latestOnShowCustomView = rememberUpdatedState(onShowCustomView)
    val latestOnHideCustomView = rememberUpdatedState(onHideCustomView)
    val lifecycleOwner = LocalLifecycleOwner.current
    val holder = remember { PlaybackSessionHolder() }
    val sessions = remember { mutableMapOf<WebView, PlaybackWebSession>() }
    var rendererDead by remember { mutableStateOf(false) }

    // Po awarii procesu renderowania nie ma automatycznego odtwarzania: nowy WebView
    // powstaje dopiero przy jawnym Retry lub zmianie odcinka/źródła (nowy requestId).
    LaunchedEffect(requestId, episodePageUrl) {
        if (rendererDead) rendererDead = false
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> holder.session?.pause()
                Lifecycle.Event.ON_RESUME -> holder.session?.resume()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val callbacksFactory = {
        PlaybackSessionCallbacks(
            onEvent = { id, event -> latestOnEvent.value(id, event) },
            onShowCustomView = { view, callback ->
                latestOnShowCustomView.value(view, callback)
            },
            onHideCustomView = { latestOnHideCustomView.value() },
            onRendererGone = { rendererDead = true }
        )
    }

    if (rendererDead) {
        Box(modifier)
    } else {
        AndroidView(
            modifier = modifier,
            factory = { context ->
                val session = PlaybackWebSession(
                    context = context,
                    compact = compact,
                    timeouts = timeouts,
                    callbacks = callbacksFactory()
                )
                val webView = session.view
                sessions[webView] = session
                holder.session = session
                if (!lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                    session.pause()
                }
                webView
            },
            update = { view ->
                val session = sessions[view] ?: return@AndroidView
                holder.session = session
                session.callbacks = callbacksFactory()
                session.update(source, episodePageUrl, requestId, compact, timeouts)
            },
            onRelease = { view ->
                // Sprzątamy sesję przypisaną do tego widoku, nawet jeśli holder
                // wskazuje już inny WebView.
                val session = sessions.remove(view)
                session?.dispose()
                if (holder.session === session) {
                    holder.session = null
                }
            }
        )
        if (onVisualReady != null) {
            DisposableEffect(requestId, episodePageUrl, compact) {
                var active = true
                val view = requireNotNull(holder.session).view
                // The probe can see a new iframe before the debounced compact layout reaches the screen.
                view.evaluateJavascript(pocketScript(compact)) { applied ->
                    if (!active || applied != "true") return@evaluateJavascript
                    view.postVisualStateCallback(requestId, object : WebView.VisualStateCallback() {
                        override fun onComplete(requestId: Long) {
                            if (active) onVisualReady()
                        }
                    })
                }
                onDispose { active = false }
            }
        }
    }
}

private class PlaybackSessionHolder {
    var session: PlaybackWebSession? = null
}

private class PlaybackSessionCallbacks(
    var onEvent: (Long, PlaybackWebEvent) -> Unit,
    var onShowCustomView: (View, WebChromeClient.CustomViewCallback) -> Unit,
    var onHideCustomView: () -> Unit,
    var onRendererGone: () -> Unit
)

@SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
private class PlaybackWebSession(
    context: Context,
    compact: Boolean,
    timeouts: PlaybackWebTimeouts,
    var callbacks: PlaybackSessionCallbacks
) {
    private val appContext = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private val documentStartInstalled: Boolean

    val view: WebView = WebView(context)

    private var compact = compact
    private var timeouts = timeouts
    private var closed = false
    private var foreground = true
    private var pageUrl = ""
    private var pageReady = false
    private var failed = false
    private var pageGeneration = 0
    private var currentRequestId = Long.MIN_VALUE
    private var currentSource: EpisodeSource? = null
    private var currentSourceKey = ""
    private var sourceEpoch = 0
    private var expectedSelectionKey = ""
    private var selectionApplied = false
    private var sourceBaseline: PlaybackProbeState? = null
    private var freshDocument = false
    private var frameSince = 0L
    private val subframeFailures = LinkedHashMap<String, String>()
    private var requestStartedAt = 0L
    private var restartAttempted = false
    private var readyEmitted = false
    private var readyTargetKey = ""
    private var loadingPlayerEmitted = false
    private var lastPlaying: Boolean? = null
    private var readyAt = 0L
    private var lastProgress = -1
    private var lastProbe: PlaybackProbeState? = null
    private var customViewShown = false

    private var pageTimeout: Runnable? = null
    private var sourceTimeout: Runnable? = null
    private var probe: Runnable? = null
    private var probeRunning = false

    init {
        view.setBackgroundColor(AndroidColor.BLACK)
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            allowFileAccessFromFileURLs = false
            allowUniversalAccessFromFileURLs = false
            safeBrowsingEnabled = true
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            mediaPlaybackRequiresUserGesture = true
            useWideViewPort = true
            loadWithOverviewMode = true
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(view, false)
        documentStartInstalled = installPlaybackDocumentStartScript(view)
        view.webViewClient = Client()
        view.webChromeClient = Chrome()
    }

    fun update(
        source: EpisodeSource,
        episodePageUrl: String,
        requestId: Long,
        compact: Boolean,
        timeouts: PlaybackWebTimeouts
    ) {
        if (closed) return
        this.timeouts = timeouts

        val key = playbackSourceKey(source)
        val newRequest = requestId != currentRequestId
        if (newRequest) {
            currentRequestId = requestId
            requestStartedAt = now()
            restartAttempted = false
            failed = false
        }

        if (compact != this.compact) {
            this.compact = compact
            if (pageReady) {
                view.evaluateJavascript(pocketScript(compact), null)
            }
        }

        val samePage = pageUrl.isNotEmpty() && episodePageUrl == pageUrl
        val sourceChanged = key != currentSourceKey
        currentSource = source
        if (!samePage) {
            currentSourceKey = key
            loadPage(episodePageUrl, restart = false)
            return
        }
        if (newRequest && (!sourceChanged || !pageReady)) {
            // Kontroler ponawia to samo źródło: potrzebne jest świeże przeładowanie strony.
            currentSourceKey = key
            loadPage(episodePageUrl, restart = false)
            return
        }
        if (sourceChanged) {
            currentSourceKey = key
            if (pageReady) {
                startSourceSelection(source, freshPage = false)
            }
        }
    }

    fun pause() {
        if (closed) return
        foreground = false
        // Bez globalnego pauseTimers(): zatrzymujemy sondę, media bieżącej strony
        // i wyciszamy dźwięk tego widoku (MUTE_AUDIO), jeśli WebView to wspiera.
        stopProbe()
        view.onPause()
        mutePlaybackAudio(true)
        view.evaluateJavascript(playbackPauseMediaScript, null)
    }

    fun resume() {
        if (closed) return
        foreground = true
        view.onResume()
        mutePlaybackAudio(false)
        if (pageReady && !failed && selectionApplied && lastPlaying != true) {
            startProbe(sourceEpoch)
        }
    }

    fun dispose() {
        if (closed) return
        closed = true
        handler.removeCallbacksAndMessages(null)
        stopProbe()
        if (customViewShown) {
            customViewShown = false
            callbacks.onHideCustomView()
        }
        try {
            view.evaluateJavascript(playbackPauseMediaScript, null)
            view.evaluateJavascript(playbackProbeStopScript, null)
            view.stopLoading()
            view.onPause()
            mutePlaybackAudio(true)
            view.webChromeClient = null
        } catch (_: Exception) {
            // Widok mógł już zostać zniszczony przez zakończenie procesu renderowania.
        }
        (view.parent as? ViewGroup)?.removeView(view)
        try {
            view.removeAllViews()
            view.destroy()
        } catch (_: Exception) {
            // Sprzątanie jest najlepszą próbą.
        }
    }

    /** Wyciszenie całego widoku; brak wsparcia oznacza, że cross-origin audio zostaje. */
    private fun mutePlaybackAudio(muted: Boolean) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.MUTE_AUDIO)) return
        try {
            WebViewCompat.setAudioMuted(view, muted)
        } catch (_: Exception) {
            // Wyciszanie jest najlepszą próbą.
        }
    }

    private fun loadPage(url: String, restart: Boolean) {
        if (closed) return
        if (!isPlaybackPageUrlAllowed(url)) {
            pageUrl = ""
            pageReady = false
            fail("Nieprawidłowy adres odcinka Shinden.", allowFallback = false)
            return
        }
        pageUrl = url
        pageReady = false
        failed = false
        mutePlaybackAudio(!foreground)
        if (!restart) {
            restartAttempted = false
            requestStartedAt = now()
        }
        pageGeneration++
        sourceEpoch++
        stopProbe()
        cancelPageTimeout()
        cancelSourceTimeout()
        resetSourceState()
        lastProgress = -1
        emit(PlaybackWebEvent.LoadingPage(0))
        try {
            ShindenAuth.preparePlayerCookies(appContext)
        } catch (_: Exception) {
            // Publiczna strona odcinka może działać bez ciastek sesji.
        }
        view.loadUrl(url)
        schedulePageTimeout(
            generation = pageGeneration,
            duration = if (restart) timeouts.restartPageLoadMs else timeouts.pageLoadMs
        )
    }

    private fun restartForSource() {
        if (closed || pageUrl.isEmpty()) return
        pageReady = false
        failed = false
        pageGeneration++
        sourceEpoch++
        stopProbe()
        cancelPageTimeout()
        cancelSourceTimeout()
        resetSourceState()
        lastProgress = -1
        emit(PlaybackWebEvent.LoadingPage(0))
        view.loadUrl(pageUrl)
        schedulePageTimeout(pageGeneration, timeouts.restartPageLoadMs)
    }

    private fun resetSourceState() {
        selectionApplied = false
        sourceBaseline = null
        subframeFailures.clear()
        expectedSelectionKey = ""
        readyEmitted = false
        readyTargetKey = ""
        loadingPlayerEmitted = false
        lastPlaying = null
        lastProbe = null
    }

    private fun startSourceSelection(source: EpisodeSource, freshPage: Boolean) {
        if (closed || failed || !pageReady) return
        val key = playbackSourceKey(source)
        if (!freshPage && key == expectedSelectionKey && readyEmitted) return

        currentSource = source
        currentSourceKey = key
        stopProbe()
        resetSourceState()
        expectedSelectionKey = key
        freshDocument = freshPage
        sourceEpoch++
        val epoch = sourceEpoch
        cancelSourceTimeout()
        emit(PlaybackWebEvent.SelectingSource)
        // Stop delayed clicks from the previous source before taking the pre-click snapshot.
        view.evaluateJavascript(playbackCancelSelectionScript, null)
        scheduleSourceTimeout(epoch)

        // Queue the snapshot first, but never gate selection on its result.
        view.evaluateJavascript(playbackProbeCall) { result ->
            if (closed || failed || epoch != sourceEpoch || !pageReady) return@evaluateJavascript
            sourceBaseline = parsePlaybackProbe(result)
            debug("baseline=${sourceBaseline != null} fresh=$freshPage")
            if (sourceBaseline == null) view.evaluateJavascript(playbackProbeScript(reinstall = true), null)
        }
        selectionApplied = true
        mutePlaybackAudio(!foreground)
        view.evaluateJavascript(playbackPauseMediaScript, null)
        view.evaluateJavascript(playbackSourceSelectionScript(source), null)
        startProbe(epoch)
    }

    private fun schedulePageTimeout(generation: Int, duration: Long) {
        val runnable = Runnable {
            if (closed || generation != pageGeneration || pageReady) return@Runnable
            debug("timeout=page")
            unconfirmed("Nie udało się załadować strony odcinka w wyznaczonym czasie.")
        }
        pageTimeout = runnable
        handler.postDelayed(runnable, duration)
    }

    private fun cancelPageTimeout() {
        pageTimeout?.let(handler::removeCallbacks)
        pageTimeout = null
    }

    private fun scheduleSourceTimeout(epoch: Int) {
        cancelSourceTimeout()
        val duration = when {
            loadingPlayerEmitted -> timeouts.playerReadyMs
            restartAttempted -> timeouts.restartSourceSelectMs
            else -> timeouts.sourceSelectMs
        }
        val runnable = Runnable {
            if (closed || epoch != sourceEpoch || failed || readyEmitted) return@Runnable
            val elapsed = now() - requestStartedAt
            val restartCost = timeouts.restartPageLoadMs + timeouts.restartSourceSelectMs + timeouts.playerReadyMs
            val reason = when {
                lastProbe == null -> "probe"
                loadingPlayerEmitted -> "embed"
                else -> "selection"
            }
            val restart = foreground && lastProbe?.hasPlayer == false && !restartAttempted &&
                elapsed + restartCost <= timeouts.overallMs
            debug("timeout=$reason reload=$restart")
            if (restart) {
                restartAttempted = true
                restartForSource()
            } else {
                unconfirmed("Nie potwierdzono załadowania źródła. Możesz odświeżyć odtwarzacz.")
            }
        }
        sourceTimeout = runnable
        handler.postDelayed(runnable, duration)
    }

    private fun cancelSourceTimeout() {
        sourceTimeout?.let(handler::removeCallbacks)
        sourceTimeout = null
    }

    private fun handlePageStarted(url: String?) {
        if (closed || failed || url == null) return
        val uri = Uri.parse(url)
        if (!isTrustedPlaybackOrigin(uri)) return
        val expected = Uri.parse(pageUrl)
        if (pageUrl.isNotEmpty() && !samePlaybackEpisode(uri, expected)) {
            view.stopLoading()
            fail("Strona odcinka została przekierowana poza odtwarzacz.", allowFallback = false)
            return
        }
        if (pageReady) {
            pageReady = false
            sourceEpoch++
            stopProbe()
            cancelSourceTimeout()
            resetSourceState()
        }
        if (!documentStartInstalled) {
            view.evaluateJavascript(antiAdblockScript, null)
        }
        emit(PlaybackWebEvent.LoadingPage(null))
    }

    private fun handlePageFinished(url: String) {
        if (closed || failed || pageReady) return
        val uri = Uri.parse(url)
        if (!isTrustedPlaybackOrigin(uri)) return
        if (!samePlaybackEpisode(uri, Uri.parse(pageUrl))) return
        pageReady = true
        cancelPageTimeout()
        if (!documentStartInstalled) {
            view.evaluateJavascript(antiAdblockScript, null)
        }
        view.evaluateJavascript(pocketScript(compact), null)
        view.evaluateJavascript(playbackProbeScript(), null)
        val source = currentSource ?: return
        startSourceSelection(source, freshPage = true)
    }

    private fun handleProbe(epoch: Int, probe: PlaybackProbeState) {
        if (closed || failed || epoch != sourceEpoch || !pageReady) return
        val previous = lastProbe
        lastProbe = probe
        if (previous == null || previous.rowCount != probe.rowCount ||
            previous.selectionClicked != probe.selectionClicked || previous.selectionAmbiguous != probe.selectionAmbiguous ||
            previous.targetKey != probe.targetKey || previous.targetLoads != probe.targetLoads
        ) {
            debug("rows=${probe.rowCount} matchedBy=${probe.matchedBy} selectionClicked=${probe.selectionClicked} " +
                "selectionAmbiguous=${probe.selectionAmbiguous} hasPlayer=${probe.hasPlayer} " +
                "kind=${probe.kind} targetLoads=${probe.targetLoads}")
        }
        if (!selectionApplied || probe.selectionKey != expectedSelectionKey) return

        if (probe.selectionAmbiguous) {
            unconfirmed("Nie udało się jednoznacznie wybrać źródła na stronie odcinka.")
            return
        }
        if (!probe.selectionClicked) return
        if (!loadingPlayerEmitted) {
            loadingPlayerEmitted = true
            scheduleSourceTimeout(epoch)
            emit(PlaybackWebEvent.LoadingPlayer)
        }
        val attributable = (freshDocument || sourceBaseline != null) && isChangedPlayer(probe, sourceBaseline)
        if (probe.iframeUrl.isNotEmpty() && attributable) {
            subframeFailures[probe.iframeUrl.substringBefore('#')]?.let {
                fail(it, allowFallback = true)
                return
            }
        }

        // MEDIA_ERR_ABORTED is cancellation, not evidence against the host.
        if (probe.videoPresent && probe.videoError in 2..4 && attributable) {
            fail("Nie udało się odtworzyć wybranego źródła.", true)
            return
        }

        if (previous?.targetKey != probe.targetKey || previous.iframeUrl != probe.iframeUrl ||
            !previous.selectionClicked
        ) frameSince = now()
        if (!readyEmitted && isPlaybackPlayerReady(probe, sourceBaseline, now() - frameSince, freshDocument)) {
            readyEmitted = true
            readyAt = now()
            readyTargetKey = probe.targetKey
            cancelSourceTimeout()
            if (foreground) mutePlaybackAudio(false)
            val playing = isVerifiedPlayback(probe, sourceBaseline)
            lastPlaying = if (playing) true else null
            emit(PlaybackWebEvent.Ready(lastPlaying))
        } else if (readyEmitted && lastPlaying != true && isVerifiedPlayback(probe, sourceBaseline) &&
            readyTargetKey.isNotEmpty() && probe.targetKey == readyTargetKey
        ) {
            lastPlaying = true
            emit(PlaybackWebEvent.Ready(true))
        }
    }

    private fun startProbe(epoch: Int) {
        if (closed || !foreground) return
        stopProbe()
        probeRunning = true
        val runnable = object : Runnable {
            override fun run() {
                if (closed || !probeRunning || epoch != sourceEpoch || !pageReady || failed) {
                    probeRunning = false
                    return
                }
                if (readyEmitted && now() - readyAt > timeouts.probeWindowMs) {
                    stopProbe()
                    return
                }
                view.evaluateJavascript(playbackProbeCall) { result ->
                    if (closed || !probeRunning || probe !== this || epoch != sourceEpoch) return@evaluateJavascript
                    val state = parsePlaybackProbe(result)
                    if (state == null) {
                        lastProbe = null
                        view.evaluateJavascript(playbackProbeScript(reinstall = true), null)
                    } else handleProbe(epoch, state)
                    if (probe === this) handler.postDelayed(this, timeouts.probeIntervalMs)
                }
            }
        }
        probe = runnable
        handler.post(runnable)
    }

    private fun stopProbe() {
        probeRunning = false
        probe?.let(handler::removeCallbacks)
        probe = null
    }

    private fun unconfirmed(message: String) {
        failed = true
        sourceEpoch++
        cancelPageTimeout()
        cancelSourceTimeout()
        stopProbe()
        selectionApplied = false
        view.evaluateJavascript(playbackCancelSelectionScript, null)
        mutePlaybackAudio(!foreground)
        emit(PlaybackWebEvent.Unconfirmed(message))
    }

    private fun fail(message: String, allowFallback: Boolean) {
        if (closed || failed) return
        failed = true
        cancelPageTimeout()
        cancelSourceTimeout()
        stopProbe()
        emit(PlaybackWebEvent.Failure(message, allowFallback))
    }

    private fun debug(message: String) {
        if (appContext.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            Log.d("PP_DEBUG", "request=$currentRequestId epoch=$sourceEpoch $message")
        }
    }

    private fun emit(event: PlaybackWebEvent) {
        if (closed) return
        if (event !is PlaybackWebEvent.LoadingPage || event.progress == 0) debug("state=$event")
        callbacks.onEvent(currentRequestId, event)
    }

    private fun now(): Long = SystemClock.elapsedRealtime()

    private fun recordSubframeFailure(uri: Uri, message: String) {
        if (!selectionApplied || failed || !uri.scheme.equals("https", ignoreCase = true) ||
            isAdHost(uri.host.orEmpty())
        ) return
        val url = uri.toString().substringBefore('#')
        subframeFailures[url] = message
        if (subframeFailures.size > 16) subframeFailures.remove(subframeFailures.keys.first())
        lastProbe?.let { handleProbe(sourceEpoch, it) }
    }

    private fun isCurrentPage(uri: Uri): Boolean =
        isTrustedPlaybackOrigin(uri) && samePlaybackEpisode(uri, Uri.parse(pageUrl))

    @SuppressLint("MissingOnRenderProcessGone") // Lint does not resolve the override in this Kotlin inner class.
    private inner class Client : WebViewClient() {
        override fun shouldInterceptRequest(
            view: WebView,
            request: WebResourceRequest
        ): WebResourceResponse? {
            if (request.isForMainFrame && !isTrustedPlaybackOrigin(request.url)) {
                return deniedPlaybackResponse()
            }
            if (request.url.scheme.equals("http", ignoreCase = true)) {
                return deniedPlaybackResponse()
            }
            shouldInterceptAdRequest(request)?.let { return it }
            return super.shouldInterceptRequest(view, request)
        }

        override fun shouldOverrideUrlLoading(
            view: WebView,
            request: WebResourceRequest
        ): Boolean {
            val scheme = request.url?.scheme?.lowercase(Locale.ROOT).orEmpty()
            val host = request.url?.host?.lowercase(Locale.ROOT).orEmpty()
            if (!request.isForMainFrame) {
                if (scheme == "about" || scheme == "blob" || scheme == "data") return false
                if (scheme != "https" && scheme != "http") return true
                return isAdHost(host)
            }
            return !isTrustedPlaybackOrigin(request.url)
        }

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            super.onPageStarted(view, url, favicon)
            if (closed) return
            handlePageStarted(url)
        }

        override fun onPageFinished(view: WebView, url: String) {
            super.onPageFinished(view, url)
            if (closed) return
            handlePageFinished(url)
        }

        override fun onReceivedHttpError(
            view: WebView,
            request: WebResourceRequest,
            errorResponse: WebResourceResponse
        ) {
            if (closed || errorResponse.statusCode < 400) return
            if (request.isForMainFrame && isCurrentPage(request.url)) {
                fail("Strona odcinka zwróciła HTTP ${errorResponse.statusCode}.", false)
            } else if (!request.isForMainFrame) {
                recordSubframeFailure(request.url, "Hosting zwrócił HTTP ${errorResponse.statusCode}.")
            }
        }

        override fun onReceivedError(
            view: WebView,
            request: WebResourceRequest,
            error: WebResourceError
        ) {
            if (closed) return
            if (request.isForMainFrame && isCurrentPage(request.url)) {
                fail("Nie udało się załadować strony odcinka.", false)
            } else if (!request.isForMainFrame) {
                recordSubframeFailure(request.url, "Nie udało się połączyć z hostingiem.")
            }
        }

        override fun onReceivedSslError(
            view: WebView,
            handler: SslErrorHandler,
            error: SslError
        ) {
            handler.cancel()
            val uri = Uri.parse(error.url ?: return)
            if (isCurrentPage(uri)) fail("Nie udało się ustanowić bezpiecznego połączenia.", false)
            else recordSubframeFailure(uri, "Nie udało się ustanowić bezpiecznego połączenia z hostingiem.")
        }

        override fun onRenderProcessGone(
            view: WebView,
            detail: RenderProcessGoneDetail
        ): Boolean {
            if (closed) return true
            fail("Proces renderowania odtwarzacza został zakończony.", false)
            closed = true
            handler.removeCallbacksAndMessages(null)
            stopProbe()
            if (customViewShown) {
                customViewShown = false
                callbacks.onHideCustomView()
            }
            (view.parent as? ViewGroup)?.removeView(view)
            try {
                view.destroy()
            } catch (_: Exception) {
            }
            callbacks.onRendererGone()
            return true
        }
    }

    private inner class Chrome : WebChromeClient() {
        override fun onCreateWindow(
            view: WebView?,
            isDialog: Boolean,
            isUserGesture: Boolean,
            resultMsg: Message?
        ): Boolean = false

        override fun onProgressChanged(view: WebView?, newProgress: Int) {
            if (closed || failed || pageReady || readyEmitted) return
            val progress = newProgress.coerceIn(0, 100)
            if (progress == lastProgress) return
            if (progress == 0 || progress == 100 || lastProgress < 0 ||
                progress - lastProgress >= 5
            ) {
                lastProgress = progress
                emit(PlaybackWebEvent.LoadingPage(progress))
            }
        }

        override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
            if (view == null) {
                callback?.onCustomViewHidden()
                return
            }
            if (callback == null) return
            customViewShown = true
            callbacks.onShowCustomView(view, callback)
        }

        override fun onHideCustomView() {
            customViewShown = false
            callbacks.onHideCustomView()
        }
    }
}

/** Walidacja adresu strony odcinka; używana przed pierwszym `loadUrl`. */
internal fun isPlaybackPageUrlAllowed(value: String): Boolean {
    val uri = try {
        URI(value)
    } catch (_: Exception) {
        return false
    }
    val path = uri.path ?: return false
    return uri.scheme.equals("https", ignoreCase = true) &&
        uri.host.equals("shinden.pl", ignoreCase = true) &&
        (uri.port == -1 || uri.port == 443) &&
        uri.userInfo == null &&
        uri.query == null &&
        uri.fragment == null &&
        playbackEpisodePathRegex.matches(path)
}

/** A stable embed can be interactive even if its load preceded probe installation. */
internal fun isPlaybackPlayerReady(
    probe: PlaybackProbeState,
    baseline: PlaybackProbeState?,
    stableMs: Long = 0L,
    freshDocument: Boolean = false
): Boolean {
    if (!probe.hasPlayer || !probe.selectionClicked || probe.selectionAmbiguous || probe.videoError != 0) return false
    val changed = isChangedPlayer(probe, baseline)
    if (probe.kind == "iframe" && stableMs >= IFRAME_READY_GRACE_MS &&
        probe.targetKey.isNotEmpty() && probe.iframeUrl.startsWith("https://", ignoreCase = true) &&
        (freshDocument || changed)
    ) return true
    if (!changed) return false
    return when (probe.kind) {
        "video" -> probe.videoPresent && probe.videoReadyState >= 1
        "iframe" -> if (probe.targetKey == baseline?.targetKey) {
            probe.targetLoads > (baseline?.targetLoads ?: 0) ||
                (probe.videoReadyState >= 1 && probe.videoKey.isNotEmpty() && probe.videoKey != baseline?.videoKey)
        } else probe.targetLoads > 0 || probe.videoReadyState >= 1
        else -> false
    }
}

/** Czy odtwarzacz/medium faktycznie różni się od stanu sprzed kliknięcia. */
internal fun isChangedPlayer(probe: PlaybackProbeState, baseline: PlaybackProbeState?): Boolean {
    if (baseline == null) return probe.hasPlayer || probe.videoPresent
    if (probe.targetKey.isNotEmpty() && probe.targetKey != baseline.targetKey) return true
    if (probe.targetLoads > baseline.targetLoads) return true
    if (probe.iframeUrl.isNotEmpty() && probe.iframeUrl != baseline.iframeUrl) return true
    return probe.videoKey.isNotEmpty() && probe.videoKey != baseline.videoKey
}

/** Only progress from the selected, changed player confirms playback. */
internal fun isVerifiedPlayback(probe: PlaybackProbeState, baseline: PlaybackProbeState?): Boolean {
    return baseline != null && probe.videoPresent && probe.videoPlaying && !probe.videoPaused &&
        !probe.videoEnded && probe.videoReadyState >= 2 && isPlaybackPlayerReady(probe, baseline)
}

/** Odpakowuje wynik `evaluateJavascript` (łańcuch JSON lub obiekt JSON). */
internal fun unwrapEvaluateJavascriptString(raw: String?): String? {
    val value = raw?.trim().orEmpty()
    if (value.isEmpty() || value == "null") return null
    return try {
        when (val parsed = JSONTokener(value).nextValue()) {
            is String -> parsed.takeIf { it.isNotBlank() }
            is JSONObject -> parsed.toString()
            else -> null
        }
    } catch (_: Exception) {
        value.takeIf { it.startsWith("{") }
    }
}

/** Parsuje wynik sondy; błędny lub spóźniony JSON jest ignorowany. */
internal fun parsePlaybackProbe(raw: String?): PlaybackProbeState? {
    val payload = unwrapEvaluateJavascriptString(raw) ?: return null
    return try {
        val json = JSONObject(payload)
        if (json.has("error")) return null
        PlaybackProbeState(
            hasPlayer = json.optBoolean("hasPlayer", false),
            kind = json.optString("kind", "").takeIf { it == "iframe" || it == "video" }.orEmpty(),
            targetKey = json.optString("targetKey", ""),
            targetLoads = json.optInt("targetLoads", 0),
            selectionKey = json.optString("selectionKey", ""),
            selectionClicked = json.optBoolean("selectionClicked", false),
            selectionAmbiguous = json.optBoolean("selectionAmbiguous", false),
            rowCount = json.optInt("rowCount", 0),
            matchedBy = when (val method = json.optString("matchedBy", "")) {
                "data-online-id", "data-episode", "report-player", "data-id", "react-key", "metadata" -> method
                else -> ""
            },
            videoPresent = json.optBoolean("videoPresent", false),
            videoReadyState = json.optInt("videoReadyState", 0),
            videoPaused = json.optBoolean("videoPaused", true),
            videoEnded = json.optBoolean("videoEnded", false),
            videoError = json.optInt("videoError", 0),
            videoKey = json.optString("videoKey", ""),
            videoPlaying = json.optBoolean("videoPlaying", false),
            iframeUrl = json.optString("iframeUrl", "")
        )
    } catch (_: Exception) {
        null
    }
}

private val playbackEpisodePathRegex =
    Regex("^/(?:episode|epek)/(\\d+)(?:-[a-z0-9-]+)?/view/(\\d+)/?$")

private const val IFRAME_READY_GRACE_MS = 2_500L

private fun isTrustedPlaybackOrigin(uri: Uri?): Boolean =
    uri != null &&
        uri.scheme.equals("https", ignoreCase = true) &&
        uri.host.equals("shinden.pl", ignoreCase = true) &&
        (uri.port == -1 || uri.port == 443) &&
        uri.userInfo == null

private fun samePlaybackEpisode(actual: Uri, expected: Uri): Boolean {
    val actualMatch = playbackEpisodePathRegex.matchEntire(actual.path.orEmpty()) ?: return false
    val expectedMatch = playbackEpisodePathRegex.matchEntire(expected.path.orEmpty()) ?: return false
    return actualMatch.groupValues[1] == expectedMatch.groupValues[1] &&
        actualMatch.groupValues[2] == expectedMatch.groupValues[2]
}

private fun deniedPlaybackResponse(): WebResourceResponse =
    WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))

private fun installPlaybackDocumentStartScript(view: WebView): Boolean {
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
        return false
    }
    return try {
        // Wyłącznie strona Shindena; nigdy iframe zewnętrznego hostingu.
        WebViewCompat.addDocumentStartJavaScript(view, antiAdblockScript, setOf("https://shinden.pl"))
        true
    } catch (_: Exception) {
        false
    }
}

package com.example.shindenpocket.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider

@Composable
internal fun EpisodePlayerDialog(
    state: PlaybackState,
    onDismiss: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onSourceSelected: (Int) -> Unit,
    onRetry: () -> Unit,
    onMarkWatched: () -> Unit,
    onWebEvent: (Long, PlaybackWebEvent) -> Unit
) {
    val episode = state.episode
    val source = state.selectedIndex?.let(state.sources::getOrNull)
    val error = state.phase as? PlaybackPhase.Error
    val interactive = state.phase is PlaybackPhase.Ready || error?.keepPlayer == true
    var frameReady by remember(state.requestId, interactive) { mutableStateOf(false) }
    val blockingError = error != null && !error.keepPlayer
    val customView = remember(state.requestId) { PlaybackCustomView() }
    val customViewShown = customView.view != null
    var fullscreen by remember { mutableStateOf(false) }
    var orientation by remember { mutableStateOf(PlaybackOrientation.Auto) }
    var openMenu by remember(state.requestId) { mutableStateOf<PlayerMenu?>(null) }

    DisposableEffect(customView) { onDispose { customView.dispose() } }
    LaunchedEffect(customView, state.phase) {
        if (blockingError) customView.close()
    }

    Dialog(
        onDismissRequest = {
            when {
                openMenu == PlayerMenu.Sources -> openMenu = PlayerMenu.Options
                openMenu != null -> openMenu = null
                customView.close() -> Unit
                fullscreen -> fullscreen = false
                else -> onDismiss()
            }
        },
        properties = DialogProperties(
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        PlaybackWindowEffects(window, orientation, keepAwake = episode != null && !blockingError)

        BoxWithConstraints(Modifier.fillMaxSize().background(playerBackground)) {
            val chromeInsets = WindowInsets.safeDrawing.union(WindowInsets.displayCutout)
            val floating = fullscreen || customViewShown || maxWidth > maxHeight
            val controls: @Composable (Modifier) -> Unit = { modifier ->
                PlayerControls(
                    state = state,
                    orientation = orientation,
                    fullscreen = fullscreen || customViewShown,
                    floating = floating,
                    menu = openMenu,
                    onMenuChange = { openMenu = it },
                    onClose = { customView.close(); onDismiss() },
                    onPrevious = { customView.close(); onPrevious() },
                    onNext = { customView.close(); onNext() },
                    onSourceSelected = { customView.close(); onSourceSelected(it) },
                    onRetry = { customView.close(); onRetry() },
                    onMarkWatched = onMarkWatched,
                    onOrientationChanged = { orientation = it },
                    onFullscreenToggle = {
                        openMenu = null
                        if (!customView.close()) fullscreen = !fullscreen
                    },
                    modifier = modifier
                )
            }

            val layout = if (floating) Modifier else Modifier.windowInsetsPadding(chromeInsets)
            Column(layout.fillMaxSize()) {
                // Keep one WebView call site across menu, rotation and fullscreen changes.
                Box(Modifier.fillMaxWidth().weight(1f, fill = floating || blockingError)) {
                    val viewport = if (fullscreen) Modifier.fillMaxSize()
                    else Modifier.align(Alignment.Center).aspectRatio(16f / 9f)
                    if (episode != null && source != null && !blockingError) {
                        key(episode.id) {
                            PlaybackWebView(
                                episodePageUrl = episode.pageUrl,
                                source = source,
                                requestId = state.requestId,
                                modifier = viewport,
                                onEvent = onWebEvent,
                                onVisualReady = if (interactive && !frameReady) ({ frameReady = true }) else null,
                                onShowCustomView = { view, callback ->
                                    openMenu = null
                                    customView.show(view, callback)
                                },
                                onHideCustomView = { customView.close(notifyWeb = false) }
                            )
                        }
                    }
                    customView.view?.let { PlaybackCustomViewSurface(it, Modifier.fillMaxSize()) }
                    if (!customViewShown && blockingError) {
                        PlaybackError(
                            message = error.message,
                            onRetry = { customView.close(); onRetry() },
                            modifier = Modifier.align(Alignment.Center).windowInsetsPadding(chromeInsets).padding(12.dp)
                        )
                    } else if (!customViewShown && !frameReady) {
                        // Keep the WebView laid out while hiding the page and blocking taps on it.
                        Surface(if (floating) Modifier.fillMaxSize() else viewport, color = Color.Black) {
                            Box(contentAlignment = Alignment.Center) {
                                CircularProgressIndicator(
                                    modifier = Modifier.semantics { contentDescription = "Ładowanie odtwarzacza" },
                                    color = playerAccent
                                )
                            }
                        }
                    }
                    if (floating) controls(Modifier.windowInsetsPadding(chromeInsets).padding(4.dp))
                }
                if (!floating) controls(Modifier.heightIn(max = this@BoxWithConstraints.maxHeight / 2))
            }
        }
    }
}

@Composable
private fun PlaybackError(message: String, onRetry: () -> Unit, modifier: Modifier = Modifier) {
    Surface(modifier.widthIn(max = 360.dp), color = playerPanel, shape = MaterialTheme.shapes.large) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                message, color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
            )
            TextButton(onClick = onRetry) {
                Text("Spróbuj ponownie", color = playerAccent)
            }
        }
    }
}

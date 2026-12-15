package com.example.shindenpocket.ui

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.example.shindenpocket.data.OfflineLibraryStore
import com.example.shindenpocket.data.PlaybackPreferences
import com.example.shindenpocket.data.PlaybackSourceCache
import com.example.shindenpocket.data.ShindenAuth
import com.example.shindenpocket.data.ShindenEpisodesApi
import com.example.shindenpocket.data.ShindenWatchedApi
import com.example.shindenpocket.data.TrackedEpisode
import com.example.shindenpocket.data.TrackedEpisodesResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

@Composable
internal fun rememberPlaybackController(
    titleId: Int,
    title: String,
    userId: Int?,
    offline: Boolean,
    episodes: List<PlaybackEpisode>,
    canWriteWatched: Boolean,
    onOpened: () -> Unit,
    onWatchedResult: (TrackedEpisodesResult, confirmed: Boolean) -> Unit
): PlaybackController {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val session by ShindenAuth.playbackSessionVersion.collectAsState()
    val opened by rememberUpdatedState(onOpened)
    val watchedResult by rememberUpdatedState(onWatchedResult)
    val cache = remember(context, titleId, userId, offline, session) { PlaybackSourceCache() }
    val controller = remember(cache, title) {
        val epoch = session
        val account = userId ?: 0
        val active = { account > 0 && !offline && ShindenAuth.playbackSessionVersion.value == epoch }
        PlaybackController(
            scope = scope,
            title = title,
            loadSources = { episode, force ->
                if (!active()) throw CancellationException("Inactive playback session")
                cache.load(episode.pageUrl, titleId, episode.id, account, force)
            },
            rank = { sources, failed -> PlaybackPreferences.rankedIndices(context, account, titleId, sources, failed) },
            preferredService = { PlaybackPreferences.preferredService(context, account, titleId) },
            recordOpened = { episode, source ->
                PlaybackPreferences.saveOpened(context, account, titleId, episode.id, episode.number, source.service)
                opened()
            },
            confirmWorking = { PlaybackPreferences.confirmWorkingService(context, account, titleId, it.service) },
            writeWatched = { episode ->
                syncPlaybackWatched(context, account, titleId, episode.id, false, true, epoch) { fresh, confirmed ->
                    if (active()) watchedResult(fresh, confirmed)
                }
            },
            askBefore = { exit ->
                when (exit) {
                    PlaybackExit.Close -> PlaybackPreferences.askOnClose(context, account)
                    PlaybackExit.Next -> PlaybackPreferences.askOnNext(context, account)
                    PlaybackExit.Previous -> false
                }
            },
            isCurrentSession = active,
            cancelPendingSources = cache::cancelPending,
            rememberManualSource = { PlaybackPreferences.saveService(context, account, titleId, it.service) }
        )
    }
    DisposableEffect(cache) { onDispose(cache::close) }
    DisposableEffect(controller) { onDispose(controller::dispose) }
    SideEffect { controller.updateCatalog(episodes, canWriteWatched) }
    return controller
}

internal fun TrackedEpisode.playbackEpisode(): PlaybackEpisode? =
    detailUrl?.takeIf { hasOnlineVersion == true }?.let {
        PlaybackEpisode(episodeId, title, number, it, watched)
    }

internal suspend fun syncPlaybackWatched(
    context: Context,
    userId: Int,
    titleId: Int,
    episodeId: Int,
    wasWatched: Boolean,
    wantWatched: Boolean,
    session: Long,
    onResult: (TrackedEpisodesResult, confirmed: Boolean) -> Unit
): Boolean {
    suspend fun checkSession() {
        currentCoroutineContext().ensureActive()
        if (ShindenAuth.playbackSessionVersion.value != session) {
            throw CancellationException("Shinden session changed")
        }
    }
    checkSession()
    ShindenWatchedApi.setWatched(titleId, userId, episodeId, wasWatched, wantWatched, session)
    checkSession()
    val fresh = ShindenEpisodesApi.fetchTrackedEpisodes(titleId, userId)
    checkSession()
    val confirmed = fresh.items.firstOrNull { it.episodeId == episodeId }?.watched == wantWatched
    try {
        OfflineLibraryStore.saveEpisodes(context, userId, titleId, fresh)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // Server confirmation is authoritative; disk cache is optional.
    }
    checkSession()
    onResult(fresh, confirmed)
    return confirmed
}

@Composable
internal fun PlaybackHost(controller: PlaybackController) {
    val state by controller.state.collectAsState()
    val episode = state.episode ?: return
    EpisodePlayerDialog(
        state = state,
        onDismiss = { controller.requestExit(PlaybackExit.Close) },
        onNext = { controller.requestExit(PlaybackExit.Next) },
        onPrevious = { controller.requestExit(PlaybackExit.Previous) },
        onSourceSelected = controller::select,
        onRetry = controller::retry,
        onMarkWatched = controller::markWatched,
        onWebEvent = controller::onWebEvent
    )
    state.confirmation?.let { exit ->
        val saving = state.watchStatus == PlaybackWatchStatus.Saving
        val error = (state.watchStatus as? PlaybackWatchStatus.Error)?.message
        AlertDialog(
            onDismissRequest = { controller.answerConfirmation(null) },
            title = { Text("Odcinek ${episode.number} — obejrzany?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(if (exit == PlaybackExit.Next)
                        "Oznaczyć odcinek na Shinden przed przejściem do następnego?"
                    else "Oznaczyć odcinek na Shinden przed zamknięciem odtwarzacza?")
                    if (saving) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Text("Synchronizuję z Shinden…")
                    }
                    error?.let { PocketMessage(it, type = PocketMessageType.ERROR) }
                }
            },
            confirmButton = {
                TextButton(enabled = state.canMarkWatched && !saving && error == null,
                    onClick = { controller.answerConfirmation(true) }) {
                    Text(if (exit == PlaybackExit.Next) "Oznacz i dalej" else "Oznacz i zamknij")
                }
            },
            dismissButton = {
                Row {
                    TextButton(enabled = !saving, onClick = { controller.answerConfirmation(null) }) { Text("Zostań") }
                    TextButton(enabled = !saving, onClick = { controller.answerConfirmation(false) }) { Text("Nie teraz") }
                }
            }
        )
    }
}

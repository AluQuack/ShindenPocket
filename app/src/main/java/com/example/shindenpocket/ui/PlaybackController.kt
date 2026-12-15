package com.example.shindenpocket.ui

import com.example.shindenpocket.data.EpisodeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

internal data class PlaybackEpisode(
    val id: Int,
    val title: String?,
    val number: String,
    val pageUrl: String,
    val watched: Boolean?
)

internal sealed interface PlaybackPhase {
    data object Idle : PlaybackPhase
    data class LoadingPage(val progress: Int? = null) : PlaybackPhase
    data object SelectingSource : PlaybackPhase
    data object LoadingPlayer : PlaybackPhase
    data class Ready(val playing: Boolean? = null) : PlaybackPhase
    data class Error(val message: String, val keepPlayer: Boolean = false) : PlaybackPhase
}

internal fun PlaybackPhase.canRetry() =
    this is PlaybackPhase.Error || (this is PlaybackPhase.Ready && playing == null)

internal sealed interface PlaybackWatchStatus {
    data object Idle : PlaybackWatchStatus
    data object Saving : PlaybackWatchStatus
    data object Saved : PlaybackWatchStatus
    data class Error(val message: String) : PlaybackWatchStatus
}

internal enum class PlaybackExit { Previous, Next, Close }

internal data class PlaybackState(
    val title: String,
    val episode: PlaybackEpisode? = null,
    val sources: List<EpisodeSource> = emptyList(),
    val selectedIndex: Int? = null,
    val requestId: Long = 0,
    val phase: PlaybackPhase = PlaybackPhase.Idle,
    val failedSources: Map<Int, String> = emptyMap(),
    val notice: String? = null,
    val preferredService: String? = null,
    val canPrevious: Boolean = false,
    val canNext: Boolean = false,
    val canMarkWatched: Boolean = false,
    val movingEpisode: Boolean = false,
    val watchStatus: PlaybackWatchStatus = PlaybackWatchStatus.Idle,
    val confirmation: PlaybackExit? = null
)

/** Main-thread session state. The WebView is owned solely by the dialog. */
internal class PlaybackController(
    private val scope: CoroutineScope,
    title: String,
    private val loadSources: suspend (PlaybackEpisode, force: Boolean) -> List<EpisodeSource>,
    private val rank: (List<EpisodeSource>, Set<Int>) -> List<Int>,
    private val preferredService: () -> String?,
    private val recordOpened: (PlaybackEpisode, EpisodeSource) -> Unit,
    private val confirmWorking: (EpisodeSource) -> Unit,
    private val writeWatched: suspend (PlaybackEpisode) -> Boolean,
    private val askBefore: (PlaybackExit) -> Boolean,
    private val isCurrentSession: () -> Boolean = { true },
    private val cancelPendingSources: () -> Unit = {},
    private val timeoutMs: Long = 60_000,
    private val sourceTimeoutMs: Long = 25_000,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val rememberManualSource: (EpisodeSource) -> Unit = {}
) {
    private val mutableState = MutableStateFlow(PlaybackState(title))
    val state: StateFlow<PlaybackState> = mutableState.asStateFlow()
    private var catalog = emptyList<PlaybackEpisode>()
    private var watchAvailable = false
    private var sequence = 0L
    private var request: Job? = null
    private var timeout: Job? = null
    private var prefetch: Job? = null
    private var watchWrite: Job? = null
    private var prefetchedEpisodeId: Int? = null
    private val attempted = mutableSetOf<SourceIdentity>()
    private val failedHosts = linkedMapOf<String, Long>()
    private var confirmedRequest: Long? = null
    private var disposed = false
    private val current get() = mutableState.value
    private val active get() = !disposed && isCurrentSession()

    fun updateCatalog(episodes: List<PlaybackEpisode>, canWriteWatched: Boolean) {
        if (!active) return
        val changed = catalog != episodes
        catalog = episodes
        watchAvailable = canWriteWatched
        val episode = current.episode ?: return
        val fresh = episodes.firstOrNull { it.id == episode.id }
        publishEpisode(current.copy(episode = fresh ?: episode.copy(watched = null)))
        if (changed) prefetchNext()
    }

    fun resume(lastId: Int?): Boolean {
        if (!active || current.episode != null) return false
        val position = catalog.indexOfFirst { it.id == lastId }
        val target = catalog.getOrNull(position)?.takeIf { it.watched == false }
            ?: catalog.drop(position + 1).firstOrNull { it.watched == false }
            ?: catalog.firstOrNull { it.watched == false }
            ?: return false
        open(target)
        return true
    }

    suspend fun sourcesFor(episode: PlaybackEpisode, force: Boolean): List<EpisodeSource> {
        if (!active) throw CancellationException("Inactive playback session")
        val sources = withTimeout(sourceTimeoutMs) { loadSources(episode, force) }
        if (!active) throw CancellationException("Inactive playback session")
        return sources
    }

    fun sourceOrder(sources: List<EpisodeSource>): List<Int> = ranked(sources, emptySet())

    fun preferredHost(): String? = preferredService()

    fun open(episode: PlaybackEpisode, sources: List<EpisodeSource>? = null, index: Int? = null) {
        if (!active || (index != null && sources?.getOrNull(index) == null)) return
        prepareEpisode(episode)
        if (sources == null) fetch(episode) else installSources(sources, index)
    }

    fun select(index: Int) {
        if (!active || index !in current.sources.indices ||
            (index == current.selectedIndex && current.phase !is PlaybackPhase.Error)
        ) return
        rememberManualSource(current.sources[index])
        attempted.clear()
        startSource(index, notice = null)
    }

    fun retry() {
        if (!active || !current.phase.canRetry()) return
        val episode = current.episode ?: return
        attempted.clear()
        val index = current.selectedIndex
        if (index == null) fetch(episode, force = true)
        else startSource(index, notice = null)
    }

    fun onWebEvent(id: Long, event: PlaybackWebEvent) {
        if (!accepts(id) || current.selectedIndex == null || current.phase is PlaybackPhase.Error) return
        when (event) {
            is PlaybackWebEvent.LoadingPage -> setPhase(PlaybackPhase.LoadingPage(event.progress))
            PlaybackWebEvent.SelectingSource -> setPhase(PlaybackPhase.SelectingSource)
            PlaybackWebEvent.LoadingPlayer -> setPhase(PlaybackPhase.LoadingPlayer)
            is PlaybackWebEvent.Ready -> {
                timeout?.cancel()
                setPhase(PlaybackPhase.Ready(event.playing))
                if (event.playing == true && confirmedRequest != id) {
                    confirmedRequest = id
                    current.sources.getOrNull(current.selectedIndex ?: -1)?.let {
                        failedHosts.remove(hostKey(it))
                        confirmWorking(it)
                        mutableState.value = current.copy(preferredService = preferredService())
                    }
                }
            }
            is PlaybackWebEvent.Unconfirmed -> unconfirmed(event.message)
            is PlaybackWebEvent.Failure -> fail(event.message, event.allowFallback)
        }
    }

    fun requestExit(exit: PlaybackExit) {
        if (!active || current.episode == null || current.confirmation != null) return
        if (exit == PlaybackExit.Next && !current.canNext ||
            exit == PlaybackExit.Previous && !current.canPrevious
        ) return
        if (current.selectedIndex != null && current.canMarkWatched && current.episode?.watched == false &&
            current.watchStatus == PlaybackWatchStatus.Idle && askBefore(exit)
        ) {
            mutableState.value = current.copy(confirmation = exit)
        } else {
            leave(exit)
        }
    }

    fun answerConfirmation(save: Boolean?) {
        val exit = current.confirmation ?: return
        if (!active || current.watchStatus == PlaybackWatchStatus.Saving) return
        when (save) {
            true -> markWatched(exit)
            false -> leave(exit)
            null -> mutableState.value = current.copy(confirmation = null)
        }
    }

    fun markWatched() = markWatched(null)

    private fun markWatched(then: PlaybackExit?) {
        val episode = current.episode ?: return
        if (!active || !current.canMarkWatched || episode.watched != false ||
            current.watchStatus != PlaybackWatchStatus.Idle
        ) return
        mutableState.value = current.copy(watchStatus = PlaybackWatchStatus.Saving)
        watchWrite = scope.launch {
            val saved = try {
                writeWatched(episode)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            if (!active || current.episode?.id != episode.id) return@launch
            if (saved) {
                catalog = catalog.map { if (it.id == episode.id) it.copy(watched = true) else it }
                publishEpisode(current.copy(
                    episode = current.episode?.copy(watched = true),
                    watchStatus = PlaybackWatchStatus.Saved
                ))
                if (then != null) leave(then)
            } else {
                mutableState.value = current.copy(watchStatus = PlaybackWatchStatus.Error(
                    "Nie potwierdzono zapisu na Shinden. Odśwież listę przed ponowieniem."
                ))
            }
        }
    }

    fun dispose() {
        disposed = true
        close()
        catalog = emptyList()
        failedHosts.clear()
    }

    private fun leave(exit: PlaybackExit) {
        mutableState.value = current.copy(confirmation = null)
        when (exit) {
            PlaybackExit.Close -> close()
            PlaybackExit.Next -> adjacent(1)?.let { open(it) }
            PlaybackExit.Previous -> adjacent(-1)?.let { open(it) }
        }
    }

    private fun close() {
        request?.cancel()
        timeout?.cancel()
        prefetch?.cancel()
        watchWrite?.cancel()
        cancelPendingSources()
        prefetchedEpisodeId = null
        attempted.clear()
        mutableState.value = PlaybackState(title = current.title, requestId = ++sequence)
    }

    private fun prepareEpisode(episode: PlaybackEpisode) {
        request?.cancel()
        timeout?.cancel()
        watchWrite?.cancel()
        // Leave an in-flight prefetch for this target alive so navigation can join it.
        if (prefetchedEpisodeId != episode.id) {
            prefetch?.cancel()
            prefetchedEpisodeId = null
        }
        attempted.clear()
        publishEpisode(PlaybackState(
            title = current.title, episode = episode, requestId = ++sequence,
            phase = PlaybackPhase.LoadingPage(), preferredService = preferredService()
        ))
    }

    private fun fetch(episode: PlaybackEpisode, force: Boolean = false) {
        request?.cancel()
        val id = ++sequence
        mutableState.value = current.copy(phase = PlaybackPhase.LoadingPage(), requestId = id,
            movingEpisode = true, notice = null)
        request = scope.launch {
            try {
                val sources = withTimeout(sourceTimeoutMs) { loadSources(episode, force) }
                if (accepts(id)) installSources(sources, null)
            } catch (_: TimeoutCancellationException) {
                if (accepts(id)) metadataError("Przekroczono czas pobierania listy źródeł.")
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (accepts(id)) metadataError("Nie udało się pobrać źródeł odcinka.")
            }
        }
    }

    private fun metadataError(message: String) {
        mutableState.value = current.copy(phase = PlaybackPhase.Error(message), movingEpisode = false)
    }

    private fun installSources(sources: List<EpisodeSource>, requestedIndex: Int?) {
        mutableState.value = current.copy(sources = sources.toList(), movingEpisode = false)
        val index = requestedIndex ?: ranked().firstOrNull()
        if (index == null) metadataError("Brak dostępnych źródeł odcinka.")
        else {
            if (requestedIndex != null) rememberManualSource(sources[index])
            startSource(index, notice = null)
            prefetchNext()
        }
    }

    private fun startSource(index: Int, notice: String?) {
        val source = current.sources.getOrNull(index) ?: return
        val episode = current.episode ?: return
        timeout?.cancel()
        val id = ++sequence
        attempted += sourceKey(index)
        mutableState.value = current.copy(selectedIndex = index, requestId = id,
            phase = PlaybackPhase.LoadingPage(), failedSources = current.failedSources - index,
            notice = notice, movingEpisode = false, preferredService = preferredService())
        recordOpened(episode, source)
        timeout = scope.launch {
            delay(timeoutMs)
            if (accepts(id) && current.phase !is PlaybackPhase.Ready && current.phase !is PlaybackPhase.Error) {
                unconfirmed("Przekroczono czas ładowania odtwarzacza.")
            }
        }
    }

    private fun unconfirmed(message: String) {
        timeout?.cancel()
        mutableState.value = current.copy(phase = PlaybackPhase.Error(message, keepPlayer = true), notice = message)
    }

    private fun fail(message: String, sourceFailure: Boolean) {
        timeout?.cancel()
        val index = current.selectedIndex
        if (sourceFailure && index != null) {
            val host = hostKey(current.sources[index])
            failedHosts.remove(host)
            failedHosts[host] = nowMs()
            if (failedHosts.size > 32) failedHosts.remove(failedHosts.keys.first())
            mutableState.value = current.copy(failedSources = current.failedSources + (index to message))
        }
        val next = if (sourceFailure && attempted.size < MAX_ATTEMPTS) {
            ranked().firstOrNull { sourceKey(it) !in attempted }
        } else null
        if (next != null) {
            val previous = index?.let { current.sources[it].service }.orEmpty()
            startSource(next, "Nie udało się otworzyć źródła $previous. Przełączono na ${current.sources[next].service}.")
        } else {
            mutableState.value = current.copy(phase = PlaybackPhase.Error(message))
        }
    }

    private fun ranked(
        sources: List<EpisodeSource> = current.sources,
        failed: Set<Int> = current.failedSources.keys
    ): List<Int> {
        val now = nowMs()
        val failures = failed + sources.indices.filter { index ->
            failedHosts[hostKey(sources[index])]?.let { now - it < 120_000L } == true
        }
        return rank(sources, failures).filter { it in sources.indices }
    }

    private fun hostKey(source: EpisodeSource) = source.service.trim().lowercase(java.util.Locale.ROOT)

    private fun sourceKey(index: Int): SourceIdentity = current.sources[index].let { source ->
        source.playerId?.let { SourceIdentity(it) } ?: SourceIdentity(
            id = null, host = hostKey(source),
            quality = source.quality.orEmpty().trim().lowercase(java.util.Locale.ROOT),
            languages = source.languages.map { it.trim().lowercase(java.util.Locale.ROOT) }.toSet()
        )
    }

    private data class SourceIdentity(
        val id: String?, val host: String = "", val quality: String = "", val languages: Set<String> = emptySet()
    )

    private fun prefetchNext() {
        if (current.sources.isEmpty()) return
        val next = adjacent(1)
        if (next?.id == prefetchedEpisodeId) return
        prefetch?.cancel()
        prefetchedEpisodeId = next?.id
        if (next == null) return
        prefetch = scope.launch {
            try {
                withTimeout(sourceTimeoutMs) { loadSources(next, false) }
            } catch (_: TimeoutCancellationException) {
                // Foreground navigation can try again.
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Prefetch must not change the active episode's state.
            }
        }
    }

    private fun adjacent(direction: Int, episode: PlaybackEpisode? = current.episode): PlaybackEpisode? {
        val position = catalog.indexOfFirst { it.id == episode?.id }
        return if (position >= 0) catalog.getOrNull(position + direction) else null
    }

    private fun publishEpisode(state: PlaybackState) {
        mutableState.value = state.copy(
            canPrevious = adjacent(-1, state.episode) != null,
            canNext = adjacent(1, state.episode) != null,
            canMarkWatched = watchAvailable && state.episode?.watched != null
        )
    }

    private fun setPhase(phase: PlaybackPhase) {
        mutableState.value = current.copy(phase = phase)
    }

    private fun accepts(id: Long) = active && current.episode != null && current.requestId == id

    private companion object {
        const val MAX_ATTEMPTS = 3
    }
}

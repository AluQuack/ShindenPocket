package com.example.shindenpocket.ui

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.shindenpocket.data.*
import com.example.shindenpocket.ui.theme.PocketPalette
import com.example.shindenpocket.ui.theme.PocketRadius
import kotlinx.coroutines.CancellationException

/** Szczegóły serii katalogowej z odcinkami, źródłami i playerem biblioteki. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SeasonAnimeDetailsScreen(
    anime: SeasonAnime,
    userId: Int?,
    username: String? = null,
    libraryAnime: Anime? = null,
    offlineMode: Boolean,
    onBack: () -> Unit,
    onAnimeUpdated: ((Anime) -> Unit)? = null,
    onPlaybackOpened: () -> Unit = {},
    onWatchedChanged: () -> Unit = {},
    onRelatedClick: (SeasonAnime) -> Unit = {}
) {
    val context = LocalContext.current
    val session by ShindenAuth.playbackSessionVersion.collectAsState()
    var currentLibraryAnime by remember(anime.id, userId, session, libraryAnime) { mutableStateOf(libraryAnime) }
    var tab by remember(anime.id) { mutableIntStateOf(0) }
    var info by remember(anime.id) { mutableStateOf<SeasonSeriesInfo?>(null) }
    var episodes by remember(anime.id, userId, session) { mutableStateOf<List<SeasonSeriesEpisode>>(emptyList()) }
    var loading by remember(anime.id) { mutableStateOf(false) }
    var error by remember(anime.id) { mutableStateOf<String?>(null) }
    var revision by remember(anime.id) { mutableIntStateOf(0) }
    var selectedEpisodeId by remember(anime.id, userId, session) { mutableStateOf<Int?>(null) }
    val inLibrary = currentLibraryAnime?.isInUserLibrary == true
    var tracked by remember(anime.id, userId, session, inLibrary, offlineMode) {
        mutableStateOf<TrackedEpisodesResult?>(null)
    }
    var filter by remember(anime.id) { mutableIntStateOf(0) }
    var sortDescending by remember(anime.id) { mutableStateOf(false) }

    LaunchedEffect(anime.id, offlineMode, userId, session, revision) {
        if (offlineMode) {
            error = "Lista odcinków anime spoza biblioteki wymaga internetu."
            loading = false
            return@LaunchedEffect
        }
        loading = true
        error = null
        try {
            // Brak opisu lub metadanych nie może zablokować listy odcinków.
            try { info = SeasonSeriesApi.fetchInfo(anime.id) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { info = null }
            episodes = SeasonSeriesApi.fetchEpisodes(anime.id, userId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            error = "Nie udało się pobrać szczegółów anime. Spróbuj ponownie."
        } finally {
            loading = false
        }
    }

    LaunchedEffect(anime.id, userId, session, inLibrary, offlineMode, tab, revision) {
        val account = userId ?: return@LaunchedEffect
        if (!inLibrary || offlineMode || tab != 1) return@LaunchedEffect
        try {
            tracked = ShindenEpisodesApi.fetchTrackedEpisodes(anime.id, account)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            tracked = null
        }
    }

    val ordered = remember(episodes) {
        episodes.sortedWith(compareBy({ it.number.toDoubleOrNull() ?: Double.MAX_VALUE }, { it.id }))
    }
    val onlineEpisodes = remember(ordered) {
        ordered.filter { it.online == true && it.detailUrl != null }
    }
    val filtered = remember(ordered, filter) {
        when (filter) {
            1 -> ordered.filter { it.online == true }
            2 -> ordered.filter { it.online == false }
            else -> ordered
        }
    }
    val displayed = remember(filtered, sortDescending) {
        if (sortDescending) filtered.asReversed() else filtered
    }
    val selectedEpisode = selectedEpisodeId?.let { id -> ordered.firstOrNull { it.id == id } }
    val watchedById = remember(tracked) { tracked?.items.orEmpty().associate { it.episodeId to it.watched } }
    val playable = remember(onlineEpisodes, watchedById) {
        onlineEpisodes.mapNotNull { ep ->
            ep.detailUrl?.let { PlaybackEpisode(ep.id, ep.title, ep.number, it, watchedById[ep.id]) }
        }
    }
    val playback = rememberPlaybackController(
        titleId = anime.id, title = anime.title, userId = userId, offline = offlineMode,
        episodes = playable, canWriteWatched = inLibrary && tracked != null,
        onOpened = onPlaybackOpened,
        onWatchedResult = { fresh, confirmed ->
            tracked = fresh
            if (confirmed) {
                currentLibraryAnime = currentLibraryAnime?.copy(watched = fresh.watched)
                onWatchedChanged()
            }
        }
    )

    BackHandler(enabled = selectedEpisodeId != null) {
        selectedEpisodeId = null
    }

    val scheme = MaterialTheme.colorScheme
    val episodesTabLabel = if (ordered.isNotEmpty()) "Odcinki ${ordered.size}" else "Odcinki"
    val headerSubtitle = "Aktualny sezon · ${ordered.count { it.online == true }} online · ${ordered.size} w katalogu"
    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        PocketBackButton(label = "Wróć do sezonu", onClick = onBack)
        PocketTabs(
            labels = listOf("Opis", episodesTabLabel),
            selectedIndex = tab.coerceIn(0, 1),
            onSelect = { tab = it }
        )
        error?.let { message ->
            PocketMessage(
                message = message,
                type = PocketMessageType.ERROR,
                actionLabel = if (!offlineMode && !loading) "Spróbuj ponownie" else null,
                onAction = if (!offlineMode && !loading) ({ revision++ }) else null
            )
        }
        if (tab == 0) {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                item {
                    PocketDetailsHeader(
                        title = anime.title,
                        coverUrl = anime.coverUrl,
                        userId = userId,
                        libraryAnime = currentLibraryAnime,
                        subtitle = headerSubtitle,
                        watched = currentLibraryAnime?.watched,
                        total = currentLibraryAnime?.total?.takeIf { it > 0 } ?: ordered.size.takeIf { it > 0 },
                        seriesInfo = info,
                        expanded = true
                    )
                }
                item {
                    SeriesOverviewContent(
                        titleId = anime.id,
                        seriesTitle = anime.title,
                        userId = userId,
                        username = username,
                        offlineMode = offlineMode,
                        libraryAnime = currentLibraryAnime,
                        seriesInfo = info,
                        infoLoading = loading,
                        fallbackDescription = null,
                        fallbackCoverUrl = anime.coverUrl,
                        fallbackTotalEpisodes = ordered.size,
                        onAnimeUpdated = { updated ->
                            currentLibraryAnime = updated.takeIf { it.isInUserLibrary }
                            onAnimeUpdated?.invoke(updated)
                        },
                        onOpenEpisodes = { tab = 1 },
                        onRelatedClick = onRelatedClick
                    )
                }
            }
        } else {
            val onlineCount = remember(ordered) { ordered.count { it.online == true } }
            val upcomingCount = remember(ordered) { ordered.count { it.online == false } }
            val firstOnlineEpisode = remember(onlineEpisodes) { onlineEpisodes.firstOrNull() }
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                item {
                    PocketDetailsHeader(
                        title = anime.title,
                        coverUrl = anime.coverUrl,
                        userId = userId,
                        libraryAnime = currentLibraryAnime,
                        subtitle = headerSubtitle,
                        watched = currentLibraryAnime?.watched,
                        total = currentLibraryAnime?.total?.takeIf { it > 0 } ?: ordered.size.takeIf { it > 0 },
                        seriesInfo = info,
                        expanded = false
                    )
                }
                item {
                    val filterItems = buildList {
                        add("Wszystkie" to ordered.size)
                        add("Online" to onlineCount)
                        if (upcomingCount > 0) {
                            add("Zapowiedziane" to upcomingCount)
                        }
                    }
                    SeriesEpisodesDashboardCard(
                        seriesInfo = info,
                        filters = filterItems,
                        selectedFilter = filter,
                        onSelectFilter = { filter = it },
                        sortDescending = sortDescending,
                        onToggleSort = { sortDescending = !sortDescending },
                        onRefresh = if (!offlineMode) ({ if (!loading) revision++ }) else null,
                        refreshEnabled = !loading,
                        resumeEpisodeNumber = firstOnlineEpisode?.number,
                        resumeEpisodeTitle = firstOnlineEpisode?.title,
                        onResumeClick = firstOnlineEpisode?.let { ep ->
                            { selectedEpisodeId = ep.id }
                        }
                    )
                }
                if (loading && displayed.isEmpty()) {
                    item {
                        PocketLoadingState(message = "Pobieranie listy odcinków…")
                    }
                }
                if (loading && displayed.isNotEmpty()) {
                    item {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
                if (displayed.isEmpty() && !loading && error == null) {
                    item {
                        PocketEmptyState(
                            title = "Brak odcinków",
                            message = "Katalog nie zawiera pozycji pasujących do tego filtra.",
                            symbol = "◌"
                        )
                    }
                }
                items(displayed, key = { it.id }) { episode ->
                    PocketEpisodeCard(
                        number = episode.number,
                        title = episode.title,
                        online = episode.online,
                        airDate = episode.airDate,
                        languages = episode.languages,
                        onClick = { selectedEpisodeId = episode.id }
                    )
                }
                item { Spacer(Modifier.height(12.dp)) }
            }
        }
    }

    if (selectedEpisode != null) {
        ModalBottomSheet(
            onDismissRequest = { selectedEpisodeId = null },
            containerColor = PocketPalette.surfaceRaised,
            contentColor = Color.White
        ) {
            LazyColumn(
                modifier = Modifier.fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 10.dp)
                    .padding(bottom = 26.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                item {
                    SeriesEpisodeSheetHeader(
                        episodeNumber = selectedEpisode.number,
                        episodeTitle = selectedEpisode.title,
                        seriesTitle = anime.title,
                        online = selectedEpisode.online,
                        airDate = selectedEpisode.airDate,
                        languages = selectedEpisode.languages,
                        watched = watchedById[selectedEpisode.id]
                    )
                }
                if (userId == null || offlineMode) {
                    item {
                        PocketMessage(
                            "Aby oglądać, zaloguj się w zakładce Konto i połącz z internetem."
                        )
                    }
                } else {
                    if (selectedEpisode.online == true && selectedEpisode.detailUrl != null) {
                        item {
                            EpisodeSourcesSection(
                                episode = TrackedEpisode(
                                    episodeId = selectedEpisode.id,
                                    number = selectedEpisode.number,
                                    title = selectedEpisode.title,
                                    watched = false,
                                    hasOnlineVersion = selectedEpisode.online,
                                    airDate = selectedEpisode.airDate,
                                    languageLabels = selectedEpisode.languages,
                                    detailUrl = selectedEpisode.detailUrl
                                ),
                                controller = playback,
                                onPlay = { sources, index ->
                                    playable.firstOrNull { it.id == selectedEpisode.id }?.let {
                                        playback.open(it, sources, index)
                                        selectedEpisodeId = null
                                    }
                                }
                            )
                        }
                    } else {
                        item {
                            PocketMessage("Brak potwierdzonej wersji online dla tego odcinka.")
                        }
                    }
                    if (selectedEpisode.detailUrl != null) {
                        item {
                            OutlinedButton(
                                modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp),
                                shape = RoundedCornerShape(PocketRadius.control.dp),
                                border = BorderStroke(1.dp, PocketPalette.outlineVariant),
                                onClick = {
                                    val url = selectedEpisode.detailUrl
                                    try {
                                        context.startActivity(
                                            Intent(Intent.ACTION_VIEW, Uri.parse(url))
                                        )
                                        selectedEpisodeId = null
                                    } catch (_: Exception) {
                                        Toast.makeText(
                                            context,
                                            "Nie udało się otworzyć przeglądarki",
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                }
                            ) {
                                Text(
                                    "Otwórz odcinek na Shinden ↗",
                                    color = PocketPalette.primarySoft,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                    if (!inLibrary) item {
                        Text(
                            "Oznaczanie obejrzenia będzie dostępne po dodaniu anime do Mojej listy.",
                            style = MaterialTheme.typography.labelSmall,
                            color = PocketPalette.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }

    PlaybackHost(playback)
}

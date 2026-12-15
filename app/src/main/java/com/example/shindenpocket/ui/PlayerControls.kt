package com.example.shindenpocket.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.shindenpocket.data.EpisodeSource
import com.example.shindenpocket.ui.theme.PocketPalette

internal val playerBackground = PocketPalette.playerBackground
internal val playerPanel = PocketPalette.playerPanel
internal val playerAccent = PocketPalette.playerAccent
internal val playerMuted = PocketPalette.playerMuted

internal enum class PlayerMenu { Sources, Options }
private enum class PlayerIcon { Close, Options, Previous, Next, Expand, Collapse, Watched }

@Composable
internal fun PlayerControls(
    state: PlaybackState,
    orientation: PlaybackOrientation,
    fullscreen: Boolean,
    floating: Boolean,
    menu: PlayerMenu?,
    onMenuChange: (PlayerMenu?) -> Unit,
    onClose: () -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onSourceSelected: (Int) -> Unit,
    onRetry: () -> Unit,
    onMarkWatched: () -> Unit,
    onOrientationChanged: (PlaybackOrientation) -> Unit,
    onFullscreenToggle: () -> Unit,
    modifier: Modifier = Modifier
) {
    val selectedSource = state.selectedIndex?.let(state.sources::getOrNull)
    val episode = state.episode
    val episodeHeading = episode?.number?.takeIf(String::isNotBlank)?.let { "Odcinek $it" } ?: "Odcinek"
    val title = state.title.ifBlank { episodeHeading }
    val metadata = listOfNotNull(
        episodeHeading.takeUnless { title == it },
        episode?.title?.takeIf { it.isNotBlank() && it != title && it != episodeHeading },
        selectedSource?.formatHeaderSubtitle()
    ).joinToString(" · ")
    val watched = episode?.watched == true

    val episodeInfo: @Composable (Modifier) -> Unit = { layout ->
        Column(layout) {
            Text(
                title, Modifier.semantics { heading() }, color = Color.White, style = MaterialTheme.typography.titleSmall,
                maxLines = 1, overflow = TextOverflow.Ellipsis
            )
            if (metadata.isNotBlank()) {
                Text(
                    metadata, color = playerMuted, style = MaterialTheme.typography.bodySmall,
                    maxLines = 2, overflow = TextOverflow.Ellipsis
                )
            }
        }
    }

    Column(modifier, horizontalAlignment = Alignment.End) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            PlayerIconButton(PlayerIcon.Close, "Zamknij odtwarzacz", onClose, floating = floating)
            if (floating) {
                Spacer(Modifier.weight(1f))
            } else {
                episodeInfo(Modifier.weight(1f))
                if (selectedSource != null) {
                    PlayerIconButton(PlayerIcon.Expand, "Pełny ekran", onFullscreenToggle)
                }
            }
            PlayerIconButton(
                PlayerIcon.Options, if (menu == null) "Opcje odtwarzacza" else "Zamknij menu odtwarzacza",
                { onMenuChange(if (menu == null) PlayerMenu.Options else null) }, floating = floating
            )
        }
        if (menu == null) return@Column

        // An inline panel leaves the rest of the video touchable, unlike a modal popup.
        Surface(
            modifier = if (floating) Modifier.widthIn(max = 336.dp) else Modifier,
            color = playerPanel, contentColor = Color.White, shape = MaterialTheme.shapes.large
        ) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(8.dp)) {
                if (floating) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        episodeInfo(Modifier.weight(1f).padding(start = 8.dp))
                        if (selectedSource != null) {
                            PlayerIconButton(
                                if (fullscreen) PlayerIcon.Collapse else PlayerIcon.Expand,
                                if (fullscreen) "Opuść pełny ekran" else "Pełny ekran",
                                onFullscreenToggle
                            )
                        }
                    }
                }
                val watchStatus = state.watchStatus
                val status = when {
                    watchStatus is PlaybackWatchStatus.Error -> watchStatus.message
                    watchStatus is PlaybackWatchStatus.Saving -> "Zapisywanie obejrzenia…"
                    watched -> "Obejrzany"
                    episode?.watched == false -> "Nieobejrzany"
                    else -> null
                }
                listOfNotNull(state.notice, status).forEach { message ->
                    Text(
                        message,
                        Modifier.padding(horizontal = 8.dp, vertical = 3.dp).semantics {
                            liveRegion = LiveRegionMode.Polite
                        },
                        color = if (message == status && watchStatus is PlaybackWatchStatus.Error) {
                            MaterialTheme.colorScheme.error
                        } else playerMuted,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 2, overflow = TextOverflow.Ellipsis
                    )
                }
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    PlayerIconButton(
                        PlayerIcon.Previous, "Poprzedni odcinek", { onMenuChange(null); onPrevious() },
                        state.canPrevious && !state.movingEpisode
                    )
                    TextButton(
                        onClick = {
                            onMenuChange(if (menu == PlayerMenu.Sources) PlayerMenu.Options else PlayerMenu.Sources)
                        },
                        enabled = state.sources.isNotEmpty() && !state.movingEpisode,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                    ) {
                        Text(
                            if (menu == PlayerMenu.Sources) "Wróć do opcji"
                            else selectedSource?.let { "Źródło: ${it.service}" } ?: "Źródła",
                            color = playerAccent, maxLines = 1, overflow = TextOverflow.Ellipsis
                        )
                    }
                    PlayerIconButton(
                        PlayerIcon.Next, "Następny odcinek", { onMenuChange(null); onNext() },
                        state.canNext && !state.movingEpisode
                    )
                    if (state.canMarkWatched && episode?.watched == false && watchStatus == PlaybackWatchStatus.Idle) {
                        PlayerIconButton(PlayerIcon.Watched, "Oznacz jako obejrzany", onMarkWatched)
                    }
                }
                HorizontalDivider()
                if (menu == PlayerMenu.Sources) {
                    state.sources.forEachIndexed { index, source ->
                        val active = state.selectedIndex == index
                        val preferred = source.service.equals(state.preferredService, ignoreCase = true)
                        val error = state.failedSources[index]
                        val annotation = playbackSourceAnnotation(active, preferred, error)
                        DropdownMenuItem(
                            text = {
                                Column {
                                    Text(
                                        source.formatDropdownLabel(isSelected = false),
                                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal
                                    )
                                    if (annotation.isNotEmpty()) {
                                        Text(
                                            annotation, style = MaterialTheme.typography.bodySmall,
                                            color = if (error != null) MaterialTheme.colorScheme.error else playerMuted
                                        )
                                    }
                                }
                            },
                            modifier = Modifier.semantics { selected = active },
                            onClick = {
                                onMenuChange(null)
                                if (active && error != null) onRetry()
                                else if (!active) onSourceSelected(index)
                            }
                        )
                    }
                } else {
                    DropdownMenuItem(
                        text = { Text("Odśwież odtwarzacz") },
                        enabled = selectedSource != null && state.phase.canRetry(),
                        onClick = { onMenuChange(null); onRetry() }
                    )
                    HorizontalDivider()
                    Text(
                        "Orientacja", Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                        color = playerMuted, style = MaterialTheme.typography.labelMedium
                    )
                    PlaybackOrientation.entries.forEach { option ->
                        val active = option == orientation
                        DropdownMenuItem(
                            text = { Text(option.label + if (active) " · wybrana" else "") },
                            modifier = Modifier.semantics { selected = active },
                            onClick = { onMenuChange(null); onOrientationChanged(option) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PlayerIconButton(
    icon: PlayerIcon, description: String, onClick: () -> Unit, enabled: Boolean = true, floating: Boolean = false
) {
    IconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.size(48.dp).semantics { contentDescription = description },
        colors = IconButtonDefaults.iconButtonColors(contentColor = playerAccent)
    ) {
        val tint = LocalContentColor.current
        val backdrop = if (floating) {
            Modifier.background(playerBackground.copy(alpha = 0.72f), CircleShape).padding(5.dp)
        } else Modifier
        Canvas(backdrop.size(24.dp)) {
            val scale = size.minDimension / 24f
            fun point(x: Int, y: Int) = Offset(x * scale, y * scale)
            fun line(x1: Int, y1: Int, x2: Int, y2: Int) {
                drawLine(tint, point(x1, y1), point(x2, y2), 2 * scale, StrokeCap.Round)
            }
            when (icon) {
                PlayerIcon.Close -> {
                    line(6, 6, 18, 18)
                    line(18, 6, 6, 18)
                }
                PlayerIcon.Options -> (6..18 step 6).forEach { drawCircle(tint, 1.5f * scale, point(12, it)) }
                PlayerIcon.Previous, PlayerIcon.Next -> {
                    val start = if (icon == PlayerIcon.Previous) 15 else 9
                    line(start, 6, 24 - start, 12)
                    line(24 - start, 12, start, 18)
                }
                PlayerIcon.Expand, PlayerIcon.Collapse -> {
                    val corner = if (icon == PlayerIcon.Expand) 4 else 9
                    val end = if (icon == PlayerIcon.Expand) 9 else 4
                    for (left in listOf(true, false)) for (top in listOf(true, false)) {
                        val x = if (left) corner else 24 - corner
                        val y = if (top) corner else 24 - corner
                        line(x, y, if (left) end else 24 - end, y)
                        line(x, y, x, if (top) end else 24 - end)
                    }
                }
                PlayerIcon.Watched -> {
                    line(5, 12, 10, 17)
                    line(10, 17, 19, 7)
                }
            }
        }
    }
}

internal fun playbackSourceAnnotation(active: Boolean, preferred: Boolean, error: String?): String =
    listOfNotNull(
        "Aktywne".takeIf { active },
        "Preferowane".takeIf { preferred },
        error?.takeIf { it.isNotBlank() }?.let { "Błąd: $it" }
    ).joinToString(" · ")

internal fun EpisodeSource.formatHeaderSubtitle(): String = listOfNotNull(
    service,
    quality?.takeIf(String::isNotBlank),
    languages.takeIf { it.isNotEmpty() }?.joinToString("/")
).joinToString(" · ")

internal fun EpisodeSource.formatDropdownLabel(isSelected: Boolean): String = buildString {
    if (isSelected) append("✓ ")
    append(service)
    if (!quality.isNullOrBlank()) append(" · $quality")
    if (languages.isNotEmpty()) append(languages.joinToString(", ", prefix = " (", postfix = ")"))
}

package com.example.shindenpocket.ui

import com.example.shindenpocket.data.EpisodeSource
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

private fun testEpisode(id: Int, watched: Boolean? = false): PlaybackEpisode =
    PlaybackEpisode(id, "Episode $id", id.toString(), "https://shinden.pl/episode/1-e1/view/$id", watched)

private fun testSource(service: String, playerId: String? = "pid-$service"): EpisodeSource =
    EpisodeSource(
        service = service,
        quality = "720p",
        languages = listOf("Polski"),
        addedAt = null,
        playerId = playerId
    )

/** Thread-safe harness around PlaybackController; the controller always runs on a real dispatcher. */
private class Kit(
    val episodes: List<PlaybackEpisode> = listOf(testEpisode(1)),
    val sources: List<EpisodeSource> = listOf(testSource("A"), testSource("B"), testSource("C")),
    val timeoutMs: Long = 2_000,
    val sourceTimeoutMs: Long = 2_000
) {
    var ask: (PlaybackExit) -> Boolean = { true }
    var writeResult: suspend (PlaybackEpisode) -> Boolean = { true }
    var sessionActive = true
    var rankImpl: (List<EpisodeSource>, Set<Int>) -> List<Int> = { ranked: List<EpisodeSource>, _: Set<Int> ->
        ranked.indices.toList()
    }
    var loadBehaviour: suspend (PlaybackEpisode, Boolean) -> List<EpisodeSource> = { _, _ -> sources }
    var preferred: String? = null
    var now = 0L

    val loads = CopyOnWriteArrayList<Pair<Int, Boolean>>()
    val opened = CopyOnWriteArrayList<Pair<Int, String>>()
    val confirmed = CopyOnWriteArrayList<String>()
    val rankCalls = CopyOnWriteArrayList<Set<Int>>()
    val writes = CopyOnWriteArrayList<Int>()

    private val scope = CoroutineScope(Dispatchers.Default)

    val controller = PlaybackController(
        scope = scope,
        title = "Test title",
        loadSources = { episode, force ->
            loads += episode.id to force
            loadBehaviour(episode, force)
        },
        rank = { sources, failed ->
            rankCalls += failed
            rankImpl(sources, failed)
        },
        preferredService = { preferred },
        recordOpened = { episode, source -> opened += episode.id to source.service },
        confirmWorking = { confirmed += it.service },
        writeWatched = { episode ->
            writes += episode.id
            writeResult(episode)
        },
        askBefore = { exit -> ask(exit) },
        isCurrentSession = { sessionActive },
        timeoutMs = timeoutMs,
        sourceTimeoutMs = sourceTimeoutMs,
        nowMs = { now }
    )

    fun openEpisode(episode: PlaybackEpisode = episodes.first(), index: Int = 0) {
        controller.open(episode, sources, index)
    }

    fun await(limitMs: Long = 2_000, predicate: (PlaybackState) -> Boolean): PlaybackState {
        val deadline = System.nanoTime() + limitMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            val state = controller.state.value
            if (predicate(state)) return state
            Thread.sleep(2)
        }
        throw AssertionError("Condition not met within ${limitMs}ms. Last state: ${controller.state.value}")
    }

    fun settle(ms: Long = 250) = Thread.sleep(ms)

    fun close() {
        controller.dispose()
        scope.cancel()
    }
}

class PlaybackControllerTest {

    // region metadata / source-list failures

    @Test
    fun `metadata timeout reports error and forced retry recovers`() {
        val kit = Kit(sourceTimeoutMs = 100)
        try {
            kit.loadBehaviour = { _, _ ->
                delay(2_000)
                emptyList()
            }
            kit.controller.open(testEpisode(1))
            val error = kit.await { it.phase is PlaybackPhase.Error }
            assertEquals(
                "Przekroczono czas pobierania listy źródeł.",
                (error.phase as PlaybackPhase.Error).message
            )
            assertFalse(error.movingEpisode)
            assertTrue(error.sources.isEmpty())
            assertEquals(listOf(1 to false), kit.loads.toList())

            kit.loadBehaviour = { _, _ -> listOf(testSource("A")) }
            kit.controller.retry()
            val loading = kit.await { it.sources.size == 1 && it.selectedIndex == 0 && !it.movingEpisode }
            assertEquals(listOf(1 to false, 1 to true), kit.loads.toList())
            assertEquals(listOf(1 to "A"), kit.opened.toList())
            assertNull(loading.notice)
        } finally {
            kit.close()
        }
    }

    @Test
    fun `metadata exception reports error without inventing sources`() {
        val kit = Kit()
        try {
            kit.loadBehaviour = { _, _ -> throw IOException("network down") }
            kit.controller.open(testEpisode(1))
            val error = kit.await { it.phase is PlaybackPhase.Error }
            assertEquals("Nie udało się pobrać źródeł odcinka.", (error.phase as PlaybackPhase.Error).message)
            assertFalse(error.movingEpisode)
            assertTrue(error.sources.isEmpty())
            assertTrue(kit.opened.isEmpty())
        } finally {
            kit.close()
        }
    }

    @Test
    fun `empty source list is an error and not a fallback`() {
        val kit = Kit()
        try {
            kit.loadBehaviour = { _, _ -> emptyList() }
            kit.controller.open(testEpisode(1))
            val error = kit.await { it.phase is PlaybackPhase.Error }
            assertEquals("Brak dostępnych źródeł odcinka.", (error.phase as PlaybackPhase.Error).message)
            assertTrue(kit.opened.isEmpty())
            assertTrue(kit.rankCalls.isNotEmpty())
        } finally {
            kit.close()
        }
    }

    @Test
    fun `out of range ranking indices are discarded`() {
        val kit = Kit()
        try {
            kit.rankImpl = { sources, _ -> listOf(sources.size, -1) }
            kit.controller.open(testEpisode(1))
            val error = kit.await { it.phase is PlaybackPhase.Error }
            assertEquals("Brak dostępnych źródeł odcinka.", (error.phase as PlaybackPhase.Error).message)
            assertTrue(kit.opened.isEmpty())
        } finally {
            kit.close()
        }
    }

    @Test
    fun `open with a nonexistent explicit index is ignored`() {
        val kit = Kit()
        try {
            kit.controller.open(testEpisode(1), kit.sources, 7)
            kit.settle()
            assertNull(kit.controller.state.value.episode)
            assertEquals(PlaybackPhase.Idle, kit.controller.state.value.phase)
            assertTrue(kit.opened.isEmpty())
        } finally {
            kit.close()
        }
    }

    // endregion

    // region player timeout / fallback

    @Test
    fun `player timeout during page load does not blame the selected host`() {
        val kit = Kit(timeoutMs = 150)
        try {
            kit.openEpisode()
            kit.await { it.phase is PlaybackPhase.LoadingPage }
            val error = kit.await { it.phase is PlaybackPhase.Error }
            assertEquals("Przekroczono czas ładowania odtwarzacza.", (error.phase as PlaybackPhase.Error).message)
            assertTrue(error.failedSources.isEmpty())
            assertEquals(listOf(1 to "A"), kit.opened.toList())
            assertEquals(0, error.selectedIndex)
            kit.settle(150)
            assertEquals(1, kit.opened.size)
        } finally {
            kit.close()
        }
    }

    @Test
    fun `selection timeout preserves the player and retry targets the same host`() {
        val kit = Kit(timeoutMs = 250)
        try {
            kit.openEpisode()
            val loading = kit.await { it.phase is PlaybackPhase.LoadingPage }
            kit.controller.onWebEvent(loading.requestId, PlaybackWebEvent.SelectingSource)
            val timeout = kit.await { it.phase is PlaybackPhase.Error }
            assertTrue((timeout.phase as PlaybackPhase.Error).keepPlayer)
            assertTrue(timeout.failedSources.isEmpty())
            kit.controller.retry()
            val retry = kit.await { it.requestId != loading.requestId }
            assertEquals(0, retry.selectedIndex)
            assertEquals(listOf(1 to "A", 1 to "A"), kit.opened.toList())
        } finally {
            kit.close()
        }
    }

    @Test
    fun `embed timeout is not a host failure`() {
        val kit = Kit(timeoutMs = 250)
        try {
            kit.openEpisode()
            val loading = kit.await { it.phase is PlaybackPhase.LoadingPage }
            kit.controller.onWebEvent(loading.requestId, PlaybackWebEvent.LoadingPlayer)
            kit.await { it.phase is PlaybackPhase.LoadingPlayer }
            val timeout = kit.await { it.phase is PlaybackPhase.Error }
            assertTrue((timeout.phase as PlaybackPhase.Error).keepPlayer)
            assertEquals(listOf(1 to "A"), kit.opened.toList())
            assertTrue(timeout.failedSources.isEmpty())
        } finally {
            kit.close()
        }
    }

    @Test
    fun `ambiguous selection and opaque iframe allow retry but neither confirms nor penalizes host`() {
        val kit = Kit()
        try {
            kit.openEpisode()
            val loading = kit.await { it.phase is PlaybackPhase.LoadingPage }
            kit.controller.onWebEvent(loading.requestId, PlaybackWebEvent.Unconfirmed("DOM"))
            val uncertain = kit.await { it.phase is PlaybackPhase.Error }
            assertTrue(uncertain.failedSources.isEmpty())
            kit.controller.retry()
            val retry = kit.await { it.requestId != loading.requestId }
            kit.controller.onWebEvent(retry.requestId, PlaybackWebEvent.Ready(null))
            kit.controller.retry()
            val next = kit.await { it.requestId != retry.requestId }
            assertEquals(0, next.selectedIndex)
            assertTrue(kit.confirmed.isEmpty())
            assertTrue(next.failedSources.isEmpty())
        } finally {
            kit.close()
        }
    }

    @Test
    fun `page level failure stops immediately without blaming a host`() {
        val kit = Kit()
        try {
            kit.openEpisode()
            val loading = kit.await { it.phase is PlaybackPhase.LoadingPage }
            kit.controller.onWebEvent(
                loading.requestId,
                PlaybackWebEvent.Failure("Strona odcinka zwróciła HTTP 500.", allowFallback = false)
            )
            val error = kit.await { it.phase is PlaybackPhase.Error }
            assertEquals("Strona odcinka zwróciła HTTP 500.", (error.phase as PlaybackPhase.Error).message)
            assertTrue(error.failedSources.isEmpty())
            assertEquals(listOf(1 to "A"), kit.opened.toList())
            assertEquals(0, error.selectedIndex)
            kit.settle()
            assertEquals(1, kit.opened.size)
        } finally {
            kit.close()
        }
    }

    @Test
    fun `fallback is capped at three attempts and retry reopens the selected host`() {
        val kit = Kit(
            sources = listOf(testSource("A"), testSource("B"), testSource("C"), testSource("D"))
        )
        try {
            kit.openEpisode()
            val first = kit.await { it.selectedIndex == 0 }
            kit.controller.onWebEvent(first.requestId, PlaybackWebEvent.Failure("Nie udało się odtworzyć źródła."))
            val second = kit.await { it.selectedIndex == 1 && it.phase is PlaybackPhase.LoadingPage }
            kit.controller.onWebEvent(second.requestId, PlaybackWebEvent.Failure("Nie udało się odtworzyć źródła."))
            val third = kit.await { it.selectedIndex == 2 && it.phase is PlaybackPhase.LoadingPage }
            kit.controller.onWebEvent(third.requestId, PlaybackWebEvent.Failure("Nie udało się odtworzyć źródła."))
            val error = kit.await { it.phase is PlaybackPhase.Error }

            assertEquals("Nie udało się odtworzyć źródła.", (error.phase as PlaybackPhase.Error).message)
            assertEquals(listOf("A", "B", "C"), kit.opened.map { it.second })
            assertEquals(setOf(0, 1, 2), error.failedSources.keys)
            kit.settle()
            assertEquals(3, kit.opened.size)

            kit.controller.retry()
            val retried = kit.await { it.phase is PlaybackPhase.LoadingPage }
            assertEquals(2, retried.selectedIndex)
            assertEquals("C", kit.opened.last().second)
            assertTrue(retried.failedSources[2] == null)
            assertNull(retried.notice)
        } finally {
            kit.close()
        }
    }

    @Test
    fun `selecting a source while in error restarts it`() {
        val kit = Kit()
        try {
            kit.rankImpl = { sources, _ -> sources.indices.toList() }
            kit.openEpisode()
            val first = kit.await { it.selectedIndex == 0 }
            kit.controller.onWebEvent(first.requestId, PlaybackWebEvent.Failure("boom", allowFallback = false))
            kit.await { it.phase is PlaybackPhase.Error }

            kit.controller.select(0)
            val restarted = kit.await { it.phase is PlaybackPhase.LoadingPage }
            assertEquals(0, restarted.selectedIndex)
            assertNull(restarted.notice)
            assertEquals(2, kit.opened.size)
        } finally {
            kit.close()
        }
    }

    @Test
    fun `rank receives the set of failed source indices`() {
        val kit = Kit()
        try {
            kit.openEpisode()
            val first = kit.await { it.selectedIndex == 0 }
            kit.controller.onWebEvent(first.requestId, PlaybackWebEvent.Failure("boom"))
            kit.await { it.selectedIndex == 1 }
            assertEquals(setOf(0), kit.rankCalls.last())
        } finally {
            kit.close()
        }
    }

    @Test
    fun `failed hosts are remembered for two minutes only`() {
        val kit = Kit()
        try {
            // Metadata path: only installSources consults the ranking, so the cooldown is observable here.
            kit.controller.open(testEpisode(1))
            val first = kit.await { it.selectedIndex != null && !it.movingEpisode }
            assertEquals(emptySet<Int>(), kit.rankCalls.first())

            kit.controller.onWebEvent(first.requestId, PlaybackWebEvent.Failure("boom"))
            kit.await { it.selectedIndex == 1 }
            assertEquals(setOf(0), kit.rankCalls.last())

            kit.now = 119_000L
            kit.controller.open(testEpisode(1))
            kit.await { it.selectedIndex != null && !it.movingEpisode }
            assertEquals(setOf(0), kit.rankCalls.last())

            kit.now = 121_000L
            kit.controller.open(testEpisode(1))
            kit.await { it.selectedIndex != null && !it.movingEpisode }
            assertEquals("rank calls: ${kit.rankCalls}", emptySet<Int>(), kit.rankCalls.last())
        } finally {
            kit.close()
        }
    }

    @Test
    fun `an already attempted player id is not retried on fallback`() {
        val kit = Kit(
            sources = listOf(
                testSource("Cda", playerId = "42"),
                testSource("Cda backup", playerId = "42"),
                testSource("VK", playerId = "43")
            )
        )
        try {
            kit.openEpisode()
            val first = kit.await { it.selectedIndex == 0 }
            kit.controller.onWebEvent(first.requestId, PlaybackWebEvent.Failure("boom"))
            val fallback = kit.await { it.selectedIndex == 2 && it.phase is PlaybackPhase.LoadingPage }
            assertEquals(listOf(1 to "Cda", 1 to "VK"), kit.opened.toList())
            assertEquals(setOf(0), fallback.failedSources.keys)
        } finally {
            kit.close()
        }
    }

    @Test
    fun `fallback skips repeated metadata when ids are missing`() {
        val kit = Kit(sources = listOf(testSource("A", null), testSource("A", null), testSource("B", null)))
        try {
            kit.openEpisode()
            val first = kit.await { it.selectedIndex == 0 }
            kit.controller.onWebEvent(first.requestId, PlaybackWebEvent.Failure("boom"))
            val fallback = kit.await { it.selectedIndex == 2 }
            assertEquals(listOf(1 to "A", 1 to "B"), kit.opened.toList())
            assertEquals(setOf(0), fallback.failedSources.keys)
        } finally {
            kit.close()
        }
    }

    // endregion

    // region stale callbacks, close, session

    @Test
    fun `ready from a superseded request is ignored`() {
        val kit = Kit()
        try {
            kit.preferred = "A"
            kit.openEpisode()
            val first = kit.await { it.selectedIndex == 0 }
            kit.preferred = "B"
            kit.controller.select(1)
            val second = kit.await { it.selectedIndex == 1 && it.requestId != first.requestId }

            kit.controller.onWebEvent(first.requestId, PlaybackWebEvent.Ready(playing = true))
            kit.settle()
            assertEquals(PlaybackPhase.LoadingPage(), kit.controller.state.value.phase)
            assertTrue(kit.confirmed.isEmpty())
            assertEquals("B", kit.controller.state.value.preferredService)

            kit.controller.onWebEvent(second.requestId, PlaybackWebEvent.Ready(playing = true))
            kit.await { it.phase is PlaybackPhase.Ready }
            assertEquals(listOf("B"), kit.confirmed.toList())
            assertEquals("B", kit.controller.state.value.preferredService)
        } finally {
            kit.close()
        }
    }

    @Test
    fun `close resets state and drops late load results`() {
        val kit = Kit()
        try {
            kit.ask = { false }
            val gate = CompletableDeferred<Unit>()
            kit.loadBehaviour = { _, _ ->
                gate.await()
                listOf(testSource("A"))
            }
            kit.controller.open(testEpisode(1))
            val loading = kit.await { it.movingEpisode }
            kit.controller.requestExit(PlaybackExit.Close)
            val closed = kit.await { it.episode == null }
            assertEquals(PlaybackPhase.Idle, closed.phase)
            assertTrue(closed.sources.isEmpty())

            kit.controller.onWebEvent(loading.requestId, PlaybackWebEvent.Ready(playing = true))
            gate.complete(Unit)
            kit.settle()
            assertEquals(PlaybackPhase.Idle, kit.controller.state.value.phase)
            assertNull(kit.controller.state.value.episode)
            assertTrue(kit.confirmed.isEmpty())
            assertTrue(kit.opened.isEmpty())
        } finally {
            kit.close()
        }
    }

    @Test
    fun `inactive session freezes the controller and ignores late results`() {
        val kit = Kit()
        try {
            val gate = CompletableDeferred<Unit>()
            kit.loadBehaviour = { _, _ ->
                gate.await()
                listOf(testSource("A"))
            }
            kit.controller.open(testEpisode(1))
            val loading = kit.await { it.movingEpisode }

            kit.sessionActive = false
            kit.controller.onWebEvent(loading.requestId, PlaybackWebEvent.LoadingPlayer)
            kit.controller.select(0)
            kit.controller.retry()
            kit.controller.markWatched()
            kit.controller.requestExit(PlaybackExit.Close)
            kit.controller.updateCatalog(listOf(testEpisode(1)), canWriteWatched = true)
            assertFalse(kit.controller.resume(null))
            assertEquals(loading, kit.controller.state.value)

            gate.complete(Unit)
            kit.settle()
            assertEquals(loading, kit.controller.state.value)
            assertTrue(kit.opened.isEmpty())
            assertTrue(kit.writes.isEmpty())
        } finally {
            kit.close()
        }
    }

    @Test
    fun `late metadata for a previous episode is dropped after navigation`() {
        val kit = Kit(episodes = listOf(testEpisode(1), testEpisode(2)))
        try {
            val gate = CompletableDeferred<Unit>()
            kit.loadBehaviour = { episode, _ ->
                if (episode.id == 1) {
                    gate.await()
                    listOf(testSource("A"))
                } else {
                    listOf(testSource("B"))
                }
            }
            kit.controller.open(testEpisode(1))
            kit.await { it.movingEpisode }

            kit.controller.open(testEpisode(2))
            val second = kit.await { it.episode?.id == 2 && it.sources.isNotEmpty() && !it.movingEpisode }
            assertEquals("B", second.sources.single().service)

            gate.complete(Unit)
            kit.settle()
            val state = kit.controller.state.value
            assertEquals(2, state.episode?.id)
            assertEquals("B", state.sources.single().service)
            assertEquals(listOf(2 to "B"), kit.opened.toList())
        } finally {
            kit.close()
        }
    }

    @Test
    fun `sourcesFor enforces timeout and inactive session`() = runBlocking {
        val kit = Kit(sourceTimeoutMs = 100)
        try {
            kit.loadBehaviour = { _, _ ->
                delay(2_000)
                listOf(testSource("A"))
            }
            try {
                kit.controller.sourcesFor(testEpisode(1), force = true)
                fail("expected timeout")
            } catch (_: TimeoutCancellationException) {
                // expected
            }

            kit.sessionActive = false
            try {
                kit.controller.sourcesFor(testEpisode(1), force = false)
                fail("expected cancellation")
            } catch (_: CancellationException) {
                // expected
            }

            kit.sessionActive = true
            kit.loadBehaviour = { _, _ -> listOf(testSource("C")) }
            val sources = kit.controller.sourcesFor(testEpisode(1), force = true)
            assertEquals("C", sources.single().service)
            assertEquals(1 to true, kit.loads.last())
        } finally {
            kit.close()
        }
    }

    // endregion

    // region prefetch

    @Test
    fun `prefetch loads the next episode without recording history`() {
        val kit = Kit(episodes = listOf(testEpisode(1), testEpisode(2), testEpisode(3)), timeoutMs = 10_000)
        try {
            kit.controller.updateCatalog(kit.episodes, canWriteWatched = false)
            kit.controller.open(testEpisode(1), kit.sources, 0)
            kit.await { kit.loads.contains(2 to false) }
            kit.settle()
            assertEquals(listOf(2 to false), kit.loads.toList())
            assertEquals(listOf(1 to "A"), kit.opened.toList())

            val loading = kit.controller.state.value
            kit.controller.onWebEvent(loading.requestId, PlaybackWebEvent.Ready(playing = true))
            kit.await { it.phase is PlaybackPhase.Ready }
            kit.settle(300)
            assertEquals(PlaybackPhase.Ready(true), kit.controller.state.value.phase)
            assertEquals(listOf(1 to "A"), kit.opened.toList())
        } finally {
            kit.close()
        }
    }

    @Test
    fun `prefetch is not repeated for the same target and is skipped on the last episode`() {
        val kit = Kit(episodes = listOf(testEpisode(1), testEpisode(2), testEpisode(3)), timeoutMs = 10_000)
        try {
            kit.controller.updateCatalog(kit.episodes, canWriteWatched = false)
            kit.controller.open(testEpisode(1), kit.sources, 0)
            kit.await { kit.loads.contains(2 to false) }
            val afterFirst = kit.loads.toList()

            kit.controller.updateCatalog(kit.episodes, canWriteWatched = true)
            kit.controller.updateCatalog(listOf(testEpisode(1), testEpisode(2, watched = true)), true)
            kit.controller.updateCatalog(kit.episodes, true)
            kit.settle()
            assertEquals(afterFirst, kit.loads.toList())

            kit.controller.open(testEpisode(3), kit.sources, 0)
            kit.await { it.episode?.id == 3 && it.selectedIndex != null && !it.movingEpisode }
            kit.settle()
            assertEquals(afterFirst, kit.loads.toList())
        } finally {
            kit.close()
        }
    }

    @Test
    fun `prefetch failure leaves the active episode untouched`() {
        val kit = Kit(episodes = listOf(testEpisode(1), testEpisode(2)))
        try {
            kit.loadBehaviour = { episode, _ ->
                if (episode.id == 2) {
                    delay(20)
                    throw IOException("prefetch failed")
                }
                listOf(testSource("A"))
            }
            kit.controller.open(testEpisode(1), kit.sources, 0)
            val loading = kit.await { it.selectedIndex == 0 }
            kit.controller.onWebEvent(loading.requestId, PlaybackWebEvent.Ready(playing = true))
            val ready = kit.await { it.phase is PlaybackPhase.Ready }
            kit.settle(300)
            val state = kit.controller.state.value
            assertEquals(ready.phase, state.phase)
            assertNull(state.notice)
            assertTrue(state.failedSources.isEmpty())
            assertEquals(1, state.episode?.id)
        } finally {
            kit.close()
        }
    }

    // endregion

    // region navigation, resume, catalog

    @Test
    fun `resume picks the given episode then the next unwatched one`() {
        val catalog = listOf(testEpisode(1, true), testEpisode(2, false), testEpisode(3, false))
        val kit = Kit(episodes = catalog)
        try {
            kit.controller.updateCatalog(catalog, canWriteWatched = true)
            assertTrue(kit.controller.resume(1))
            kit.await { kit.opened.contains(2 to "A") }
            val state = kit.await { it.episode?.id == 2 && it.selectedIndex != null && !it.movingEpisode }
            assertTrue(state.canPrevious)
            assertTrue(state.canNext)
            assertEquals(listOf(2 to "A"), kit.opened.toList())
        } finally {
            kit.close()
        }
    }

    @Test
    fun `resume handles unknown ids, all watched catalogs and open sessions`() {
        val catalog = listOf(testEpisode(1, true), testEpisode(2, false), testEpisode(3, true))
        val kit = Kit(episodes = catalog)
        try {
            kit.controller.updateCatalog(catalog, canWriteWatched = false)
            assertTrue(kit.controller.resume(99))
            assertEquals(2, kit.await { it.episode != null }.episode?.id)
            assertFalse(kit.controller.resume(null))
        } finally {
            kit.close()
        }

        val watchedKit = Kit(episodes = listOf(testEpisode(1, true), testEpisode(2, true)))
        try {
            watchedKit.controller.updateCatalog(watchedKit.episodes, canWriteWatched = false)
            assertFalse(watchedKit.controller.resume(1))
            assertNull(watchedKit.controller.state.value.episode)
            assertTrue(watchedKit.loads.isEmpty())
        } finally {
            watchedKit.close()
        }
    }

    @Test
    fun `navigation moves between catalog neighbours and close resets the session`() {
        val catalog = listOf(testEpisode(1), testEpisode(2), testEpisode(3))
        val kit = Kit(episodes = catalog)
        try {
            kit.ask = { false }
            kit.controller.updateCatalog(catalog, canWriteWatched = false)
            kit.controller.open(testEpisode(2), kit.sources, 0)
            val middle = kit.await { it.episode?.id == 2 && !it.movingEpisode }
            assertTrue(middle.canPrevious)
            assertTrue(middle.canNext)

            kit.controller.requestExit(PlaybackExit.Next)
            val next = kit.await { it.episode?.id == 3 && it.sources.isNotEmpty() }
            assertFalse(next.canNext)

            kit.controller.requestExit(PlaybackExit.Next)
            kit.settle()
            assertEquals(3, kit.controller.state.value.episode?.id)

            kit.controller.requestExit(PlaybackExit.Previous)
            kit.await { it.episode?.id == 2 }
            assertEquals(2, kit.controller.state.value.episode?.id)

            kit.controller.requestExit(PlaybackExit.Close)
            val closed = kit.await { it.episode == null }
            assertEquals(PlaybackPhase.Idle, closed.phase)
            assertTrue(closed.sources.isEmpty())
            assertFalse(closed.canPrevious)
            assertFalse(closed.canNext)
        } finally {
            kit.close()
        }
    }

    @Test
    fun `catalog updates refresh watched state without dropping the open episode`() {
        val catalog = listOf(testEpisode(1, false), testEpisode(2, false))
        val kit = Kit(episodes = catalog)
        try {
            kit.controller.updateCatalog(catalog, canWriteWatched = true)
            kit.controller.open(testEpisode(1), kit.sources, 0)
            kit.await { it.episode?.id == 1 && !it.movingEpisode }
            assertTrue(kit.controller.state.value.canMarkWatched)

            kit.controller.updateCatalog(listOf(testEpisode(1, true), testEpisode(2)), true)
            assertEquals(true, kit.controller.state.value.episode?.watched)

            kit.controller.updateCatalog(emptyList(), true)
            val state = kit.controller.state.value
            assertEquals(1, state.episode?.id)
            assertNull(state.episode?.watched)
            assertFalse(state.canPrevious)
            assertFalse(state.canNext)
        } finally {
            kit.close()
        }
    }

    // endregion

    // region watched write

    @Test
    fun `mark watched is blocked when ineligible`() {
        val kit = Kit()
        try {
            kit.controller.updateCatalog(listOf(testEpisode(1, false)), canWriteWatched = false)
            kit.openEpisode()
            kit.await { it.selectedIndex != null && !it.movingEpisode }
            assertFalse(kit.controller.state.value.canMarkWatched)
            kit.controller.markWatched()
            kit.settle()
            assertTrue(kit.writes.isEmpty())
            assertEquals(PlaybackWatchStatus.Idle, kit.controller.state.value.watchStatus)
        } finally {
            kit.close()
        }

        val watchedKit = Kit()
        try {
            watchedKit.controller.updateCatalog(listOf(testEpisode(1, true)), canWriteWatched = true)
            watchedKit.openEpisode(testEpisode(1, true))
            watchedKit.await { it.selectedIndex != null && !it.movingEpisode }
            assertTrue(watchedKit.controller.state.value.canMarkWatched)
            watchedKit.controller.markWatched()
            watchedKit.settle()
            assertTrue(watchedKit.writes.isEmpty())
        } finally {
            watchedKit.close()
        }

        val unknownKit = Kit()
        try {
            unknownKit.controller.updateCatalog(listOf(testEpisode(1, null)), canWriteWatched = true)
            unknownKit.openEpisode(testEpisode(1, null))
            unknownKit.await { it.selectedIndex != null && !it.movingEpisode }
            // Unknown watch state is not eligible: the controller cannot decide what to write.
            assertFalse(unknownKit.controller.state.value.canMarkWatched)
            unknownKit.controller.markWatched()
            unknownKit.settle()
            assertTrue(unknownKit.writes.isEmpty())
        } finally {
            unknownKit.close()
        }
    }

    @Test
    fun `successful write marks the episode and lets resume skip it`() {
        val catalog = listOf(testEpisode(1, false), testEpisode(2, false))
        val kit = Kit(episodes = catalog)
        try {
            kit.ask = { false }
            kit.controller.updateCatalog(catalog, canWriteWatched = true)
            kit.controller.open(testEpisode(1), kit.sources, 0)
            kit.await { it.episode?.id == 1 && !it.movingEpisode }

            kit.controller.markWatched()
            val saved = kit.await { it.watchStatus is PlaybackWatchStatus.Saved }
            assertEquals(true, saved.episode?.watched)
            assertEquals(listOf(1), kit.writes.toList())

            kit.controller.requestExit(PlaybackExit.Close)
            kit.await { it.episode == null }
            assertTrue(kit.controller.resume(null))
            val resumed = kit.await { it.episode?.id == 2 && it.sources.isNotEmpty() }
            assertEquals(2, resumed.episode?.id)
        } finally {
            kit.close()
        }
    }

    @Test
    fun `failed write reports an error and keeps the episode unwatched`() {
        val kit = Kit()
        try {
            kit.writeResult = { false }
            kit.controller.updateCatalog(listOf(testEpisode(1, false)), canWriteWatched = true)
            kit.controller.open(testEpisode(1), kit.sources, 0)
            kit.await { it.episode?.id == 1 && !it.movingEpisode }

            kit.controller.markWatched()
            val failed = kit.await { it.watchStatus is PlaybackWatchStatus.Error }
            assertEquals(
                "Nie potwierdzono zapisu na Shinden. Odśwież listę przed ponowieniem.",
                (failed.watchStatus as PlaybackWatchStatus.Error).message
            )
            assertEquals(false, failed.episode?.watched)
        } finally {
            kit.close()
        }
    }

    @Test
    fun `write exception is converted into an error status`() {
        val kit = Kit()
        try {
            kit.writeResult = { throw IOException("offline") }
            kit.controller.updateCatalog(listOf(testEpisode(1, false)), canWriteWatched = true)
            kit.controller.open(testEpisode(1), kit.sources, 0)
            kit.await { it.episode?.id == 1 && !it.movingEpisode }

            kit.controller.markWatched()
            val failed = kit.await { it.watchStatus is PlaybackWatchStatus.Error }
            assertEquals(false, failed.episode?.watched)
        } finally {
            kit.close()
        }
    }

    @Test
    fun `watch result for a superseded episode is dropped`() {
        val catalog = listOf(testEpisode(1, false), testEpisode(2, false))
        val kit = Kit(episodes = catalog)
        try {
            val gate = CompletableDeferred<Unit>()
            kit.writeResult = {
                gate.await()
                true
            }
            kit.controller.updateCatalog(catalog, canWriteWatched = true)
            kit.controller.open(testEpisode(1), kit.sources, 0)
            kit.await { it.episode?.id == 1 && !it.movingEpisode }

            kit.controller.markWatched()
            assertEquals(PlaybackWatchStatus.Saving, kit.controller.state.value.watchStatus)
            kit.await { kit.writes.size == 1 }

            kit.openEpisode(testEpisode(2))
            kit.await { it.episode?.id == 2 && it.sources.isNotEmpty() }
            gate.complete(Unit)
            kit.settle()

            val state = kit.controller.state.value
            assertEquals(2, state.episode?.id)
            assertEquals(PlaybackWatchStatus.Idle, state.watchStatus)
            assertEquals(false, state.episode?.watched)
        } finally {
            kit.close()
        }
    }

    @Test
    fun `exit confirmation asks only when the episode is unwatched and writable`() {
        val catalog = listOf(testEpisode(1, false), testEpisode(2, false))
        val kit = Kit(episodes = catalog)
        try {
            kit.controller.updateCatalog(catalog, canWriteWatched = true)
            kit.controller.open(testEpisode(1), kit.sources, 0)
            kit.await { it.episode?.id == 1 && !it.movingEpisode }

            kit.controller.requestExit(PlaybackExit.Close)
            assertEquals(PlaybackExit.Close, kit.controller.state.value.confirmation)
            assertEquals(1, kit.controller.state.value.episode?.id)
            assertTrue(kit.writes.isEmpty())

            kit.controller.answerConfirmation(null)
            assertNull(kit.controller.state.value.confirmation)
            assertEquals(1, kit.controller.state.value.episode?.id)

            kit.controller.requestExit(PlaybackExit.Close)
            assertEquals(PlaybackExit.Close, kit.controller.state.value.confirmation)
            kit.controller.answerConfirmation(false)
            val closed = kit.await { it.episode == null }
            assertEquals(PlaybackPhase.Idle, closed.phase)
            assertTrue(kit.writes.isEmpty())
        } finally {
            kit.close()
        }
    }

    @Test
    fun `confirmation saves first and then navigates once`() {
        val catalog = listOf(testEpisode(1, false), testEpisode(2, false))
        val kit = Kit(episodes = catalog)
        try {
            val gate = CompletableDeferred<Unit>()
            kit.writeResult = {
                gate.await()
                true
            }
            kit.controller.updateCatalog(catalog, canWriteWatched = true)
            kit.controller.open(testEpisode(1), kit.sources, 0)
            kit.await { it.episode?.id == 1 && !it.movingEpisode }

            kit.controller.requestExit(PlaybackExit.Next)
            assertEquals(PlaybackExit.Next, kit.controller.state.value.confirmation)
            kit.controller.answerConfirmation(true)
            assertEquals(PlaybackWatchStatus.Saving, kit.controller.state.value.watchStatus)
            assertEquals(PlaybackExit.Next, kit.controller.state.value.confirmation)

            kit.controller.answerConfirmation(true)
            assertEquals(PlaybackExit.Next, kit.controller.state.value.confirmation)

            gate.complete(Unit)
            val next = kit.await { it.episode?.id == 2 }
            assertEquals(2, next.episode?.id)
            assertNull(next.confirmation)
            assertEquals(listOf(1), kit.writes.toList())
        } finally {
            kit.close()
        }
    }

    @Test
    fun `exit while metadata is loading or failed never asks about watched state`() {
        val loading = Kit()
        try {
            loading.controller.updateCatalog(listOf(testEpisode(1, false)), canWriteWatched = true)
            val gate = CompletableDeferred<Unit>()
            loading.loadBehaviour = { _, _ ->
                gate.await()
                listOf(testSource("A"))
            }
            loading.controller.open(testEpisode(1))
            val state = loading.await { it.movingEpisode }
            assertTrue(state.canMarkWatched)
            assertNull(state.selectedIndex)

            loading.controller.requestExit(PlaybackExit.Close)
            assertNull(loading.controller.state.value.confirmation)
            val closed = loading.await { it.episode == null }
            assertEquals(PlaybackPhase.Idle, closed.phase)

            gate.complete(Unit)
            loading.settle()
            assertTrue(loading.writes.isEmpty())
            assertTrue(loading.opened.isEmpty())
        } finally {
            loading.close()
        }

        val broken = Kit()
        try {
            broken.controller.updateCatalog(listOf(testEpisode(1, false)), canWriteWatched = true)
            broken.loadBehaviour = { _, _ -> throw IOException("no metadata") }
            broken.controller.open(testEpisode(1))
            val error = broken.await { it.phase is PlaybackPhase.Error }
            assertTrue(error.canMarkWatched)
            assertNull(error.selectedIndex)

            broken.controller.requestExit(PlaybackExit.Close)
            assertNull(broken.controller.state.value.confirmation)
            val closed = broken.await { it.episode == null }
            assertEquals(PlaybackPhase.Idle, closed.phase)
            assertTrue(broken.writes.isEmpty())
        } finally {
            broken.close()
        }
    }

    @Test
    fun `no confirmation is raised when settings do not ask`() {
        val catalog = listOf(testEpisode(1, false), testEpisode(2, false))
        val kit = Kit(episodes = catalog)
        try {
            kit.ask = { false }
            kit.controller.updateCatalog(catalog, canWriteWatched = true)
            kit.controller.open(testEpisode(1), kit.sources, 0)
            kit.await { it.episode?.id == 1 && !it.movingEpisode }

            kit.controller.requestExit(PlaybackExit.Close)
            val closed = kit.await { it.episode == null }
            assertEquals(PlaybackPhase.Idle, closed.phase)
            assertTrue(kit.writes.isEmpty())
        } finally {
            kit.close()
        }
    }

    // endregion

    // region ready / confirmed hosting

    @Test
    fun `ready without playing evidence does not confirm the hosting`() {
        val kit = Kit()
        try {
            kit.preferred = "A"
            kit.openEpisode()
            val loading = kit.await { it.selectedIndex == 0 }
            assertEquals("A", loading.preferredService)

            kit.preferred = "B"
            kit.controller.onWebEvent(loading.requestId, PlaybackWebEvent.Ready(playing = null))
            val unknown = kit.await { it.phase is PlaybackPhase.Ready }
            assertEquals(PlaybackPhase.Ready(null), unknown.phase)
            assertTrue(kit.confirmed.isEmpty())
            // No playing evidence: the preferred hosting is not refreshed either.
            assertEquals("A", unknown.preferredService)

            kit.controller.onWebEvent(loading.requestId, PlaybackWebEvent.Ready(playing = false))
            val paused = kit.await { it.phase == PlaybackPhase.Ready(false) }
            assertTrue(kit.confirmed.isEmpty())
            assertEquals("A", paused.preferredService)

            kit.controller.onWebEvent(loading.requestId, PlaybackWebEvent.Ready(playing = true))
            val playing = kit.await { it.phase == PlaybackPhase.Ready(true) }
            assertEquals(listOf("A"), kit.confirmed.toList())
            assertEquals("B", playing.preferredService)
            assertNull(playing.notice)
        } finally {
            kit.close()
        }
    }

    @Test
    fun `hosting is confirmed once per request and again after a source change`() {
        val kit = Kit()
        try {
            kit.preferred = "A"
            kit.openEpisode()
            val first = kit.await { it.selectedIndex == 0 }
            kit.controller.onWebEvent(first.requestId, PlaybackWebEvent.Ready(playing = true))
            kit.await { it.phase is PlaybackPhase.Ready }
            assertEquals(listOf("A"), kit.confirmed.toList())

            kit.preferred = "B"
            kit.controller.onWebEvent(first.requestId, PlaybackWebEvent.Ready(playing = true))
            kit.settle()
            assertEquals(1, kit.confirmed.size)
            assertEquals("A", kit.controller.state.value.preferredService)

            kit.controller.select(1)
            val second = kit.await { it.selectedIndex == 1 }
            kit.controller.onWebEvent(second.requestId, PlaybackWebEvent.Ready(playing = true))
            kit.await { it.preferredService == "B" }
            assertEquals(listOf("A", "B"), kit.confirmed.toList())
        } finally {
            kit.close()
        }
    }

    @Test
    fun `ready is ignored until a source is selected`() {
        val kit = Kit()
        try {
            val gate = CompletableDeferred<Unit>()
            kit.loadBehaviour = { _, _ ->
                gate.await()
                listOf(testSource("A"))
            }
            kit.controller.open(testEpisode(1))
            val loading = kit.await { it.movingEpisode }
            assertNull(loading.selectedIndex)

            kit.controller.onWebEvent(loading.requestId, PlaybackWebEvent.Ready(playing = true))
            kit.settle()
            assertEquals(PlaybackPhase.LoadingPage(), kit.controller.state.value.phase)
            assertTrue(kit.confirmed.isEmpty())

            gate.complete(Unit)
            kit.await { it.sources.isNotEmpty() }
        } finally {
            kit.close()
        }
    }

    @Test
    fun `events after dispose are ignored`() {
        val kit = Kit()
        try {
            kit.openEpisode()
            val loading = kit.await { it.selectedIndex == 0 }
            kit.controller.dispose()
            kit.controller.onWebEvent(loading.requestId, PlaybackWebEvent.Ready(playing = true))
            kit.controller.select(1)
            kit.controller.markWatched()
            kit.controller.requestExit(PlaybackExit.Close)
            assertFalse(kit.controller.resume(null))
            kit.settle()
            assertTrue(kit.confirmed.isEmpty())
            assertTrue(kit.writes.isEmpty())
            assertNull(kit.controller.state.value.episode)
        } finally {
            kit.close()
        }
    }

    // endregion
}

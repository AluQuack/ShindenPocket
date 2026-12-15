package com.example.shindenpocket.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel

/**
 * Session-scoped cache for episode source metadata (no video, no WebView).
 *
 * Holds at most [maxEntries] completed results for [ttlNanos] and shares one
 * in-flight request per episode/user, so parallel UI and prefetch calls hit the
 * network once. Results are only stored while the cache generation they were
 * started in is still current, which drops results that finish after
 * [clear]/[cancelPending].
 */
internal class PlaybackSourceCache(
    private val fetch: suspend (String, Int, Int, Int) -> List<EpisodeSource> = EpisodeSourcesApi::fetch,
    private val ttlNanos: Long = DEFAULT_TTL_NANOS,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val clock: () -> Long = System::nanoTime,
    scope: CoroutineScope? = null
) : AutoCloseable {

    // A caller-provided scope is never cancelled by close(); only the default one is owned.
    private val ownScope = scope ?: CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val ownsScope = scope == null

    // Plain lock: every critical section is short and non-suspending, so close()/clear()
    // can stay non-suspend while load() still suspends only on fetch/await.
    private val lock = Any()
    private val entries = LinkedHashMap<Key, Entry>()
    private val inflight = HashMap<Key, Deferred<List<EpisodeSource>>>()
    private var generation = 0L

    suspend fun load(
        url: String,
        titleId: Int,
        episodeId: Int,
        userId: Int,
        force: Boolean = false
    ): List<EpisodeSource> {
        val key = Key(titleId, episodeId, userId)
        val request = synchronized(lock) {
            if (!force) {
                val cached = entries[key]
                if (cached != null) {
                    if (clock() - cached.storedAtNanos <= ttlNanos) {
                        entries.remove(key)
                        entries[key] = cached // LRU touch
                        return cached.sources
                    }
                    entries.remove(key)
                }
            }
            inflight[key]?.takeIf { !it.isCancelled }?.let { return@synchronized it }
            inflight.remove(key)
            val gen = generation
            var self: Deferred<List<EpisodeSource>>? = null
            val deferred = ownScope.async(start = CoroutineStart.LAZY) {
                try {
                    val sources = fetch(url, titleId, episodeId, userId)
                    synchronized(lock) {
                        if (gen == generation) {
                            entries.remove(key)
                            entries[key] = Entry(sources, clock())
                            while (entries.size > maxEntries) {
                                entries.remove(entries.keys.first())
                            }
                        }
                    }
                    sources
                } finally {
                    synchronized(lock) { if (inflight[key] === self) inflight.remove(key) }
                }
            }
            self = deferred
            inflight[key] = deferred
            deferred.start()
            deferred
        }
        return request.await()
    }

    /** Drops cached results and cancels in-flight requests; their results are never stored. */
    fun clear() {
        val cancelled = synchronized(lock) {
            generation++
            entries.clear()
            inflight.values.toList().also { inflight.clear() }
        }
        cancelled.forEach { it.cancel() }
    }

    /** Cancels in-flight requests but keeps completed entries (recreate the instance safely). */
    fun cancelPending() {
        val cancelled = synchronized(lock) {
            generation++
            inflight.values.toList().also { inflight.clear() }
        }
        cancelled.forEach { it.cancel() }
    }

    override fun close() {
        clear()
        if (ownsScope) ownScope.cancel()
    }

    private data class Key(val titleId: Int, val episodeId: Int, val userId: Int)

    private class Entry(val sources: List<EpisodeSource>, val storedAtNanos: Long)

    companion object {
        const val DEFAULT_TTL_NANOS: Long = 2 * 60 * 1_000_000_000L
        const val DEFAULT_MAX_ENTRIES: Int = 24
    }
}

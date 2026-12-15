package com.example.shindenpocket.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackSourceCacheTest {

    private val url = "https://shinden.pl/e/1/2"

    private fun source(name: String) = EpisodeSource(
        service = name,
        quality = null,
        languages = emptyList(),
        addedAt = null
    )

    @Test
    fun `caches result within ttl`() = runBlocking {
        var calls = 0
        val cache = PlaybackSourceCache(fetch = { _, _, _, _ ->
            calls++
            listOf(source("call$calls"))
        })
        try {
            assertEquals("call1", cache.load(url, 1, 2, 3).single().service)
            assertEquals("call1", cache.load(url, 1, 2, 3).single().service)
            assertEquals(1, calls)
        } finally {
            cache.close()
        }
    }

    @Test
    fun `refetches after ttl expires`() = runBlocking {
        var now = 0L
        var calls = 0
        val cache = PlaybackSourceCache(
            fetch = { _, _, _, _ -> calls++; listOf(source("call$calls")) },
            ttlNanos = 100,
            clock = { now }
        )
        try {
            cache.load(url, 1, 2, 3)
            now = 100
            cache.load(url, 1, 2, 3)
            assertEquals(1, calls)
            now = 101
            assertEquals("call2", cache.load(url, 1, 2, 3).single().service)
            assertEquals(2, calls)
        } finally {
            cache.close()
        }
    }

    @Test
    fun `dedups parallel loads of the same episode`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        var calls = 0
        val cache = PlaybackSourceCache(fetch = { _, _, _, _ ->
            calls++
            started.complete(Unit)
            gate.await()
            listOf(source("call$calls"))
        })
        val scope = CoroutineScope(Dispatchers.Default)
        try {
            val first = scope.async { cache.load(url, 1, 2, 3) }
            started.await()
            val second = scope.async { cache.load(url, 1, 2, 3) }
            gate.complete(Unit)
            assertEquals("call1", first.await().single().service)
            assertEquals("call1", second.await().single().service)
            assertEquals(1, calls)
        } finally {
            cache.close()
        }
    }

    @Test
    fun `evicts least recently used entry beyond capacity`() = runBlocking {
        var calls = 0
        val cache = PlaybackSourceCache(
            fetch = { _, _, _, _ -> calls++; listOf(source("call$calls")) },
            maxEntries = 2
        )
        try {
            cache.load(url, 1, 2, 3)
            cache.load(url, 4, 5, 3)
            cache.load(url, 1, 2, 3) // touch: entry 4/5 is now oldest
            cache.load(url, 6, 7, 3) // evicts 4/5
            assertEquals(3, calls)
            cache.load(url, 1, 2, 3)
            assertEquals(3, calls)
            cache.load(url, 4, 5, 3)
            assertEquals(4, calls)
        } finally {
            cache.close()
        }
    }

    @Test
    fun `keeps separate instances and separate users isolated`() = runBlocking {
        var calls = 0
        val first = PlaybackSourceCache(fetch = { _, _, _, _ -> calls++; listOf(source("call$calls")) })
        val second = PlaybackSourceCache(fetch = { _, _, _, _ -> calls++; listOf(source("call$calls")) })
        try {
            first.load(url, 1, 2, 3)
            first.load(url, 1, 2, 4) // same episode, other session
            second.load(url, 1, 2, 3)
            assertEquals(3, calls)
        } finally {
            first.close()
            second.close()
        }
    }

    @Test
    fun `force bypasses fresh cache`() = runBlocking {
        var calls = 0
        val cache = PlaybackSourceCache(fetch = { _, _, _, _ -> calls++; listOf(source("call$calls")) })
        try {
            cache.load(url, 1, 2, 3)
            assertEquals("call2", cache.load(url, 1, 2, 3, force = true).single().service)
            assertEquals(2, calls)
        } finally {
            cache.close()
        }
    }

    @Test
    fun `clear invalidates completed entries`() = runBlocking {
        var calls = 0
        val cache = PlaybackSourceCache(fetch = { _, _, _, _ -> calls++; listOf(source("call$calls")) })
        try {
            cache.load(url, 1, 2, 3)
            cache.clear()
            assertEquals("call2", cache.load(url, 1, 2, 3).single().service)
            assertEquals(2, calls)
        } finally {
            cache.close()
        }
    }

    @Test
    fun `cancelPending keeps completed entries`() = runBlocking {
        var calls = 0
        val cache = PlaybackSourceCache(fetch = { _, _, _, _ -> calls++; listOf(source("call$calls")) })
        try {
            cache.load(url, 1, 2, 3)
            cache.cancelPending()
            assertEquals("call1", cache.load(url, 1, 2, 3).single().service)
            assertEquals(1, calls)
        } finally {
            cache.close()
        }
    }

    @Test
    fun `clear cancels inflight load and drops its stale result`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        var calls = 0
        val cache = PlaybackSourceCache(fetch = { _, _, _, _ ->
            calls++
            started.complete(Unit)
            gate.await()
            listOf(source("call$calls"))
        })
        val scope = CoroutineScope(Dispatchers.Default)
        try {
            val pending = scope.async { runCatching { cache.load(url, 1, 2, 3) } }
            started.await()
            cache.clear()
            gate.complete(Unit)
            assertTrue(pending.await().isFailure)
            assertEquals(1, calls)

            // The cancelled request must not have populated the cache.
            assertEquals("call2", cache.load(url, 1, 2, 3).single().service)
            assertEquals(2, calls)
        } finally {
            cache.close()
        }
    }
}

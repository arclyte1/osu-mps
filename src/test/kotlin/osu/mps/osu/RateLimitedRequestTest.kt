package osu.mps.osu

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withTimeout
import osu.mps.core.ratelimiter.PriorityRateLimiter
import osu.mps.core.ratelimiter.RequestPriority
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RateLimitedRequestTest {
    @Test
    fun `retry after accepts dates and seconds and falls back on missing headers`() {
        assertEquals(12_000L, retryDelayMs("12"))
        assertEquals(12_000L, retryDelayMs("Thu, 01 Jan 1970 00:00:12 GMT", 0))
        assertEquals(5_000L, retryDelayMs(null))
        assertEquals(5_000L, retryDelayMs("invalid"))
    }

    @Test
    fun `a cooldown extends an existing wait and cannot be shortened`() = runBlocking {
        val limiter = PriorityRateLimiter(40)
        limiter.acquire()
        val pending = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { limiter.acquire() }
        val start = System.nanoTime()
        limiter.pauseFor(150)
        limiter.pauseFor(1)
        withTimeout(2000) { pending.await() }
        assertTrue(System.nanoTime() - start >= 140_000_000L)
    }

    @Test
    fun `independent limiters pace concurrent requests separately`() = runBlocking {
        val limiters = listOf(PriorityRateLimiter(40), PriorityRateLimiter(40))
        val start = System.nanoTime()
        val calls = (0 until 12).map { index ->
            async {
                val endpoint = index % 2
                limiters[endpoint].acquire()
                endpoint to System.nanoTime()
            }
        }.awaitAll()
        for (endpoint in 0..1) {
            val times = calls.filter { it.first == endpoint }.map { it.second }.sorted()
            assertEquals(6, times.size)
            assertTrue(times.zipWithNext().all { (a, b) -> b - a >= 30_000_000L })
        }
        val elapsedMs = (System.nanoTime() - start) / 1_000_000
        assertTrue(elapsedMs < 1_000, "Independent queues took $elapsedMs ms")
    }

    @Test
    fun `waiting for rate limit does not consume request timeout`() = runBlocking {
        val limiter = PriorityRateLimiter(300)
        limiter.acquire()
        val result = rateLimitedRequest(limiter, RequestPriority.Normal) {
            withTimeout(100) { "ok" }
        }
        assertEquals("ok", result)
    }
}

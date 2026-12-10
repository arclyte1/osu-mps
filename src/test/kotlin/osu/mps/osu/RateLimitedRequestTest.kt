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

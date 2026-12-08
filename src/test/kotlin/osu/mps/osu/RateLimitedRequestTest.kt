package osu.mps.osu

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import osu.mps.core.ratelimiter.PriorityRateLimiter
import osu.mps.core.ratelimiter.RequestPriority
import kotlin.test.Test
import kotlin.test.assertEquals

class RateLimitedRequestTest {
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

package osu.mps.osu.jobs

import kotlin.test.Test
import kotlin.test.assertEquals

class MatchesSyncSchedulerTest {
    @Test
    fun `uses saved scan position even if later matches were private`() {
        assertEquals(151L, nextStableMatchId(151L, 100) { error("START_MATCH_ID should not be needed") })
    }

    @Test
    fun `initializes from existing data or configured start`() {
        assertEquals(101L, nextStableMatchId(null, 100) { error("START_MATCH_ID should not be needed") })
        assertEquals(123L, nextStableMatchId(null, 0) { 123 })
        assertEquals(Int.MAX_VALUE.toLong() + 1, nextStableMatchId(null, Int.MAX_VALUE) { 1 })
    }
}

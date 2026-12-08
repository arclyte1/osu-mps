package osu.mps.data

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LazerSnapshotDecisionTest {
    @Test
    fun `only an inactive room with a reached end time has a finished snapshot`() {
        val now = Instant.parse("2026-01-01T12:00:00Z")
        assertFalse(isFinishedRoomSnapshot(active = true, endsAt = null, now = now))
        assertFalse(isFinishedRoomSnapshot(active = true, endsAt = now.minusSeconds(1), now = now))
        assertFalse(isFinishedRoomSnapshot(active = false, endsAt = null, now = now))
        assertFalse(isFinishedRoomSnapshot(active = false, endsAt = now.plusSeconds(1), now = now))
        assertTrue(isFinishedRoomSnapshot(active = false, endsAt = now, now = now))
        assertTrue(isFinishedRoomSnapshot(active = false, endsAt = now.minusSeconds(1), now = now))
    }
}

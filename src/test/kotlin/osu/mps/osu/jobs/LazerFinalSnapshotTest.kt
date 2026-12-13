package osu.mps.osu.jobs

import osu.mps.data.LazerRoomParserQueueDto
import osu.mps.osu.parser.LazerRoomParser
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LazerFinalSnapshotTest {
    @Test
    fun `only finished rooms caught up on events need a final snapshot`() {
        val body = checkNotNull(javaClass.getResource("/osu/lazer-room-events.json")).readText()
        val parsed = LazerRoomParser(1).parse(body, 100, 0)
        val now = Instant.parse("2026-12-13T12:00:00Z")
        val ended = parsed.copy(room = parsed.room.copy(active = false, endsAt = now.minusSeconds(1).toString()))
        val entry = LazerRoomParserQueueDto(100, Instant.EPOCH.toString(), "ongoing", 0, null, null)
        assertTrue(needsFinalSnapshot(entry, ended, now))
        assertFalse(needsFinalSnapshot(entry, ended.copy(room = ended.room.copy(active = true)), now))
        assertFalse(needsFinalSnapshot(entry, ended.copy(room = ended.room.copy(endsAt = null)), now))
        assertFalse(needsFinalSnapshot(entry, ended.copy(room = ended.room.copy(endsAt = now.plusSeconds(1).toString())), now))
        assertFalse(needsFinalSnapshot(entry, ended.copy(room = ended.room.copy(lastEventId = ended.room.lastEventId + 1)), now))
        assertTrue(needsFinalSnapshot(entry.copy(lastParsedEventId = ended.room.lastEventId), ended.copy(lastEventId = null), now))
        val abort = ended.events.single().copy(eventType = "game_aborted", createdAt = now.minusSeconds(539).toString())
        assertFalse(needsFinalSnapshot(entry, ended.copy(events = listOf(abort)), now))
        assertTrue(needsFinalSnapshot(entry, ended.copy(events = listOf(abort.copy(createdAt = now.minusSeconds(540).toString()))), now))
    }
}

package osu.mps.osu

import osu.mps.data.LazerRoomMaxIds
import osu.mps.osu.jobs.isValidRoomUpperBound
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LazerRoomUpperBoundTest {
    @Test
    fun `parse first room id from realtime list`() {
        assertEquals(5_200_000_000L, parseLastRealtimeRoomId("""[{"id":5200000000},{"id":9}]"""))
        assertNull(parseLastRealtimeRoomId("[]"))
        assertNull(parseLastRealtimeRoomId("""[{"id":null}]"""))
        assertNull(parseLastRealtimeRoomId("""[{"id":"123"}]"""))
        assertNull(parseLastRealtimeRoomId("""[{"id":0}]"""))
    }

    @Test
    fun `upper bound must not be lower than either stored maximum`() {
        assertTrue(isValidRoomUpperBound(100, LazerRoomMaxIds(null, null)))
        assertTrue(isValidRoomUpperBound(100, LazerRoomMaxIds(100, 90)))
        assertTrue(isValidRoomUpperBound(100, LazerRoomMaxIds(90, 100)))
        assertFalse(isValidRoomUpperBound(99, LazerRoomMaxIds(100, 90)))
        assertFalse(isValidRoomUpperBound(99, LazerRoomMaxIds(90, 100)))
        assertFalse(isValidRoomUpperBound(99, LazerRoomMaxIds(null, 100)))
    }
}

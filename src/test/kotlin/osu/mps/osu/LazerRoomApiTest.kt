package osu.mps.osu

import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Optional live API check. Credentials are read from environment and never persisted. */
class LazerRoomApiTest {
    @Test
    fun `load realtime room with public client credentials`() = runBlocking {
        val clientId = System.getenv("OSU_MPS_TEST_OSU_ID")
        val clientSecret = System.getenv("OSU_MPS_TEST_OSU_SECRET")
        assumeTrue("Set OSU_MPS_TEST_OSU_ID and OSU_MPS_TEST_OSU_SECRET for live API tests", clientId != null && clientSecret != null)
        val api = OsuApiService(clientId!!, clientSecret!!)
        val latest = api.getLastRealtimeRoomId() ?: error("Empty realtime room list")
        assertTrue(latest > 0)
        val current = api.getLazerRoomEvents(latest, 0, 1)
        val currentPage = assertIs<GetLazerRoomResult.Success>(current, (current as? GetLazerRoomResult.Failure)?.reason)
        val snapshot = api.getLazerRoomSnapshot(currentPage.page.room)
        assertIs<GetLazerSnapshotResult.Success>(snapshot, (snapshot as? GetLazerSnapshotResult.Failure)?.reason)
        val result = api.getLazerRoomEvents(5169194, 0, 1)
        val success = assertIs<GetLazerRoomResult.Success>(result, (result as? GetLazerRoomResult.Failure)?.reason)
        assertTrue(success.page.events.isNotEmpty())
        val endedSnapshot = api.getLazerRoomSnapshot(success.page.room)
        assertIs<GetLazerSnapshotResult.Success>(endedSnapshot, (endedSnapshot as? GetLazerSnapshotResult.Failure)?.reason)
        val rankedResult = api.getLazerRoomEvents(5191033, 0, 1)
        val ranked = assertIs<GetLazerRoomResult.Success>(rankedResult, (rankedResult as? GetLazerRoomResult.Failure)?.reason)
        val rankedSnapshot = api.getLazerRoomSnapshot(ranked.page.room)
        assertIs<GetLazerSnapshotResult.Success>(rankedSnapshot, (rankedSnapshot as? GetLazerSnapshotResult.Failure)?.reason)
        assertIs<GetLazerRoomResult.NotRealtime>(api.getLazerRoomEvents(5116947, 0, 1))
        assertIs<GetLazerRoomResult.NotFound>(api.getLazerRoomEvents(0, 0, 1))
        Unit
    }
}

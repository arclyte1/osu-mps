package osu.mps.data

import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.Assume.assumeTrue
import osu.mps.osu.OsuApiService
import osu.mps.osu.jobs.LazerAvailableWork
import osu.mps.osu.jobs.LazerRoomsSyncWorker
import osu.mps.osu.jobs.StableAvailableWork
import osu.mps.osu.jobs.StableMatchesSyncWorker
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SharedSchedulerPlanningPostgresTest {
    @Test
    fun `task creation reserves IDs without executing requests and avoids in-flight rooms`() {
        val url = System.getenv("OSU_MPS_TEST_JDBC_URL")
        assumeTrue("Set OSU_MPS_TEST_JDBC_URL to run PostgreSQL integration tests", url != null)
        val db = Database.connect(url!!, driver = "org.postgresql.Driver",
            user = System.getenv("OSU_MPS_TEST_DB_USER") ?: "postgres", password = System.getenv("OSU_MPS_TEST_DB_PASSWORD") ?: "")
        val schema = "scheduler_test_" + UUID.randomUUID().toString().replace("-", "")
        transaction(db) {
            try {
                exec("CREATE SCHEMA \"$schema\"")
                exec("SET search_path TO \"$schema\", public")
                StableMatchParserQueueStatusEnumDdl.createStatement().forEach { exec(it) }
                SchemaUtils.create(StableMatchParserQueueTable, StableMatchScanStateTable, LazerRoomParserQueueTable, LazerRoomScanStateTable)
                val api = OsuApiService("test", "test")
                val matches = StableMatchParserQueueRepository()
                val stable = StableMatchesSyncWorker(StableMatchRepository(1), StableGameRepository(), StableScoreRepository(),
                    StableEventRepository(), PlayerRepository(), CountryRepository(), BeatmapsetRepository(), BeatmapRepository(),
                    matches, StableMatchTitleChangeRepository(), api)
                matches.reserve(100, 102)
                val before = Instant.now().plusSeconds(10)
                val stableTasks = stable.createTasks(StableAvailableWork(200, 300, before, 3, 101), 6)
                assertEquals(6, stableTasks.size)
                assertEquals(3, stableTasks.count { it is StableMatchesSyncWorker.LoadMatchTask.Update })
                assertEquals(3, stableTasks.count { it is StableMatchesSyncWorker.LoadMatchTask.New })
                assertEquals(203L, matches.nextMatchId())
                assertEquals(6, stable.inFlightCount)

                // One-slot allocations must alternate between old queue entries and new IDs.
                val singleSlotWorker = StableMatchesSyncWorker(StableMatchRepository(1), StableGameRepository(), StableScoreRepository(),
                    StableEventRepository(), PlayerRepository(), CountryRepository(), BeatmapsetRepository(), BeatmapRepository(),
                    matches, StableMatchTitleChangeRepository(), api)
                val firstSingle = singleSlotWorker.createTasks(StableAvailableWork(300, 1000, before, 3, 701), 1)
                assertTrue(firstSingle.single() is StableMatchesSyncWorker.LoadMatchTask.Update)
                val secondSingle = singleSlotWorker.createTasks(StableAvailableWork(300, 1000, before, 3, 701), 1)
                assertTrue(secondSingle.single() is StableMatchesSyncWorker.LoadMatchTask.New)
                val thirdSingle = singleSlotWorker.createTasks(StableAvailableWork(301, 1000, before, 3, 700), 1)
                assertTrue(thirdSingle.single() is StableMatchesSyncWorker.LoadMatchTask.Update)

                val rooms = LazerSyncRepository(PlayerRepository(), CountryRepository(), BeatmapRepository(), BeatmapsetRepository())
                val lazer = LazerRoomsSyncWorker(LazerRoomProgressRepository(), rooms, api, 1)
                rooms.reserve(900, 902)
                val first = lazer.createTasks(LazerAvailableWork(1000, 1100, before, before, 3, 101), 6)
                assertEquals(6, first.size)
                assertEquals(1003L, rooms.nextRoomId())
                val second = lazer.createTasks(LazerAvailableWork(1003, 1100, before, before, 0, 98), 6)
                assertEquals(6, second.size)
                assertTrue(first.map { it.roomId }.intersect(second.map { it.roomId }.toSet()).isEmpty())
                assertEquals(12, lazer.inFlightCount)
                assertEquals(1009L, rooms.nextRoomId())
            } finally {
                rollback()
                exec("DROP SCHEMA IF EXISTS \"$schema\" CASCADE")
                commit()
            }
        }
    }
}

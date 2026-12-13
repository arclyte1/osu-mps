package osu.mps.data

import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.update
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
    fun `http 500 waits two hours while other queue delays stay unchanged`() {
        val url = System.getenv("OSU_MPS_TEST_JDBC_URL")
        assumeTrue("Set OSU_MPS_TEST_JDBC_URL to run PostgreSQL integration tests", url != null)
        val db = Database.connect(url!!, driver = "org.postgresql.Driver",
            user = System.getenv("OSU_MPS_TEST_DB_USER") ?: "postgres", password = System.getenv("OSU_MPS_TEST_DB_PASSWORD") ?: "")
        val schema = "retry_delay_test_" + UUID.randomUUID().toString().replace("-", "")
        transaction(db) {
            try {
                exec("CREATE SCHEMA \"$schema\"")
                exec("SET search_path TO \"$schema\", public")
                SchemaUtils.create(LazerRoomParserQueueTable, LazerRoomScanStateTable)
                val repo = LazerSyncRepository(PlayerRepository(), CountryRepository(), BeatmapRepository(), BeatmapsetRepository())
                repo.reserve(1, 10)
                val now = Instant.parse("2026-12-13T12:00:00Z")
                fun entry(id: Long, status: String, error: String?, age: Long) {
                    LazerRoomParserQueueTable.update({ LazerRoomParserQueueTable.roomId eq id }) {
                        it[LazerRoomParserQueueTable.status] = status
                        it[LazerRoomParserQueueTable.errorText] = error
                        it[LazerRoomParserQueueTable.lastChecked] = now.minusSeconds(age)
                    }
                }
                entry(1, "error", "HTTP 500", 7199)
                entry(2, "error", "HTTP 500", 7200)
                entry(3, "error", "Room snapshot HTTP 500", 7200)
                entry(4, "error", "Schema validation failed", 301)
                entry(5, "error", "HTTP 502", 301)
                entry(6, "unchecked", null, 301)
                entry(7, "ongoing", "HTTP 500", 301)
                entry(8, "game_aborted_recheck", null, 540)
                entry(9, "game_aborted_recheck", null, 539)
                entry(10, "error", "HTTP 500", 300)
                val before = now.minusSeconds(300)
                val abortedBefore = now.minusSeconds(540)
                val expected = setOf(2L, 3L, 4L, 5L, 6L, 7L, 8L)
                assertEquals(expected, repo.pending(20, before, abortedBefore).map { it.roomId }.toSet())
                assertEquals(expected.size.toLong(), repo.pendingCount(before, abortedBefore, emptyList()))
                assertEquals(expected - 2L, repo.pending(20, before, abortedBefore, excluded = listOf(2)).map { it.roomId }.toSet())
                assertEquals((expected.size - 1).toLong(), repo.pendingCount(before, abortedBefore, listOf(2)))
            } finally {
                rollback()
                exec("DROP SCHEMA IF EXISTS \"$schema\" CASCADE")
                commit()
            }
        }
    }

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

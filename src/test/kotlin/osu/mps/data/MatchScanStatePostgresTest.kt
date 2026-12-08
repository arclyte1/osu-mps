package osu.mps.data

import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.Assume.assumeTrue
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue

/** Opt-in integration test; its isolated PostgreSQL schema is removed after the test. */
class MatchScanStatePostgresTest {
    @Test
    fun `reservation survives queue removal and rolls back together on failure`() {
        val url = System.getenv("OSU_MPS_TEST_JDBC_URL")
        assumeTrue("Set OSU_MPS_TEST_JDBC_URL to run PostgreSQL integration tests", url != null)
        val db = Database.connect(url!!, driver = "org.postgresql.Driver",
            user = System.getenv("OSU_MPS_TEST_DB_USER") ?: "postgres", password = System.getenv("OSU_MPS_TEST_DB_PASSWORD") ?: "")
        val schema = "match_test_" + UUID.randomUUID().toString().replace("-", "")
        transaction(db) {
            maxAttempts = 1
            try {
                exec("CREATE SCHEMA \"$schema\"")
                exec("SET search_path TO \"$schema\", public")
                StableMatchParserQueueStatusEnumDdl.createStatement().forEach { exec(it) }
                SchemaUtils.create(StableMatchParserQueueTable, StableMatchScanStateTable)
                val queue = StableMatchParserQueueRepository()
                queue.reserve(100, 102)
                assertEquals(103L, queue.nextMatchId())
                assertEquals(3, StableMatchParserQueueTable.selectAll().count())
                val readyBefore = Instant.now().plusSeconds(10)
                assertEquals(2, queue.readyCount(readyBefore, listOf(101)))
                assertEquals(listOf(102), queue.ready(1, readyBefore, listOf(100, 101)).map { it.matchId })
                assertEquals(0, queue.readyCount(Instant.EPOCH, emptyList()))

                queue.upsert(StableMatchParserQueueDto(101, Instant.now().toString(), StableMatchParserQueueStatus.ERROR, 42, "test", null))
                queue.reserve(101, 102)
                val existing = queue.selectOldestChecked().single { it.matchId == 101 }
                assertEquals(StableMatchParserQueueStatus.ERROR, existing.matchStatus)
                assertEquals(42L, existing.lastParsedEventId)
                (100..102).forEach(queue::remove)
                assertTrue(queue.selectOldestChecked().isEmpty())
                assertEquals(103L, queue.nextMatchId())

                exec("ALTER TABLE stable_match_scan_state ADD CONSTRAINT reject_test_next CHECK (next_match_id <> 201)")
                commit()
                assertFails { queue.reserve(200, 200) }
                assertTrue(queue.selectOldestChecked().isEmpty())
                assertEquals(103L, queue.nextMatchId())
            } finally {
                rollback()
                exec("DROP SCHEMA IF EXISTS \"$schema\" CASCADE")
                commit()
            }
        }
    }
}

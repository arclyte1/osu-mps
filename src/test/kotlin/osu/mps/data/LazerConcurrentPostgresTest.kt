package osu.mps.data

import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.DatabaseConfig
import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.Assume.assumeTrue
import osu.mps.osu.parser.LazerRoomParser
import java.sql.Connection
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals

class LazerConcurrentPostgresTest {
    @Test
    fun `concurrent room saves use read committed even when database default is repeatable read`() {
        val url = System.getenv("OSU_MPS_TEST_JDBC_URL")
        assumeTrue("Set OSU_MPS_TEST_JDBC_URL to run PostgreSQL integration tests", url != null)
        val user = System.getenv("OSU_MPS_TEST_DB_USER") ?: "postgres"
        val password = System.getenv("OSU_MPS_TEST_DB_PASSWORD") ?: ""
        val admin = Database.connect(url!!, driver = "org.postgresql.Driver", user = user, password = password)
        val schema = "lazer_concurrent_" + UUID.randomUUID().toString().replace("-", "")
        transaction(admin) { exec("CREATE SCHEMA \"$schema\"") }
        val separator = if ('?' in url) '&' else '?'
        val db = Database.connect("$url${separator}currentSchema=$schema,public", driver = "org.postgresql.Driver",
            user = user, password = password,
            databaseConfig = DatabaseConfig { defaultIsolationLevel = Connection.TRANSACTION_REPEATABLE_READ })
        val executor = Executors.newFixedThreadPool(2)
        try {
            transaction(db) {
                PgUIntExtension.createStatement().forEach { exec(it) }
                GameModeEnumDdl.createStatement().forEach { exec(it) }
                LazerScoreRankEnumDdl.createStatement().forEach { exec(it) }
                LazerEventTypeEnumDdl.createStatement().forEach { exec(it) }
                LazerRoomTypeEnumDdl.createStatement().forEach { exec(it) }
                SchemaUtils.create(CountryTable, PlayerTable, BeatmapsetTable, BeatmapTable, LazerRoomTable,
                    LazerPlaylistItemTable, LazerRoomEventTable, LazerMaximumStatisticsTable, LazerScoreTable,
                    LazerPlaylistItemModTable, LazerScoreModTable, LazerRoomParserQueueTable,
                    LazerNonRealtimeRoomTable, LazerRoomScanStateTable)
                LazerMaximumStatisticsUniqueIndex.createStatement().forEach { exec(it) }
                exec("""CREATE FUNCTION assert_read_committed() RETURNS trigger LANGUAGE plpgsql AS ${'$'}${'$'}
                    BEGIN IF current_setting('transaction_isolation') <> 'read committed' THEN
                        RAISE EXCEPTION 'room transaction is not read committed'; END IF;
                        PERFORM pg_sleep(0.1); RETURN NEW; END ${'$'}${'$'}""")
                exec("CREATE TRIGGER country_isolation BEFORE INSERT OR UPDATE ON country FOR EACH ROW EXECUTE FUNCTION assert_read_committed()")
            }
            val repo = LazerSyncRepository(PlayerRepository(), CountryRepository(), BeatmapRepository(), BeatmapsetRepository())
            repo.reserve(100, 101)
            val entries = repo.pending(2, Instant.now().plusSeconds(10)).sortedBy { it.roomId }
            val body = checkNotNull(javaClass.getResource("/osu/lazer-room-events.json")).readText()
            val parsed = LazerRoomParser(1).parse(body, 100, 0)
            val pages = entries.map { entry -> parsed.copy(
                room = parsed.room.copy(id = entry.roomId), events = emptyList(), items = emptyList(), scores = emptyList(),
                itemMods = emptyList(), scoreMods = emptyList(), beatmaps = emptyList(), beatmapsets = emptyList(),
                players = listOf(PlayerDto(1, country = CountryDto("XX", "Test"))), lastEventId = null,
            ) }
            val start = CountDownLatch(1)
            val tasks = entries.zip(pages).map { (entry, page) ->
                executor.submit { start.await(); repo.savePage(entry, page) }
            }
            start.countDown()
            tasks.forEach { it.get(30, TimeUnit.SECONDS) }
            transaction(db) {
                assertEquals(2, LazerRoomTable.selectAll().count())
                assertEquals(1, CountryTable.selectAll().count())
            }
        } finally {
            executor.shutdownNow()
            transaction(admin) { exec("DROP SCHEMA IF EXISTS \"$schema\" CASCADE") }
        }
    }
}

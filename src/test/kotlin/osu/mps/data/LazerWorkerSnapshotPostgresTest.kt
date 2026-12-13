package osu.mps.data

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.Assume.assumeTrue
import osu.mps.config.OsuApiEndpointConfig
import osu.mps.osu.OsuApiService
import osu.mps.osu.jobs.LazerRoomsSyncWorker
import java.net.InetSocketAddress
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LazerWorkerSnapshotPostgresTest {
    @Test
    fun `worker fetches final playlist only after finished room events are caught up`() {
        val url = System.getenv("OSU_MPS_TEST_JDBC_URL")
        assumeTrue("Set OSU_MPS_TEST_JDBC_URL to run PostgreSQL integration tests", url != null)
        val db = Database.connect(url!!, driver = "org.postgresql.Driver",
            user = System.getenv("OSU_MPS_TEST_DB_USER") ?: "postgres", password = System.getenv("OSU_MPS_TEST_DB_PASSWORD") ?: "")
        val schema = "snapshot_test_" + UUID.randomUUID().toString().replace("-", "")
        val phase = AtomicInteger(1)
        val snapshotRequests = AtomicInteger()
        val eventRequests = AtomicInteger()
        val events = Json.parseToJsonElement(checkNotNull(javaClass.getResource("/osu/lazer-room-events.json")).readText()).jsonObject
        val snapshot = checkNotNull(javaClass.getResource("/osu/lazer-room.json")).readText()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                val body = when (exchange.requestURI.path) {
                    "/oauth/token" -> """{"access_token":"test","expires_in":3600}"""
                    "/api/v2/rooms/100/events" -> {
                        eventRequests.incrementAndGet()
                        val stage = phase.get()
                        val room = if (stage == 1) JsonObject(events.getValue("room").jsonObject +
                            mapOf("active" to JsonPrimitive(true), "ends_at" to JsonNull)) else events.getValue("room")
                        val event = events.getValue("events").jsonArray.single().jsonObject
                        val updatedEvent = if (stage == 3) JsonObject(event + ("id" to JsonPrimitive(11))) else event
                        JsonObject(events + mapOf("room" to room, "events" to JsonArray(listOf(updatedEvent)),
                            "last_event_id" to JsonPrimitive(if (stage == 1) 10 else 11))).toString()
                    }
                    "/api/v2/rooms/100" -> { snapshotRequests.incrementAndGet(); snapshot }
                    else -> error("Unexpected request path: ${exchange.requestURI.path}")
                }.toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            start()
        }
        try {
            transaction(db) {
                maxAttempts = 1
                try {
                    exec("CREATE SCHEMA \"$schema\"")
                    exec("SET search_path TO \"$schema\", public")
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
                    val repo = LazerSyncRepository(PlayerRepository(), CountryRepository(), BeatmapRepository(), BeatmapsetRepository())
                    val api = OsuApiService(listOf(OsuApiEndpointConfig("local", "http://127.0.0.1:${server.address.port}", "test", "test", 60_000)))
                    val worker = LazerRoomsSyncWorker(LazerRoomProgressRepository(), repo, api, 1)
                    repo.reserve(100, 100)
                    fun queued() = repo.pending(10, Instant.now().plusSeconds(1)).first { it.roomId == 100L }

                    runBlocking { worker.execute(queued()) }
                    assertEquals(0, snapshotRequests.get())
                    assertEquals(setOf(1001L), LazerPlaylistItemTable.selectAll().map { it[LazerPlaylistItemTable.id] }.toSet())

                    phase.set(2)
                    runBlocking { worker.execute(queued()) }
                    assertEquals(0, snapshotRequests.get())
                    assertEquals(10, queued().lastParsedEventId)

                    phase.set(3)
                    runBlocking { worker.execute(queued()) }
                    assertEquals(3, eventRequests.get())
                    assertEquals(1, snapshotRequests.get())
                    assertTrue(repo.pending(10, Instant.now().plusSeconds(1)).none { it.roomId == 100L })
                    assertEquals(setOf(1001L, 1002L), LazerPlaylistItemTable.selectAll().map { it[LazerPlaylistItemTable.id] }.toSet())
                } finally {
                    rollback()
                    exec("DROP SCHEMA IF EXISTS \"$schema\" CASCADE")
                    commit()
                }
            }
        } finally {
            server.stop(0)
        }
    }
}

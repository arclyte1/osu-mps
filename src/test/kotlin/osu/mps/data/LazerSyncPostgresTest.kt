package osu.mps.data

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.update
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.Assume.assumeTrue
import osu.mps.osu.parser.LazerRoomParser
import osu.mps.osu.parser.LazerRoomSnapshotParser
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Opt-in integration test; its isolated schema is removed after the test. */
class LazerSyncPostgresTest {
    @Test
    fun `reserve and save pages atomically in an isolated schema`() {
        val url = System.getenv("OSU_MPS_TEST_JDBC_URL")
        assumeTrue("Set OSU_MPS_TEST_JDBC_URL to run PostgreSQL integration tests", url != null)
        val db = Database.connect(url!!, driver = "org.postgresql.Driver",
            user = System.getenv("OSU_MPS_TEST_DB_USER") ?: "postgres", password = System.getenv("OSU_MPS_TEST_DB_PASSWORD") ?: "")
        val schema = "lazer_test_" + UUID.randomUUID().toString().replace("-", "")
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
                    LazerPlaylistItemTable, LazerRoomEventTable, LazerMaximumStatisticsTable, LazerScoreTable, LazerPlaylistItemModTable,
                    LazerScoreModTable, LazerRoomParserQueueTable, LazerNonRealtimeRoomTable, LazerRoomScanStateTable)
                LazerMaximumStatisticsUniqueIndex.createStatement().forEach { exec(it) }
                val repo = LazerSyncRepository(PlayerRepository(), CountryRepository(), BeatmapRepository(), BeatmapsetRepository())
                repo.reserve(100, 101)
                assertEquals(102, repo.nextRoomId())
                val entry = repo.pending(10, Instant.now().plusSeconds(1)).first { it.roomId == 100L }
                val body = checkNotNull(javaClass.getResource("/osu/lazer-room-events.json")).readText()
                val page = LazerRoomParser(1).parse(body, 100, 0)
                val snapshotBody = checkNotNull(javaClass.getResource("/osu/lazer-room.json")).readText()
                val snapshot = LazerRoomSnapshotParser().parse(snapshotBody, page.room)
                val firstPage = page.copy(room = page.room.copy(lastEventId = 11))
                repo.savePage(entry, firstPage, snapshot.copy(room = snapshot.room.copy(lastEventId = 11)))
                assertNotNull(PlayerTable.selectAll().first()[PlayerTable.lastParsedAt])
                assertNotNull(BeatmapTable.selectAll().first()[BeatmapTable.lastParsedAt])
                assertNotNull(BeatmapsetTable.selectAll().first()[BeatmapsetTable.lastParsedAt])
                val oldParsedAt = Instant.parse("2020-01-01T00:00:00Z")
                val player = snapshot.players.first()
                val beatmap = page.beatmaps.first()
                val beatmapset = page.beatmapsets.first()
                PlayerTable.update({ PlayerTable.id eq player.id }) { it[PlayerTable.lastParsedAt] = oldParsedAt }
                BeatmapTable.update({ BeatmapTable.id eq beatmap.id }) { it[BeatmapTable.lastParsedAt] = oldParsedAt }
                BeatmapsetTable.update({ BeatmapsetTable.id eq beatmapset.id }) { it[BeatmapsetTable.lastParsedAt] = oldParsedAt }
                PlayerRepository().upsert(player)
                BeatmapRepository().upsert(beatmap)
                BeatmapsetRepository().upsert(beatmapset)
                assertTrue(PlayerTable.selectAll().single { it[PlayerTable.id] == player.id }[PlayerTable.lastParsedAt]!! > oldParsedAt)
                assertTrue(BeatmapTable.selectAll().single { it[BeatmapTable.id] == beatmap.id }[BeatmapTable.lastParsedAt]!! > oldParsedAt)
                assertTrue(BeatmapsetTable.selectAll().single { it[BeatmapsetTable.id] == beatmapset.id }[BeatmapsetTable.lastParsedAt]!! > oldParsedAt)
                BeatmapsetRepository().insertPlaceholders(listOf(999999999))
                assertNull(BeatmapsetTable.selectAll().single { it[BeatmapsetTable.id] == 999999999 }[BeatmapsetTable.lastParsedAt])
                assertEquals(1, LazerRoomTable.selectAll().count())
                assertEquals(1, LazerRoomEventTable.selectAll().count())
                assertEquals(1, LazerScoreTable.selectAll().count())
                val savedScore = LazerScoreTable.selectAll().single()
                assertEquals(page.scores.single().rank, savedScore[LazerScoreTable.rank])
                assertEquals(1, LazerMaximumStatisticsTable.selectAll().count())
                assertEquals(page.scores.single().statistics["great"]?.toString()?.toInt(), savedScore[LazerScoreTable.statisticsGreat])
                assertNull(savedScore[LazerScoreTable.statisticsSmallTickMiss])
                assertEquals(2, LazerPlaylistItemTable.selectAll().count())
                val savedItems = LazerPlaylistItemTable.selectAll().associateBy { it[LazerPlaylistItemTable.id] }
                assertEquals(page.items.single().roomType, savedItems[1001L]!![LazerPlaylistItemTable.roomType]?.name)
                assertNull(savedItems[1002L]!![LazerPlaylistItemTable.roomType])
                LazerPlaylistItemTable.update({ LazerPlaylistItemTable.id eq 1001L }) {
                    it[LazerPlaylistItemTable.playlistOrder] = 65535
                }
                assertEquals(65535, LazerPlaylistItemTable.selectAll().where { LazerPlaylistItemTable.id eq 1001L }.single()[LazerPlaylistItemTable.playlistOrder])
                assertEquals(page.scoreMods.size.toLong(), LazerScoreModTable.selectAll().count())
                val updated = repo.pending(10, Instant.now().plusSeconds(1)).first { it.roomId == 100L }
                assertEquals(10, updated.lastParsedEventId)
                assertEquals("ongoing", updated.status)
                assertEquals(10, repo.requestCursor(updated))
                commit()
                val overflowingScore = page.scores.single().copy(statistics = JsonObject(page.scores.single().statistics + ("ok" to JsonPrimitive(32768))))
                val overflow = assertFailsWith<IllegalArgumentException> {
                    repo.savePage(updated, page.copy(scores = listOf(overflowingScore)))
                }
                repo.markError(updated, overflow.message!!, body)
                val failed = repo.pending(10, Instant.now().plusSeconds(1)).first { it.roomId == 100L }
                assertEquals("error", failed.status)
                assertTrue(failed.errorText!!.contains("statistics.ok out of int2 range"))
                assertEquals(body, failed.rawJson)
                assertEquals(10, failed.lastParsedEventId)
                val invalidEvent = page.events.single().copy(id = 11, playlistItemId = 999999)
                val invalidPage = page.copy(room = page.room.copy(lastEventId = 11), events = listOf(invalidEvent), lastEventId = 11)
                assertFails { repo.savePage(updated, invalidPage) }
                assertEquals(1, LazerRoomEventTable.selectAll().count())
                assertEquals(10, repo.pending(10, Instant.now().plusSeconds(1)).first { it.roomId == 100L }.lastParsedEventId)
                assertFailsWith<IllegalArgumentException> {
                    repo.savePage(updated, page.copy(room = page.room.copy(startsAt = "2000-01-01T00:00:00Z")))
                }
                val finalEvent = page.events.single().copy(id = 11)
                val finalPage = page.copy(room = page.room.copy(lastEventId = 11), events = listOf(finalEvent),
                    lastEventId = 11, scoreMods = emptyList(), itemMods = emptyList())
                repo.savePage(updated, finalPage, snapshot.copy(room = snapshot.room.copy(lastEventId = 11)))
                assertEquals(1, LazerScoreTable.selectAll().count())
                assertEquals(0, LazerScoreModTable.selectAll().count())
                assertNull(repo.pending(10, Instant.now().plusSeconds(1)).firstOrNull { it.roomId == 100L })

                // A completed room whose events are caught up is removed on the first successful save.
                repo.reserve(100, 100)
                val finishedEntry = repo.pending(10, Instant.now().plusSeconds(1)).first { it.roomId == 100L }
                repo.savePage(finishedEntry, page, snapshot)
                assertNull(repo.pending(10, Instant.now().plusSeconds(1)).firstOrNull { it.roomId == 100L })

                // If the room ends between requests, fetch events once more before removing it.
                repo.reserve(100, 100)
                val raceEntry = repo.pending(10, Instant.now().plusSeconds(1)).first { it.roomId == 100L }
                val activePage = page.copy(room = page.room.copy(active = true, endsAt = null))
                repo.savePage(raceEntry, activePage, snapshot)
                val racePending = repo.pending(10, Instant.now().plusSeconds(1)).first { it.roomId == 100L }
                assertEquals("ongoing", racePending.status)
                assertEquals(Instant.EPOCH.toString(), racePending.lastChecked)
                repo.savePage(racePending, page, snapshot)
                assertNull(repo.pending(10, Instant.now().plusSeconds(1)).firstOrNull { it.roomId == 100L })

                // A finished and caught-up page alone cannot complete a room without its final playlist.
                repo.reserve(100, 100)
                val noSnapshotEntry = repo.pending(10, Instant.now().plusSeconds(1)).first { it.roomId == 100L }
                repo.savePage(noSnapshotEntry, page)
                val needsSnapshot = repo.pending(10, Instant.now().plusSeconds(1)).first { it.roomId == 100L }
                assertEquals("ongoing", needsSnapshot.status)
                assertEquals(Instant.EPOCH.toString(), needsSnapshot.lastChecked)
                repo.savePage(needsSnapshot, page, snapshot)
                assertNull(repo.pending(10, Instant.now().plusSeconds(1)).firstOrNull { it.roomId == 100L })

                // Existing finishing entries can be cleared without another HTTP request.
                repo.reserve(100, 100)
                exec("UPDATE lazer_room_parser_queue SET status = 'finishing', last_parsed_event_id = 10 WHERE room_id = 100")
                val oldFinished = repo.pending(10, Instant.now().plusSeconds(1)).first { it.roomId == 100L }
                assertTrue(repo.removePreviouslyFinished(oldFinished))
                assertNull(repo.pending(10, Instant.now().plusSeconds(1)).firstOrNull { it.roomId == 100L })

                // Playlist items removed from the snapshot and their mods disappear atomically.
                assertTrue(LazerPlaylistItemModTable.selectAll().count() > 0)
                repo.reserve(100, 100)
                val syncEntry = repo.pending(10, Instant.now().plusSeconds(1)).first { it.roomId == 100L }
                val reducedSnapshot = snapshot.copy(items = snapshot.items.filter { it.id == 1001L },
                    itemMods = snapshot.itemMods.filter { it.playlistItemId == 1001L })
                repo.savePage(syncEntry, page, reducedSnapshot)
                assertEquals(setOf(1001L), LazerPlaylistItemTable.selectAll().map { it[LazerPlaylistItemTable.id] }.toSet())
                assertTrue(LazerPlaylistItemModTable.selectAll().none { it[LazerPlaylistItemModTable.playlistItemId] == 1002L })
                assertEquals(1, LazerScoreTable.selectAll().count())

                // A played item remains even if it is absent from the latest playlist snapshot.
                repo.reserve(100, 100)
                val conflictEntry = repo.pending(10, Instant.now().plusSeconds(1)).first { it.roomId == 100L }
                repo.savePage(conflictEntry, page, snapshot.copy(items = emptyList(), itemMods = emptyList()))
                assertEquals(1, LazerPlaylistItemTable.selectAll().count())
                assertEquals(2, LazerRoomEventTable.selectAll().count())
                assertEquals(1, LazerScoreTable.selectAll().count())
                assertEquals(page.itemMods.size.toLong(), LazerPlaylistItemModTable.selectAll().count())

                // Later event pages may introduce items absent from a finished snapshot.
                repo.reserve(100, 100)
                val lateEntry = repo.pending(10, Instant.now().plusSeconds(1)).first { it.roomId == 100L }
                val lateEvent = page.events.single().copy(id = 12, playlistItemId = 9999)
                val outsideSnapshot = page.copy(room = page.room.copy(lastEventId = 12), events = listOf(lateEvent),
                    items = listOf(page.items.single().copy(id = 9999)), scores = emptyList(), itemMods = emptyList(), scoreMods = emptyList(), lastEventId = 12)
                repo.savePage(lateEntry, outsideSnapshot)
                assertEquals(setOf(1001L, 9999L), LazerPlaylistItemTable.selectAll().map { it[LazerPlaylistItemTable.id] }.toSet())
                val changedItem = outsideSnapshot.items.single().copy(beatmapId = 123456, freestyle = !outsideSnapshot.items.single().freestyle)
                val changedMod = page.itemMods.first().copy(playlistItemId = 9999, acronym = "HD")
                repo.savePage(lateEntry, outsideSnapshot.copy(items = listOf(changedItem), itemMods = listOf(changedMod)))
                val savedChanged = LazerPlaylistItemTable.selectAll().single { it[LazerPlaylistItemTable.id] == 9999L }
                assertEquals(123456L, savedChanged[LazerPlaylistItemTable.beatmapId])
                assertEquals(changedItem.freestyle, savedChanged[LazerPlaylistItemTable.freestyle])
                assertEquals("HD", LazerPlaylistItemModTable.selectAll().single { it[LazerPlaylistItemModTable.playlistItemId] == 9999L }[LazerPlaylistItemModTable.acronym])
                val staleEventItem = page.items.single().copy(beatmapId = 123456)
                repo.savePage(lateEntry, page.copy(items = listOf(staleEventItem)), snapshot)
                val finalItem = LazerPlaylistItemTable.selectAll().single { it[LazerPlaylistItemTable.id] == 1001L }
                assertEquals(snapshot.items.single { it.id == 1001L }.beatmapId, finalItem[LazerPlaylistItemTable.beatmapId])
                assertEquals(page.items.single().startedDeltatime, finalItem[LazerPlaylistItemTable.startedDeltatime])
                repo.remove(100)

                // Equal vectors share an ID; absent and explicitly zero counters stay distinct.
                repo.reserve(100, 100)
                val dedupEntry = repo.pending(10, Instant.now().plusSeconds(1)).first { it.roomId == 100L }
                val originalScore = page.scores.single()
                val sameMaximum = originalScore.copy(id = originalScore.id + 1, soloScoreId = originalScore.id + 1)
                val zeroMaximum = originalScore.copy(id = originalScore.id + 2, soloScoreId = originalScore.id + 2,
                    maximumStatistics = JsonObject(originalScore.maximumStatistics + ("miss" to JsonPrimitive(0))))
                repo.savePage(dedupEntry, page.copy(scores = listOf(originalScore, sameMaximum, zeroMaximum)), snapshot)
                val idsByScore = LazerScoreTable.selectAll().associate { it[LazerScoreTable.id] to it[LazerScoreTable.maximumStatisticsId] }
                assertEquals(idsByScore[originalScore.id], idsByScore[sameMaximum.id])
                assertTrue(idsByScore[originalScore.id] != idsByScore[zeroMaximum.id])
                assertEquals(2, LazerMaximumStatisticsTable.selectAll().count())
                val largeScore = originalScore.copy(classicTotalScore = 14_002_639_038L, maxCombo = 51_375,
                    statistics = JsonObject(originalScore.statistics + mapOf("good" to JsonPrimitive(42_014), "great" to JsonPrimitive(43_849), "miss" to JsonPrimitive(43_171), "perfect" to JsonPrimitive(43_607), "ignore_hit" to JsonPrimitive(62_231), "ignore_miss" to JsonPrimitive(43_207), "large_tick_miss" to JsonPrimitive(102_648))),
                    maximumStatistics = JsonObject(originalScore.maximumStatistics + mapOf("large_bonus" to JsonPrimitive(70_000), "large_tick_hit" to JsonPrimitive(102_315), "small_tick_hit" to JsonPrimitive(65_577), "slider_tail_hit" to JsonPrimitive(53_914))))
                repo.savePage(dedupEntry, page.copy(scores = listOf(largeScore)))
                val storedLargeScore = LazerScoreTable.selectAll().single { it[LazerScoreTable.id] == largeScore.id }
                assertEquals(14_002_639_038L, storedLargeScore[LazerScoreTable.classicTotalScore])
                assertEquals(43_849, storedLargeScore[LazerScoreTable.statisticsGreat])
                assertEquals(43_171, storedLargeScore[LazerScoreTable.statisticsMiss])
                assertEquals(43_607, storedLargeScore[LazerScoreTable.statisticsPerfect])
                assertEquals(42_014, storedLargeScore[LazerScoreTable.statisticsGood])
                assertEquals(62_231, storedLargeScore[LazerScoreTable.statisticsIgnoreHit])
                assertEquals(43_207, storedLargeScore[LazerScoreTable.statisticsIgnoreMiss])
                assertEquals(102_648, storedLargeScore[LazerScoreTable.statisticsLargeTickMiss])
                assertEquals(51_375, storedLargeScore[LazerScoreTable.maxCombo])
                val storedMaximum = LazerMaximumStatisticsTable.selectAll().single { it[LazerMaximumStatisticsTable.id] == storedLargeScore[LazerScoreTable.maximumStatisticsId] }
                assertEquals(70_000, storedMaximum[LazerMaximumStatisticsTable.largeBonus])
                assertEquals(102_315, storedMaximum[LazerMaximumStatisticsTable.largeTickHit])
                assertEquals(65_577, storedMaximum[LazerMaximumStatisticsTable.smallTickHit])
                assertEquals(53_914, storedMaximum[LazerMaximumStatisticsTable.sliderTailHit])

                // Changing a leaderboard-bearing status resets only this map's existing scores.
                val leaderboardBeatmap = page.beatmaps.single()
                val beatmapRepo = BeatmapRepository()
                LazerScoreTable.update({ LazerScoreTable.id eq sameMaximum.id }) { it[LazerScoreTable.beatmapId] = 123456 }
                for (oldStatus in listOf("qualified", "ranked", "loved", "approved")) {
                    BeatmapTable.update({ BeatmapTable.id eq leaderboardBeatmap.id }) { it[BeatmapTable.status] = oldStatus }
                    LazerScoreTable.update({ LazerScoreTable.id eq originalScore.id }) { it[LazerScoreTable.ranked] = true }
                    LazerScoreTable.update({ LazerScoreTable.id eq sameMaximum.id }) { it[LazerScoreTable.ranked] = true }
                    beatmapRepo.upsert(leaderboardBeatmap.copy(status = "pending"))
                    assertFalse(LazerScoreTable.selectAll().single { it[LazerScoreTable.id] == originalScore.id }[LazerScoreTable.ranked])
                    assertTrue(LazerScoreTable.selectAll().single { it[LazerScoreTable.id] == sameMaximum.id }[LazerScoreTable.ranked])
                }
                BeatmapTable.update({ BeatmapTable.id eq leaderboardBeatmap.id }) { it[BeatmapTable.status] = "qualified" }
                LazerScoreTable.update({ LazerScoreTable.id eq originalScore.id }) { it[LazerScoreTable.ranked] = true }
                beatmapRepo.upsert(leaderboardBeatmap.copy(status = "qualified"))
                assertTrue(LazerScoreTable.selectAll().single { it[LazerScoreTable.id] == originalScore.id }[LazerScoreTable.ranked])
                BeatmapTable.update({ BeatmapTable.id eq leaderboardBeatmap.id }) { it[BeatmapTable.status] = "pending" }
                beatmapRepo.upsert(leaderboardBeatmap.copy(status = "ranked"))
                assertTrue(LazerScoreTable.selectAll().single { it[LazerScoreTable.id] == originalScore.id }[LazerScoreTable.ranked])
                LazerScoreTable.update({ LazerScoreTable.id eq sameMaximum.id }) { it[LazerScoreTable.beatmapId] = leaderboardBeatmap.id.toLong() }

                // The new response is saved after the reset, so its current ranked value is preserved.
                BeatmapTable.update({ BeatmapTable.id eq leaderboardBeatmap.id }) { it[BeatmapTable.status] = "qualified" }
                val newStatusPage = page.copy(beatmaps = listOf(leaderboardBeatmap.copy(status = "ranked")),
                    scores = listOf(originalScore.copy(ranked = true)))
                repo.savePage(dedupEntry, newStatusPage)
                assertTrue(LazerScoreTable.selectAll().single { it[LazerScoreTable.id] == originalScore.id }[LazerScoreTable.ranked])
                assertFalse(LazerScoreTable.selectAll().single { it[LazerScoreTable.id] == sameMaximum.id }[LazerScoreTable.ranked])

                // A fresh aborted round is revisited from its game_started event after nine minutes.
                repo.reserve(100, 100)
                val abortEntry = repo.pending(10, Instant.now().plusSeconds(1)).first { it.roomId == 100L }
                val checkedAt = Instant.parse("2026-12-05T12:00:00Z")
                val startEvent = page.events.single().copy(id = 20, eventType = "game_started", playlistItemId = 1001)
                val abortEvent = startEvent.copy(id = 21, eventType = "game_aborted", createdAt = checkedAt.minusSeconds(60).toString())
                val followingEvent = startEvent.copy(id = 22, eventType = "player_joined", playlistItemId = null)
                val abortPage = page.copy(room = page.room.copy(active = true, endsAt = null, lastEventId = 22),
                    events = listOf(startEvent, abortEvent, followingEvent), lastEventId = 22)
                repo.savePage(abortEntry, abortPage, now = checkedAt)
                assertNull(repo.pending(10, checkedAt.plusSeconds(1), checkedAt.minusSeconds(540)).firstOrNull { it.roomId == 100L })
                assertNull(repo.pending(10, checkedAt.plusSeconds(540), checkedAt.minusNanos(1000)).firstOrNull { it.roomId == 100L })
                val waiting = repo.pending(10, checkedAt.plusSeconds(1), checkedAt).first { it.roomId == 100L }
                val readyRooms = repo.pending(100, checkedAt.plusSeconds(1), checkedAt, excluded = listOf(100))
                assertTrue(readyRooms.none { it.roomId == 100L })
                assertEquals(readyRooms.size.toLong(), repo.pendingCount(checkedAt.plusSeconds(1), checkedAt, listOf(100)))
                assertEquals("game_aborted_recheck", waiting.status)
                assertEquals(19, waiting.lastParsedEventId)
                assertEquals(19, repo.requestCursor(waiting))
                assertFalse(LazerRoomEventTable.selectAll().any { it[LazerRoomEventTable.id] == 22L })
                val lateScore = originalScore.copy(totalScore = originalScore.totalScore + 1)
                repo.savePage(waiting, abortPage.copy(scores = listOf(lateScore)), now = checkedAt.plusSeconds(540))
                val resumed = repo.pending(10, checkedAt.plusSeconds(541), checkedAt.plusSeconds(1)).first { it.roomId == 100L }
                assertEquals("ongoing", resumed.status)
                assertEquals(22, resumed.lastParsedEventId)
                assertTrue(LazerRoomEventTable.selectAll().any { it[LazerRoomEventTable.id] == 22L })
                assertEquals(lateScore.totalScore, LazerScoreTable.selectAll().single { it[LazerScoreTable.id] == lateScore.id }[LazerScoreTable.totalScore])
                repo.remove(100)

                // An abort that already happened at least nine minutes ago does not delay a room.
                repo.reserve(100, 100)
                val oldAbortEntry = repo.pending(10, Instant.now().plusSeconds(1)).first { it.roomId == 100L }
                val oldAbort = abortEvent.copy(createdAt = checkedAt.minusSeconds(540).toString())
                repo.savePage(oldAbortEntry, abortPage.copy(events = listOf(startEvent, oldAbort, followingEvent)), now = checkedAt)
                val oldAbortResult = repo.pending(10, checkedAt.plusSeconds(1), checkedAt).first { it.roomId == 100L }
                assertEquals("ongoing", oldAbortResult.status)
                assertEquals(22, oldAbortResult.lastParsedEventId)
                repo.remove(100)

                // game_started may be on the preceding page, not in the page containing game_aborted.
                repo.reserve(100, 100)
                val precedingEntry = repo.pending(10, Instant.now().plusSeconds(1)).first { it.roomId == 100L }
                val precedingStart = startEvent.copy(id = 30)
                val laterAbort = abortEvent.copy(id = 31)
                val laterEvent = followingEvent.copy(id = 32)
                val paginatedRoom = abortPage.room.copy(lastEventId = 32)
                repo.savePage(precedingEntry, abortPage.copy(room = paginatedRoom, events = listOf(precedingStart), lastEventId = 30), now = checkedAt)
                val nextPageEntry = repo.pending(10, checkedAt.plusSeconds(1), checkedAt).first { it.roomId == 100L }
                repo.savePage(nextPageEntry, abortPage.copy(room = paginatedRoom, events = listOf(laterAbort, laterEvent), lastEventId = 32), now = checkedAt)
                val paginatedWait = repo.pending(10, checkedAt.plusSeconds(1), checkedAt).first { it.roomId == 100L }
                assertEquals("game_aborted_recheck", paginatedWait.status)
                assertEquals(29, repo.requestCursor(paginatedWait))
                repo.remove(100)

                repo.reserve(101, 101)
                assertEquals(102, repo.nextRoomId())
                val missing = repo.pending(10, Instant.now().plusSeconds(1)).single { it.roomId == 101L }
                repo.remove(missing.roomId)
                assertTrue(repo.pending(10, Instant.now().plusSeconds(1)).isEmpty())

                repo.reserve(102, 103)
                repo.deferNonRealtimeRoom(102)
                repo.deferNonRealtimeRoom(102)
                assertEquals(1, LazerNonRealtimeRoomTable.selectAll().count())
                assertNull(repo.pending(10, Instant.now().plusSeconds(1)).firstOrNull { it.roomId == 102L })

                commit()
                exec("ALTER TABLE lazer_non_realtime_room ADD CONSTRAINT reject_test_id CHECK (room_id <> 103)")
                commit()
                assertFails { repo.deferNonRealtimeRoom(103) }
                assertNotNull(repo.pending(10, Instant.now().plusSeconds(1)).firstOrNull { it.roomId == 103L })
                assertEquals(1, LazerNonRealtimeRoomTable.selectAll().count())
            } finally {
                rollback()
                exec("DROP SCHEMA IF EXISTS \"$schema\" CASCADE")
                commit()
            }
        }
    }
}

package osu.mps.data

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.Op
import org.jetbrains.exposed.sql.SqlExpressionBuilder
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.inList
import org.jetbrains.exposed.sql.SqlExpressionBuilder.notInList
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.or
import org.jetbrains.exposed.sql.batchInsert
import org.jetbrains.exposed.sql.andWhere
import org.jetbrains.exposed.sql.deleteWhere
import org.jetbrains.exposed.sql.insertIgnore
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.update
import osu.mps.osu.parser.LazerRoomPage
import osu.mps.osu.parser.LazerRoomSnapshot
import java.time.Instant
import java.sql.Connection

class LazerSyncRepository(
    private val players: PlayerRepository,
    private val countries: CountryRepository,
    private val beatmaps: BeatmapRepository,
    private val beatmapsets: BeatmapsetRepository,
) {
    fun nextRoomId(): Long? = transaction {
        LazerRoomScanStateTable.selectAll().where { LazerRoomScanStateTable.id eq 1 }.singleOrNull()?.get(LazerRoomScanStateTable.nextRoomId)
    }

    /** Reserve IDs and advance the scan position atomically, so deleted queue entries cannot lose progress. */
    fun reserve(start: Long, end: Long) = transaction {
        if (end < start) return@transaction
        LazerRoomParserQueueTable.batchInsert(start..end, ignore = true, shouldReturnGeneratedValues = false) { id ->
            this[LazerRoomParserQueueTable.roomId] = id
            this[LazerRoomParserQueueTable.lastChecked] = Instant.EPOCH
            this[LazerRoomParserQueueTable.status] = "unchecked"
            this[LazerRoomParserQueueTable.lastParsedEventId] = 0
        }
        LazerRoomScanStateTable.upsertCount(arrayOf(end + 1)) { next ->
            this[LazerRoomScanStateTable.id] = 1
            this[LazerRoomScanStateTable.nextRoomId] = next
        }
    }

    private fun eligible(before: Instant, abortedBefore: Instant): Op<Boolean> = SqlExpressionBuilder.run {
        val queue = LazerRoomParserQueueTable
        val http500Reasons = listOf("HTTP 500", "Room snapshot HTTP 500")
        val http500 = (queue.status eq "error") and (queue.errorText inList http500Reasons)
        val other = (queue.status neq "error") or queue.errorText.isNull() or (queue.errorText notInList http500Reasons)
        // `before` is the normal five-minute cutoff, so both queries share the same reference time.
        val http500Before = before.minusSeconds(HTTP_500_RECHECK_DELAY_SECONDS - NORMAL_RECHECK_DELAY_SECONDS)
        ((queue.status neq "game_aborted_recheck") and other and (queue.lastChecked less before)) or
            ((queue.status eq "game_aborted_recheck") and (queue.lastChecked lessEq abortedBefore)) or
            (http500 and (queue.lastChecked lessEq http500Before))
    }

    fun pendingCount(before: Instant, abortedBefore: Instant, excluded: Collection<Long>): Long = transaction {
        val query = LazerRoomParserQueueTable.selectAll().where { eligible(before, abortedBefore) }
        if (excluded.isNotEmpty()) query.andWhere { LazerRoomParserQueueTable.roomId notInList excluded.toList() }
        query.count()
    }

    fun pending(limit: Int, before: Instant, abortedBefore: Instant = Instant.now().minusSeconds(ABORT_RECHECK_DELAY_SECONDS),
                excluded: Collection<Long> = emptyList()): List<LazerRoomParserQueueDto> = transaction {
        if (limit <= 0) return@transaction emptyList()
        val query = LazerRoomParserQueueTable.selectAll().where { eligible(before, abortedBefore) }
        if (excluded.isNotEmpty()) query.andWhere { LazerRoomParserQueueTable.roomId notInList excluded.toList() }
        query.orderBy(LazerRoomParserQueueTable.lastChecked, SortOrder.ASC).limit(limit).map { row ->
                LazerRoomParserQueueDto(row[LazerRoomParserQueueTable.roomId], row[LazerRoomParserQueueTable.lastChecked].toString(),
                    row[LazerRoomParserQueueTable.status], row[LazerRoomParserQueueTable.lastParsedEventId],
                    row[LazerRoomParserQueueTable.errorText], row[LazerRoomParserQueueTable.rawJson])
            }
    }

    fun requestCursor(entry: LazerRoomParserQueueDto): Long = transaction {
        if (entry.status == "game_aborted_recheck") return@transaction entry.lastParsedEventId
        val room = LazerRoomTable.selectAll().where { LazerRoomTable.id eq entry.roomId }.singleOrNull()
        if (room == null || entry.lastParsedEventId < room[LazerRoomTable.lastEventId]) return@transaction entry.lastParsedEventId
        val event = LazerRoomEventTable.selectAll().where {
            (LazerRoomEventTable.roomId eq entry.roomId) and (LazerRoomEventTable.eventType eq LazerEventType.game_started)
        }.orderBy(LazerRoomEventTable.id, SortOrder.DESC).limit(1).singleOrNull()
        event?.get(LazerRoomEventTable.id)?.minus(1)?.coerceAtLeast(0) ?: entry.lastParsedEventId
    }

    /** Clear entries already fully saved by the previous finishing-based implementation. */
    fun removePreviouslyFinished(entry: LazerRoomParserQueueDto): Boolean = transaction {
        if (entry.status != "finishing") return@transaction false
        val queued = LazerRoomParserQueueTable.selectAll().where { LazerRoomParserQueueTable.roomId eq entry.roomId }.singleOrNull()
            ?: return@transaction false
        val room = LazerRoomTable.selectAll().where { LazerRoomTable.id eq entry.roomId }.singleOrNull()
            ?: return@transaction false
        if (queued[LazerRoomParserQueueTable.status] != "finishing" ||
            queued[LazerRoomParserQueueTable.lastParsedEventId] < room[LazerRoomTable.lastEventId] ||
            !isFinishedRoomSnapshot(room[LazerRoomTable.active], room[LazerRoomTable.endsAt], Instant.now())) return@transaction false
        LazerRoomParserQueueTable.deleteWhere { LazerRoomParserQueueTable.roomId eq entry.roomId }
        true
    }

    fun markError(entry: LazerRoomParserQueueDto, reason: String, raw: String?) = transaction {
        updateQueue(entry.copy(lastChecked = Instant.now().toString(), status = "error", errorText = reason, rawJson = raw ?: entry.rawJson))
    }

    fun remove(roomId: Long) = transaction { LazerRoomParserQueueTable.deleteWhere { LazerRoomParserQueueTable.roomId eq roomId } }

    fun deferNonRealtimeRoom(roomId: Long) = transaction {
        LazerNonRealtimeRoomTable.insertIgnore {
            it[LazerNonRealtimeRoomTable.roomId] = roomId
            it[LazerNonRealtimeRoomTable.detectedAt] = Instant.now()
        }
        LazerRoomParserQueueTable.deleteWhere { LazerRoomParserQueueTable.roomId eq roomId }
    }

    private fun updateQueue(entry: LazerRoomParserQueueDto) {
        LazerRoomParserQueueTable.upsertCount(arrayOf(entry)) { e ->
            this[LazerRoomParserQueueTable.roomId] = e.roomId
            this[LazerRoomParserQueueTable.lastChecked] = Instant.parse(e.lastChecked)
            this[LazerRoomParserQueueTable.status] = e.status
            this[LazerRoomParserQueueTable.lastParsedEventId] = e.lastParsedEventId
            this[LazerRoomParserQueueTable.errorText] = e.errorText
            this[LazerRoomParserQueueTable.rawJson] = e.rawJson
        }
    }

    private fun maximumStatisticsId(statistics: JsonObject): Int {
        val int2Values = LazerMaximumStatisticsTable.int2Columns.mapValues { (key, _) ->
            val value = statistics[key]?.jsonPrimitive?.long
            require(value == null || value in Short.MIN_VALUE..Short.MAX_VALUE) { "maximum_statistics.$key out of int2 range: $value" }
            value?.toShort()
        }
        val int4Values = LazerMaximumStatisticsTable.int4Columns.mapValues { (key, _) ->
            val value = statistics[key]?.jsonPrimitive?.long
            require(value == null || value in Int.MIN_VALUE..Int.MAX_VALUE) { "maximum_statistics.$key out of int4 range: $value" }
            value?.toInt()
        }
        require(statistics.keys.all { it in int2Values || it in int4Values }) { "Unknown maximum_statistics fields: ${statistics.keys - int2Values.keys - int4Values.keys}" }

        LazerMaximumStatisticsTable.insertIgnore {
            for ((key, column) in LazerMaximumStatisticsTable.int2Columns) it[column] = int2Values.getValue(key)
            for ((key, column) in LazerMaximumStatisticsTable.int4Columns) it[column] = int4Values.getValue(key)
        }
        return LazerMaximumStatisticsTable.selectAll().where {
            val int2Conditions = LazerMaximumStatisticsTable.int2Columns.map { (key, column) ->
                val value = int2Values.getValue(key)
                if (value == null) column.isNull() else column eq value
            }
            val int4Conditions = LazerMaximumStatisticsTable.int4Columns.map { (key, column) ->
                val value = int4Values.getValue(key)
                if (value == null) column.isNull() else column eq value
            }
            (int2Conditions + int4Conditions).reduce { a, b -> a and b }
        }.single()[LazerMaximumStatisticsTable.id]
    }

    /** The page and durable event cursor are committed as a unit. */
    fun savePage(entry: LazerRoomParserQueueDto, responsePage: LazerRoomPage,
                 snapshot: LazerRoomSnapshot? = null, now: Instant = Instant.now()) = transaction(Connection.TRANSACTION_READ_COMMITTED) {
        val recentAbort = responsePage.events.firstOrNull {
            it.eventType == "game_aborted" && Instant.parse(it.createdAt).plusSeconds(ABORT_RECHECK_DELAY_SECONDS).isAfter(now)
        }
        val page = if (recentAbort == null) responsePage else {
            val events = responsePage.events.takeWhile { it.id <= recentAbort.id }
            val itemIds = events.mapNotNullTo(mutableSetOf()) { it.playlistItemId }
            responsePage.copy(
                events = events,
                items = responsePage.items.filter { it.id in itemIds },
                scores = responsePage.scores.filter { it.playlistItemId in itemIds },
                itemMods = responsePage.itemMods.filter { it.playlistItemId in itemIds },
                scoreMods = responsePage.scoreMods.filter { it.playlistItemId in itemIds },
                lastEventId = events.lastOrNull()?.id,
            )
        }
        val r = snapshot?.room ?: page.room
        require(r.lastEventId >= entry.lastParsedEventId) { "Room last_event_id moved backwards" }
        val existing = LazerRoomTable.selectAll().where { LazerRoomTable.id eq r.id }.singleOrNull()
        require(existing == null || existing[LazerRoomTable.startsAt] == Instant.parse(r.startsAt)) { "Room starts_at changed; refusing to corrupt deltatime" }
        LazerRoomTable.upsertCount(arrayOf(r)) { x ->
            this[LazerRoomTable.id] = x.id; this[LazerRoomTable.name] = x.name; this[LazerRoomTable.description] = x.description
            this[LazerRoomTable.category] = x.category; this[LazerRoomTable.status] = x.status; this[LazerRoomTable.type] = x.type
            this[LazerRoomTable.userId] = x.userId; this[LazerRoomTable.startsAt] = Instant.parse(x.startsAt)
            this[LazerRoomTable.endsAt] = x.endsAt?.let(Instant::parse); this[LazerRoomTable.maxAttempts] = x.maxAttempts
            this[LazerRoomTable.maxParticipants] = x.maxParticipants; this[LazerRoomTable.participantCount] = x.participantCount
            this[LazerRoomTable.channelId] = x.channelId; this[LazerRoomTable.active] = x.active; this[LazerRoomTable.hasPassword] = x.hasPassword
            this[LazerRoomTable.queueMode] = x.queueMode; this[LazerRoomTable.autoSkip] = x.autoSkip; this[LazerRoomTable.pinned] = x.pinned
            this[LazerRoomTable.currentPlaylistItemId] = x.currentPlaylistItemId; this[LazerRoomTable.firstEventId] = x.firstEventId
            this[LazerRoomTable.lastEventId] = x.lastEventId; this[LazerRoomTable.parserVersion] = x.parserVersion
        }
        val allSets = (snapshot?.beatmapsets.orEmpty() + page.beatmapsets).distinctBy { it.id }
        val allMaps = (snapshot?.beatmaps.orEmpty() + page.beatmaps).distinctBy { it.id }
        val allPlayers = snapshot?.players.orEmpty() + page.players
        beatmapsets.upsert(*allSets.toTypedArray())
        val knownSets = allSets.mapTo(mutableSetOf()) { it.id }
        beatmapsets.insertPlaceholders(allMaps.map { it.beatmapsetId }.filter { it !in knownSets })
        beatmaps.upsert(*allMaps.toTypedArray())
        countries.upsert(*allPlayers.mapNotNull { it.country }.toTypedArray())
        players.upsert(*allPlayers.distinctBy { it.id }.toTypedArray())
        LazerPlaylistItemTable.upsertCount(page.items.toTypedArray()) { x ->
            this[LazerPlaylistItemTable.id] = x.id; this[LazerPlaylistItemTable.roomId] = x.roomId; this[LazerPlaylistItemTable.beatmapId] = x.beatmapId
            require(x.rulesetId in Short.MIN_VALUE..Short.MAX_VALUE) { "playlist ruleset_id out of int2 range: ${x.rulesetId}" }
            this[LazerPlaylistItemTable.rulesetId] = x.rulesetId.toShort(); this[LazerPlaylistItemTable.ownerId] = x.ownerId
            this[LazerPlaylistItemTable.playlistOrder] = x.playlistOrder; this[LazerPlaylistItemTable.freestyle] = x.freestyle
            this[LazerPlaylistItemTable.expired] = x.expired; this[LazerPlaylistItemTable.createdDeltatime] = x.createdDeltatime
            this[LazerPlaylistItemTable.playedDeltatime] = x.playedDeltatime; this[LazerPlaylistItemTable.startedDeltatime] = x.startedDeltatime
            this[LazerPlaylistItemTable.roomType] = x.roomType?.let(LazerRoomType::valueOf); this[LazerPlaylistItemTable.slots] = x.slots; this[LazerPlaylistItemTable.teams] = x.teams
        }
        // /rooms includes unplayed playlist items, but does not include game details.
        // Do not overwrite details previously obtained from /events.
        LazerPlaylistItemTable.upsertCount(snapshot?.items.orEmpty().toTypedArray()) { x ->
            this[LazerPlaylistItemTable.id] = x.id; this[LazerPlaylistItemTable.roomId] = x.roomId; this[LazerPlaylistItemTable.beatmapId] = x.beatmapId
            require(x.rulesetId in Short.MIN_VALUE..Short.MAX_VALUE) { "playlist ruleset_id out of int2 range: ${x.rulesetId}" }
            this[LazerPlaylistItemTable.rulesetId] = x.rulesetId.toShort(); this[LazerPlaylistItemTable.ownerId] = x.ownerId
            this[LazerPlaylistItemTable.playlistOrder] = x.playlistOrder; this[LazerPlaylistItemTable.freestyle] = x.freestyle
            this[LazerPlaylistItemTable.expired] = x.expired; this[LazerPlaylistItemTable.createdDeltatime] = x.createdDeltatime
            this[LazerPlaylistItemTable.playedDeltatime] = x.playedDeltatime
        }
        LazerRoomEventTable.upsertCount(page.events.toTypedArray()) { x ->
            this[LazerRoomEventTable.roomId] = x.roomId; this[LazerRoomEventTable.id] = x.id; this[LazerRoomEventTable.eventType] = LazerEventType.valueOf(x.eventType)
            this[LazerRoomEventTable.userId] = x.userId; this[LazerRoomEventTable.playlistItemId] = x.playlistItemId; this[LazerRoomEventTable.deltatime] = x.deltatime
        }
        val maximumIds = page.scores.map { it.maximumStatistics }.distinct().associateWith(::maximumStatisticsId)
        LazerScoreTable.upsertCount(page.scores.toTypedArray()) { x ->
            this[LazerScoreTable.roomId] = x.roomId; this[LazerScoreTable.playlistItemId] = x.playlistItemId; this[LazerScoreTable.id] = x.id
            require(x.soloScoreId == x.id) { "Score solo_score_id differs from id: ${x.id}" }
            require(x.type == "solo_score") { "Unexpected score type: ${x.type}" }
            this[LazerScoreTable.beatmapId] = x.beatmapId; this[LazerScoreTable.userId] = x.userId
            require(x.rulesetId in Short.MIN_VALUE..Short.MAX_VALUE) { "ruleset_id out of int2 range: ${x.rulesetId}" }
            this[LazerScoreTable.rulesetId] = x.rulesetId.toShort(); this[LazerScoreTable.totalScore] = x.totalScore; this[LazerScoreTable.classicTotalScore] = x.classicTotalScore
            this[LazerScoreTable.totalScoreWithoutMods] = x.totalScoreWithoutMods
            this[LazerScoreTable.accuracy] = x.accuracy; this[LazerScoreTable.maxCombo] = x.maxCombo; this[LazerScoreTable.rank] = x.rank
            this[LazerScoreTable.passed] = x.passed; this[LazerScoreTable.pp] = x.pp; this[LazerScoreTable.startedDeltatime] = x.startedDeltatime
            this[LazerScoreTable.endedDeltatime] = x.endedDeltatime
            for ((key, column) in LazerScoreTable.statisticsInt2Columns) {
                val value = x.statistics[key]?.jsonPrimitive?.long
                require(value == null || value in Short.MIN_VALUE..Short.MAX_VALUE) { "statistics.$key out of int2 range: $value" }
                this[column] = value?.toShort()
            }
            for ((key, column) in LazerScoreTable.statisticsInt4Columns) {
                val value = x.statistics[key]?.jsonPrimitive?.long
                require(value == null || value in Int.MIN_VALUE..Int.MAX_VALUE) { "statistics.$key out of int4 range: $value" }
                this[column] = value?.toInt()
            }
            this[LazerScoreTable.maximumStatisticsId] = maximumIds.getValue(x.maximumStatistics)
            this[LazerScoreTable.buildId] = x.buildId
            this[LazerScoreTable.preserve] = x.preserve
            this[LazerScoreTable.processed] = x.processed; this[LazerScoreTable.ranked] = x.ranked; this[LazerScoreTable.hasReplay] = x.hasReplay
            this[LazerScoreTable.isPerfectCombo] = x.isPerfectCombo; this[LazerScoreTable.legacyPerfect] = x.legacyPerfect
            this[LazerScoreTable.replay] = x.replay
        }
        val snapshotItemIds = snapshot?.items.orEmpty().mapTo(mutableSetOf()) { it.id }
        val allItemIds = (page.items.map { it.id } + snapshotItemIds).distinct()
        for (itemId in allItemIds) LazerPlaylistItemModTable.deleteWhere { LazerPlaylistItemModTable.playlistItemId eq itemId }
        val itemMods = page.itemMods.filter { it.playlistItemId !in snapshotItemIds } + snapshot?.itemMods.orEmpty()
        LazerPlaylistItemModTable.upsertCount(itemMods.toTypedArray()) { x ->
            this[LazerPlaylistItemModTable.playlistItemId] = x.playlistItemId; this[LazerPlaylistItemModTable.kind] = x.kind
            this[LazerPlaylistItemModTable.position] = x.position; this[LazerPlaylistItemModTable.acronym] = x.acronym; this[LazerPlaylistItemModTable.settings] = x.settings
        }
        for (score in page.scores) LazerScoreModTable.deleteWhere {
            (LazerScoreModTable.roomId eq score.roomId) and (LazerScoreModTable.playlistItemId eq score.playlistItemId) and (LazerScoreModTable.scoreId eq score.id)
        }
        LazerScoreModTable.upsertCount(page.scoreMods.toTypedArray()) { x ->
            this[LazerScoreModTable.roomId] = x.roomId; this[LazerScoreModTable.playlistItemId] = x.playlistItemId
            this[LazerScoreModTable.scoreId] = x.scoreId; this[LazerScoreModTable.position] = x.position
            this[LazerScoreModTable.acronym] = x.acronym; this[LazerScoreModTable.settings] = x.settings
        }
        if (snapshot != null) {
            val removedIds = LazerPlaylistItemTable.selectAll().where { LazerPlaylistItemTable.roomId eq r.id }
                .map { it[LazerPlaylistItemTable.id] }.filterNot { it in snapshotItemIds }
            if (removedIds.isNotEmpty()) {
                val eventReferences = LazerRoomEventTable.selectAll().where {
                    (LazerRoomEventTable.roomId eq r.id) and (LazerRoomEventTable.playlistItemId inList removedIds)
                }.mapNotNull { it[LazerRoomEventTable.playlistItemId] }
                val scoreReferences = LazerScoreTable.selectAll().where {
                    (LazerScoreTable.roomId eq r.id) and (LazerScoreTable.playlistItemId inList removedIds)
                }.map { it[LazerScoreTable.playlistItemId] }
                val referenced = (eventReferences + scoreReferences).toSet()
                val unreferenced = removedIds.filterNot { it in referenced }
                if (unreferenced.isNotEmpty()) {
                    LazerPlaylistItemModTable.deleteWhere { LazerPlaylistItemModTable.playlistItemId inList unreferenced }
                    LazerPlaylistItemTable.deleteWhere { LazerPlaylistItemTable.id inList unreferenced }
                }
            }
        }
        val cursor = maxOf(entry.lastParsedEventId, page.lastEventId ?: entry.lastParsedEventId)
        val caughtUp = cursor >= r.lastEventId
        if (recentAbort != null) {
            val startId = recentAbort.playlistItemId?.let { itemId ->
                LazerRoomEventTable.selectAll().where {
                    (LazerRoomEventTable.roomId eq r.id) and (LazerRoomEventTable.playlistItemId eq itemId) and
                        (LazerRoomEventTable.eventType eq LazerEventType.game_started) and (LazerRoomEventTable.id less recentAbort.id)
                }.orderBy(LazerRoomEventTable.id, SortOrder.DESC).limit(1).singleOrNull()?.get(LazerRoomEventTable.id)
            }
            val retryCursor = startId?.minus(1)?.coerceAtLeast(0) ?: 0L
            updateQueue(entry.copy(lastChecked = now.toString(), status = "game_aborted_recheck", lastParsedEventId = retryCursor, errorText = null, rawJson = null))
            return@transaction
        }
        val ended = isFinishedRoomSnapshot(r.active, r.endsAt?.let(Instant::parse), now)
        val eventsConfirmEnded = isFinishedRoomSnapshot(page.room.active, page.room.endsAt?.let(Instant::parse), now)
        if (snapshot != null && ended && eventsConfirmEnded && caughtUp) {
            LazerRoomParserQueueTable.deleteWhere { LazerRoomParserQueueTable.roomId eq entry.roomId }
        } else {
            // Retry immediately if there are more events or a final snapshot is still required.
            updateQueue(entry.copy(lastChecked = if (caughtUp && !ended) now.toString() else Instant.EPOCH.toString(),
                status = "ongoing", lastParsedEventId = cursor, errorText = null, rawJson = null))
        }
    }
}

const val ABORT_RECHECK_DELAY_SECONDS = 9L * 60
const val NORMAL_RECHECK_DELAY_SECONDS = 5L * 60
const val HTTP_500_RECHECK_DELAY_SECONDS = 2L * 60 * 60

internal fun isFinishedRoomSnapshot(active: Boolean, endsAt: Instant?, now: Instant): Boolean =
    !active && endsAt != null && !endsAt.isAfter(now)

package osu.mps.data

import org.jetbrains.exposed.sql.ResultRow
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.inList
import org.jetbrains.exposed.sql.SqlExpressionBuilder.notInList
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.alias
import org.jetbrains.exposed.sql.batchInsert
import org.jetbrains.exposed.sql.andWhere
import org.jetbrains.exposed.sql.deleteWhere
import org.jetbrains.exposed.sql.max
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.update
import org.jetbrains.exposed.sql.transactions.transaction
import java.sql.Connection
import java.time.Instant

class StableMatchRepository(private val parserVersion: Short) {
    fun upsert(vararg matches: StableMatchDto): Int = transaction {
        StableMatchTable.upsertCount(matches, onUpdateExclude = listOf(StableMatchTable.parserVersion)) { match ->
            this[StableMatchTable.id] = match.id
            this[StableMatchTable.parserVersion] = parserVersion
            this[StableMatchTable.name] = match.name?.withoutPostgresNul()
            this[StableMatchTable.startTime] = match.startTime.toInstantOrNull()
            this[StableMatchTable.endTime] = match.endTime.toInstantOrNull()
        }
    }

    fun maxId(): Int? = transaction {
        val maxId = StableMatchTable.id.max().alias("max_id")
        StableMatchTable.select(maxId).firstOrNull()?.get(maxId)
    }
}

class StableGameRepository {
    fun upsert(vararg games: StableGameDto): Int = transaction {
        StableGameTable.upsertCount(games) { game ->
            this[StableGameTable.matchId] = game.matchId
            this[StableGameTable.id] = game.id
            this[StableGameTable.eventId] = game.eventId
            this[StableGameTable.startDeltatime] = game.startDeltatime
            this[StableGameTable.endDeltatime] = game.endDeltatime
            this[StableGameTable.mods] = game.mods
            this[StableGameTable.gameMode] = game.gameMode
            this[StableGameTable.beatmapId] = game.beatmapId
            this[StableGameTable.scoringType] = game.scoringType
            this[StableGameTable.teamType] = game.teamType
        }
    }
}

class StableScoreRepository {
    fun upsert(vararg scores: StableScoreDto): Int = transaction {
        StableScoreTable.upsertCount(scores) { score ->
            this[StableScoreTable.matchId] = score.matchId
            this[StableScoreTable.gameId] = score.gameId
            this[StableScoreTable.userId] = score.userId
            this[StableScoreTable.score] = score.score
            this[StableScoreTable.mods] = score.mods
            this[StableScoreTable.maxCombo] = score.maxCombo
            this[StableScoreTable.count100] = score.count100
            this[StableScoreTable.count300] = score.count300
            this[StableScoreTable.count50] = score.count50
            this[StableScoreTable.countGeki] = score.countGeki
            this[StableScoreTable.countKatu] = score.countKatu
            this[StableScoreTable.countMiss] = score.countMiss
            this[StableScoreTable.passed] = score.passed
            this[StableScoreTable.matchSlot] = score.matchSlot
            this[StableScoreTable.matchTeam] = score.matchTeam
            this[StableScoreTable.matchPass] = score.matchPass
        }
    }
}

class StableEventRepository {
    fun upsert(vararg events: StableEventDto): Int = transaction {
        StableEventTable.upsertCount(events) { event ->
            this[StableEventTable.matchId] = event.matchId
            this[StableEventTable.id] = event.id
            this[StableEventTable.type] = event.type
            this[StableEventTable.userId] = event.userId
            this[StableEventTable.deltatime] = event.deltatime
        }
    }
}

class PlayerRepository {
    fun upsert(vararg players: PlayerDto): Int = transaction(Connection.TRANSACTION_READ_COMMITTED) {
        val parsedAt = Instant.now()
        players.sortedBy { it.id }.toTypedArray().groupAdjacentBy { player ->
            listOf(player.username != null, player.countryCode != null, player.avatarUrl != null)
        }.sumOf { group ->
            PlayerTable.upsertCount(group.toTypedArray()) { player ->
                this[PlayerTable.id] = player.id
                player.username?.let { this[PlayerTable.username] = it }
                player.countryCode?.let { this[PlayerTable.countryCode] = it }
                player.avatarUrl?.let { this[PlayerTable.avatarUrl] = it }
                this[PlayerTable.defaultGroup] = player.defaultGroup
                this[PlayerTable.profileColour] = player.profileColour
                this[PlayerTable.profileHue] = player.profileHue
                this[PlayerTable.lastParsedAt] = parsedAt
            }
        }
    }
}

class CountryRepository {
    fun upsert(vararg countries: CountryDto): Int = transaction(Connection.TRANSACTION_READ_COMMITTED) {
        CountryTable.upsertCount(countries.distinctBy { it.code }.sortedBy { it.code }.toTypedArray()) { country ->
            this[CountryTable.code] = country.code
            this[CountryTable.name] = country.name
        }
    }
}

class BeatmapsetRepository {
    fun insertPlaceholders(ids: Collection<Int>) = transaction(Connection.TRANSACTION_READ_COMMITTED) {
        BeatmapsetTable.batchInsert(ids.distinct().sorted(), ignore = true, shouldReturnGeneratedValues = false) { id ->
            this[BeatmapsetTable.id] = id
        }
    }

    fun upsert(vararg beatmapsets: BeatmapsetDto): Int = transaction(Connection.TRANSACTION_READ_COMMITTED) {
        val parsedAt = Instant.now()
        beatmapsets.sortedBy { it.id }.toTypedArray().groupAdjacentBy { beatmapset ->
            listOf(beatmapset.artist != null, beatmapset.artistUnicode != null, beatmapset.title != null,
                beatmapset.titleUnicode != null, beatmapset.creatorId != null, beatmapset.creatorName != null,
                beatmapset.genreId != null, beatmapset.languageId != null, beatmapset.hasTrackId)
        }.sumOf { group ->
            BeatmapsetTable.upsertCount(group.toTypedArray()) { beatmapset ->
                this[BeatmapsetTable.id] = beatmapset.id
                beatmapset.artist?.let { this[BeatmapsetTable.artist] = it }
                beatmapset.artistUnicode?.let { this[BeatmapsetTable.artistUnicode] = it }
                beatmapset.title?.let { this[BeatmapsetTable.title] = it }
                beatmapset.titleUnicode?.let { this[BeatmapsetTable.titleUnicode] = it }
                beatmapset.creatorId?.let { this[BeatmapsetTable.creatorId] = it }
                beatmapset.creatorName?.let { this[BeatmapsetTable.creatorName] = it }
                beatmapset.genreId?.let { this[BeatmapsetTable.genreId] = it }
                beatmapset.languageId?.let { this[BeatmapsetTable.languageId] = it }
                this[BeatmapsetTable.animeCover] = beatmapset.animeCover
                this[BeatmapsetTable.sourceName] = beatmapset.source
                this[BeatmapsetTable.spotlight] = beatmapset.spotlight
                this[BeatmapsetTable.nsfw] = beatmapset.nsfw
                this[BeatmapsetTable.status] = beatmapset.status
                if (beatmapset.hasTrackId) this[BeatmapsetTable.trackId] = beatmapset.trackId
                this[BeatmapsetTable.video] = beatmapset.video
                this[BeatmapsetTable.lastParsedAt] = parsedAt
            }
        }
    }
}

class BeatmapRepository {
    fun upsert(vararg beatmaps: BeatmapDto): Int = transaction(Connection.TRANSACTION_READ_COMMITTED) {
        val parsedAt = Instant.now()
        val withStatus = beatmaps.filter { it.status != null }.sortedBy { it.id }
        if (withStatus.isNotEmpty()) {
            // Lock in a consistent order so concurrent room updates cannot both act on the same old status.
            val previousStatuses = BeatmapTable.selectAll().where { BeatmapTable.id inList withStatus.map { it.id } }
                .orderBy(BeatmapTable.id).forUpdate().associate { it[BeatmapTable.id] to it[BeatmapTable.status] }
            val changed = withStatus.filter { beatmap ->
                val oldStatus = previousStatuses[beatmap.id]
                oldStatus in LEADERBOARD_STATUSES && oldStatus != beatmap.status
            }.map { it.id.toLong() }.distinct()
            if (changed.isNotEmpty()) LazerScoreTable.update({
                (LazerScoreTable.beatmapId inList changed) and (LazerScoreTable.ranked eq true)
            }) { it[LazerScoreTable.ranked] = false }
        }
        BeatmapTable.upsertCount(beatmaps.sortedBy { it.id }.toTypedArray()) { beatmap ->
            this[BeatmapTable.id] = beatmap.id
            this[BeatmapTable.beatmapsetId] = beatmap.beatmapsetId
            this[BeatmapTable.lazerOnly] = beatmap.lazerOnly
            this[BeatmapTable.lastParsedAt] = parsedAt
            beatmap.status?.let { this[BeatmapTable.status] = it }
            beatmap.difficultyRating?.let { this[BeatmapTable.difficultyRating] = it }
            beatmap.version?.let { this[BeatmapTable.version] = it }
            beatmap.mode?.let { this[BeatmapTable.mode] = it }
            beatmap.totalLength?.let { this[BeatmapTable.totalLength] = it }
            beatmap.creatorId?.let { this[BeatmapTable.creatorId] = it }
        }
    }

    private companion object {
        val LEADERBOARD_STATUSES = setOf("qualified", "ranked", "loved", "approved")
    }
}

class StableMatchParserQueueRepository {
    fun readyCount(before: Instant, excluded: Collection<Int>): Long = transaction {
        val query = StableMatchParserQueueTable.selectAll().where { StableMatchParserQueueTable.lastChecked less before }
        if (excluded.isNotEmpty()) query.andWhere { StableMatchParserQueueTable.matchId notInList excluded.toList() }
        query.count()
    }

    fun ready(limit: Int, before: Instant, excluded: Collection<Int>): List<StableMatchParserQueueDto> = transaction {
        if (limit <= 0) return@transaction emptyList()
        val query = StableMatchParserQueueTable.selectAll().where { StableMatchParserQueueTable.lastChecked less before }
        if (excluded.isNotEmpty()) query.andWhere { StableMatchParserQueueTable.matchId notInList excluded.toList() }
        query.orderBy(StableMatchParserQueueTable.lastChecked, SortOrder.ASC).limit(limit).map { row ->
            StableMatchParserQueueDto(row[StableMatchParserQueueTable.matchId], row[StableMatchParserQueueTable.lastChecked].toString(),
                row[StableMatchParserQueueTable.matchStatus], row[StableMatchParserQueueTable.lastParsedEventId],
                row[StableMatchParserQueueTable.errorText], row[StableMatchParserQueueTable.rawJson])
        }
    }
    fun nextMatchId(): Long? = transaction {
        StableMatchScanStateTable.selectAll().where { StableMatchScanStateTable.id eq 1 }
            .singleOrNull()?.get(StableMatchScanStateTable.nextMatchId)
    }

    /** Queue reservations and the scan position must commit together. */
    fun reserve(start: Int, end: Int) = transaction {
        if (end < start) return@transaction
        val checkedAt = Instant.now()
        StableMatchParserQueueTable.batchInsert(start..end, ignore = true, shouldReturnGeneratedValues = false) { id ->
            this[StableMatchParserQueueTable.matchId] = id
            this[StableMatchParserQueueTable.lastChecked] = checkedAt
            this[StableMatchParserQueueTable.matchStatus] = StableMatchParserQueueStatus.UNCHECKED
            this[StableMatchParserQueueTable.lastParsedEventId] = 0L
        }
        StableMatchScanStateTable.upsertCount(arrayOf(end.toLong() + 1)) { next ->
            this[StableMatchScanStateTable.id] = 1
            this[StableMatchScanStateTable.nextMatchId] = next
        }
    }

    fun upsert(vararg entries: StableMatchParserQueueDto): Int = transaction {
        StableMatchParserQueueTable.upsertCount(entries) { entry ->
            this[StableMatchParserQueueTable.matchId] = entry.matchId
            this[StableMatchParserQueueTable.lastChecked] = Instant.parse(entry.lastChecked)
            this[StableMatchParserQueueTable.matchStatus] = entry.matchStatus
            this[StableMatchParserQueueTable.lastParsedEventId] = entry.lastParsedEventId
            this[StableMatchParserQueueTable.errorText] = entry.errorText?.withoutPostgresNul()
            this[StableMatchParserQueueTable.rawJson] = entry.rawJson?.withoutPostgresNul()
        }
    }

    fun remove(matchId: Int) = transaction {
        StableMatchParserQueueTable.deleteWhere { StableMatchParserQueueTable.matchId eq matchId }
    }

    fun maxId(): Int? = transaction {
        val maxId = StableMatchParserQueueTable.matchId.max().alias("max_id")
        StableMatchParserQueueTable.select(maxId).firstOrNull()?.get(maxId)
    }

    fun selectOldestChecked(limit: Int = 100): List<StableMatchParserQueueDto> = transaction {
        StableMatchParserQueueTable.selectAll()
            .orderBy(StableMatchParserQueueTable.lastChecked, SortOrder.ASC)
            .limit(limit)
            .map { row ->
                StableMatchParserQueueDto(
                    matchId = row[StableMatchParserQueueTable.matchId],
                    lastChecked = row[StableMatchParserQueueTable.lastChecked].toString(),
                    matchStatus = row[StableMatchParserQueueTable.matchStatus],
                    lastParsedEventId = row[StableMatchParserQueueTable.lastParsedEventId],
                    errorText = row[StableMatchParserQueueTable.errorText],
                    rawJson = row[StableMatchParserQueueTable.rawJson],
                )
            }
    }
}

class StableMatchTitleChangeRepository {

    fun upsert(vararg entries: StableMatchTitleChangeDto): Int = transaction {
        StableMatchTitleChangeTable.upsertCount(entries) { entry ->
            this[StableMatchTitleChangeTable.matchId] = entry.matchId
            this[StableMatchTitleChangeTable.eventId] = entry.eventId
            this[StableMatchTitleChangeTable.timestamp] = Instant.parse(entry.timestamp)
            this[StableMatchTitleChangeTable.title] = entry.title.withoutPostgresNul()
        }
    }

    fun getLastMatchTitleChange(matchId: Int) = transaction {
        StableMatchTitleChangeTable.selectAll()
            .where { StableMatchTitleChangeTable.matchId eq matchId }
            .orderBy(StableMatchTitleChangeTable.eventId, SortOrder.DESC)
            .limit(1)
            .firstOrNull()
            ?.toMatchTitleChange()
    }

    private fun ResultRow.toMatchTitleChange(): StableMatchTitleChangeDto = StableMatchTitleChangeDto(
        matchId = this[StableMatchTitleChangeTable.matchId],
        eventId = this[StableMatchTitleChangeTable.eventId],
        timestamp = this[StableMatchTitleChangeTable.timestamp].toString(),
        title = this[StableMatchTitleChangeTable.title],
    )
}

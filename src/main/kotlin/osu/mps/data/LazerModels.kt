package osu.mps.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.jetbrains.exposed.sql.Column
import org.jetbrains.exposed.sql.ColumnType
import org.jetbrains.exposed.sql.Table
import org.jetbrains.exposed.sql.javatime.timestamp
import org.postgresql.util.PGobject

/** PostgreSQL JSONB retains mod settings and API data without flattening them. */
internal class JsonbColumnType : ColumnType<JsonElement>() {
    override fun sqlType(): String = "JSONB"

    override fun valueFromDB(value: Any): JsonElement = when (value) {
        is PGobject -> Json.parseToJsonElement(requireNotNull(value.value))
        is String -> Json.parseToJsonElement(value)
        else -> error("Unexpected JSONB value: ${value.javaClass.name}")
    }

    override fun notNullValueToDB(value: JsonElement): Any = PGobject().apply {
        type = "jsonb"
        this.value = value.toString()
    }
}

private fun Table.jsonb(name: String): Column<JsonElement> = registerColumn(name, JsonbColumnType())

/** Keep API identifiers as Long in Kotlin while rejecting values outside PostgreSQL integer range. */
private class Int4AsLongColumnType : ColumnType<Long>() {
    override fun sqlType(): String = "INT"
    override fun valueFromDB(value: Any): Long = when (value) {
        is Number -> value.toLong()
        is String -> value.toLong()
        else -> error("Unexpected integer value: ${value.javaClass.name}")
    }
    override fun notNullValueToDB(value: Long): Any = Math.toIntExact(value)
}

private fun Table.int4Long(name: String): Column<Long> = registerColumn(name, Int4AsLongColumnType())

/** pguint's native unsigned 16-bit integer, represented as Int in Kotlin. */
internal class UInt2AsIntColumnType : ColumnType<Int>() {
    override fun sqlType(): String = "uint2"
    override fun valueFromDB(value: Any): Int = when (value) {
        is Number -> value.toInt()
        is String -> value.toInt()
        is PGobject -> requireNotNull(value.value).toInt()
        else -> error("Unexpected uint2 value: ${value.javaClass.name}")
    }
    override fun notNullValueToDB(value: Int): Any {
        require(value in 0..65535) { "playlist_order out of uint2 range: $value" }
        return PGobject().apply { type = "uint2"; this.value = value.toString() }
    }
}

object PgUIntExtension : RawDdl(
    create = listOf("CREATE EXTENSION IF NOT EXISTS uint"),
    drop = listOf("DROP EXTENSION IF EXISTS uint"),
)

enum class LazerEventType { game_started, game_aborted, game_completed, host_changed, player_joined, player_kicked, player_left, room_created, room_disbanded }
enum class LazerRoomType { head_to_head, team_versus, matchmaking, ranked_play }

object LazerEventTypeEnumDdl : RawDdl(
    create = listOf("DO \$\$ BEGIN CREATE TYPE lazer_event_type AS ENUM ('game_started', 'game_aborted', 'game_completed', 'host_changed', 'player_joined', 'player_kicked', 'player_left', 'room_created', 'room_disbanded'); EXCEPTION WHEN duplicate_object THEN NULL; END \$\$"),
    drop = listOf("DROP TYPE IF EXISTS lazer_event_type"),
)

object LazerRoomTypeEnumDdl : RawDdl(
    create = listOf("DO \$\$ BEGIN CREATE TYPE lazer_room_type AS ENUM ('head_to_head', 'team_versus', 'matchmaking', 'ranked_play'); EXCEPTION WHEN duplicate_object THEN NULL; END \$\$"),
    drop = listOf("DROP TYPE IF EXISTS lazer_room_type"),
)

object LazerScoreRankEnumDdl : RawDdl(
    create = listOf("DO \$\$ BEGIN CREATE TYPE lazer_score_rank AS ENUM ('XH', 'X', 'SH', 'S', 'A', 'B', 'C', 'D', 'F'); EXCEPTION WHEN duplicate_object THEN NULL; END \$\$"),
    drop = listOf("DROP TYPE IF EXISTS lazer_score_rank"),
)

object LazerRoomTable : Table("lazer_room") {
    val id = int4Long("id")
    val name = text("name")
    val description = text("description").nullable()
    val category = text("category")
    val status = text("status")
    val type = text("type")
    val userId = int4Long("user_id")
    val startsAt = timestamp("starts_at")
    val endsAt = timestamp("ends_at").nullable()
    val maxAttempts = integer("max_attempts").nullable()
    val maxParticipants = integer("max_participants").nullable()
    val participantCount = integer("participant_count")
    val channelId = long("channel_id").nullable()
    val active = bool("active")
    val hasPassword = bool("has_password")
    val queueMode = text("queue_mode")
    val autoSkip = bool("auto_skip")
    val pinned = bool("pinned")
    val currentPlaylistItemId = int4Long("current_playlist_item_id").nullable()
    val firstEventId = long("first_event_id")
    val lastEventId = long("last_event_id")
    val parserVersion = short("parser_version")

    override val primaryKey = PrimaryKey(id)
}

object LazerPlaylistItemTable : Table("lazer_playlist_item") {
    val id = int4Long("id")
    val roomId = int4Long("room_id").references(LazerRoomTable.id)
    val beatmapId = int4Long("beatmap_id")
    val rulesetId = short("ruleset_id")
    val ownerId = int4Long("owner_id")
    val playlistOrder = registerColumn("playlist_order", UInt2AsIntColumnType()).nullable()
    val freestyle = bool("freestyle")
    val expired = bool("expired")
    val createdDeltatime = integer("created_deltatime")
    val playedDeltatime = integer("played_deltatime").nullable()
    val startedDeltatime = integer("started_deltatime").nullable()
    val roomType = customEnumeration("room_type", "lazer_room_type", { LazerRoomType.valueOf(it as String) },
        { value -> PGobject().apply { type = "lazer_room_type"; this.value = value.name } }).nullable()
    val slots = jsonb("slots").nullable()
    val teams = jsonb("teams").nullable()

    override val primaryKey = PrimaryKey(id)
}

object LazerRoomEventTable : Table("lazer_room_event") {
    val roomId = int4Long("room_id").references(LazerRoomTable.id)
    val id = long("id")
    val eventType = customEnumeration("event_type", "lazer_event_type", { LazerEventType.valueOf(it as String) },
        { value -> PGobject().apply { type = "lazer_event_type"; this.value = value.name } })
    val userId = int4Long("user_id").nullable()
    val playlistItemId = int4Long("playlist_item_id").references(LazerPlaylistItemTable.id).nullable()
    val deltatime = integer("deltatime")

    override val primaryKey = PrimaryKey(roomId, id)
}

object LazerMaximumStatisticsTable : Table("lazer_maximum_statistics") {
    val id = integer("id").autoIncrement()
    val ok = short("ok").nullable()
    val meh = short("meh").nullable()
    val miss = short("miss").nullable()
    val great = integer("great").nullable()
    val ignoreHit = integer("ignore_hit").nullable()
    val ignoreMiss = short("ignore_miss").nullable()
    val largeBonus = integer("large_bonus").nullable()
    val smallBonus = integer("small_bonus").nullable()
    val largeTickHit = integer("large_tick_hit").nullable()
    val sliderTailHit = integer("slider_tail_hit").nullable()
    val largeTickMiss = short("large_tick_miss").nullable()
    val good = short("good").nullable()
    val perfect = integer("perfect").nullable()
    val comboBreak = short("combo_break").nullable()
    val smallTickHit = integer("small_tick_hit").nullable()
    val smallTickMiss = short("small_tick_miss").nullable()
    val int4Columns = mapOf(
        "great" to great,
        "large_bonus" to largeBonus,
        "large_tick_hit" to largeTickHit,
        "ignore_hit" to ignoreHit,
        "small_bonus" to smallBonus,
        "perfect" to perfect,
        "small_tick_hit" to smallTickHit,
        "slider_tail_hit" to sliderTailHit,
    )
    val int2Columns = mapOf(
        "ok" to ok,
        "meh" to meh,
        "miss" to miss,
        "ignore_miss" to ignoreMiss,
        "large_tick_miss" to largeTickMiss,
        "good" to good,
        "combo_break" to comboBreak,
        "small_tick_miss" to smallTickMiss,
    )
    override val primaryKey = PrimaryKey(id)
}

object LazerMaximumStatisticsUniqueIndex : RawDdl(
    create = listOf("CREATE UNIQUE INDEX IF NOT EXISTS lazer_maximum_statistics_values_uidx ON lazer_maximum_statistics (ok, meh, miss, great, ignore_hit, ignore_miss, large_bonus, small_bonus, large_tick_hit, slider_tail_hit, large_tick_miss, good, perfect, combo_break, small_tick_hit, small_tick_miss) NULLS NOT DISTINCT"),
    drop = listOf("DROP INDEX IF EXISTS lazer_maximum_statistics_values_uidx"),
)

// Final snapshots reconcile playlist entries by room, including previously removed items.
object LazerPlaylistItemRoomIndex : RawDdl(
    create = listOf("CREATE INDEX IF NOT EXISTS lazer_playlist_item_room_idx ON lazer_playlist_item (room_id)"),
    drop = listOf("DROP INDEX IF EXISTS lazer_playlist_item_room_idx"),
)

object LazerRankedScoreBeatmapIndex : RawDdl(
    create = listOf("CREATE INDEX IF NOT EXISTS lazer_score_ranked_beatmap_idx ON lazer_score (beatmap_id) WHERE ranked"),
    drop = listOf("DROP INDEX IF EXISTS lazer_score_ranked_beatmap_idx"),
)

object LazerScoreTable : Table("lazer_score") {
    val roomId = int4Long("room_id").references(LazerRoomTable.id)
    val playlistItemId = int4Long("playlist_item_id").references(LazerPlaylistItemTable.id)
    val id = long("id")
    val beatmapId = int4Long("beatmap_id")
    val userId = int4Long("user_id")
    val rulesetId = short("ruleset_id")
    val totalScore = int4Long("total_score")
    val classicTotalScore = long("classic_total_score").nullable()
    val totalScoreWithoutMods = int4Long("total_score_without_mods").nullable()
    val accuracy = double("accuracy")
    val maxCombo = integer("max_combo")
    val rank = customEnumeration("rank", "lazer_score_rank", { LazerScoreRank.valueOf(it as String) },
        { rank -> PGobject().apply { type = "lazer_score_rank"; value = rank.name } })
    val passed = bool("passed")
    val pp = double("pp").nullable()
    val startedDeltatime = integer("started_deltatime").nullable()
    val endedDeltatime = integer("ended_deltatime").nullable()
    val statisticsOk = short("statistics_ok").nullable()
    val statisticsMeh = short("statistics_meh").nullable()
    val statisticsMiss = integer("statistics_miss").nullable()
    val statisticsGreat = integer("statistics_great").nullable()
    val statisticsIgnoreHit = integer("statistics_ignore_hit").nullable()
    val statisticsIgnoreMiss = integer("statistics_ignore_miss").nullable()
    val statisticsLargeBonus = short("statistics_large_bonus").nullable()
    val statisticsSmallBonus = short("statistics_small_bonus").nullable()
    val statisticsLargeTickHit = short("statistics_large_tick_hit").nullable()
    val statisticsSliderTailHit = short("statistics_slider_tail_hit").nullable()
    val statisticsLargeTickMiss = integer("statistics_large_tick_miss").nullable()
    val statisticsGood = integer("statistics_good").nullable()
    val statisticsPerfect = integer("statistics_perfect").nullable()
    val statisticsComboBreak = short("statistics_combo_break").nullable()
    val statisticsSmallTickHit = short("statistics_small_tick_hit").nullable()
    val statisticsSmallTickMiss = short("statistics_small_tick_miss").nullable()
    val statisticsInt4Columns = mapOf(
        "good" to statisticsGood,
        "miss" to statisticsMiss,
        "great" to statisticsGreat,
        "perfect" to statisticsPerfect,
        "ignore_miss" to statisticsIgnoreMiss,
        "ignore_hit" to statisticsIgnoreHit,
        "large_tick_miss" to statisticsLargeTickMiss,
    )
    val statisticsInt2Columns = mapOf(
        "ok" to statisticsOk,
        "meh" to statisticsMeh,
        "large_bonus" to statisticsLargeBonus,
        "small_bonus" to statisticsSmallBonus,
        "large_tick_hit" to statisticsLargeTickHit,
        "slider_tail_hit" to statisticsSliderTailHit,
        "combo_break" to statisticsComboBreak,
        "small_tick_hit" to statisticsSmallTickHit,
        "small_tick_miss" to statisticsSmallTickMiss,
    )
    val maximumStatisticsId = integer("maximum_statistics_id").references(LazerMaximumStatisticsTable.id)
    val buildId = int4Long("build_id").nullable()
    val preserve = bool("preserve")
    val processed = bool("processed")
    val ranked = bool("ranked")
    val hasReplay = bool("has_replay")
    val isPerfectCombo = bool("is_perfect_combo")
    val legacyPerfect = bool("legacy_perfect")
    val replay = bool("replay")

    override val primaryKey = PrimaryKey(roomId, playlistItemId, id)
}

/** kind distinguishes required and allowed mods; position preserves the API array. */
object LazerPlaylistItemModTable : Table("lazer_playlist_item_mod") {
    val playlistItemId = int4Long("playlist_item_id").references(LazerPlaylistItemTable.id)
    val kind = text("kind")
    val position = integer("position")
    val acronym = text("acronym")
    val settings = jsonb("settings").nullable()

    override val primaryKey = PrimaryKey(playlistItemId, kind, position)
}

object LazerScoreModTable : Table("lazer_score_mod") {
    val roomId = int4Long("room_id")
    val playlistItemId = int4Long("playlist_item_id")
    val scoreId = long("score_id")
    val position = integer("position")
    val acronym = text("acronym")
    val settings = jsonb("settings").nullable()

    override val primaryKey = PrimaryKey(roomId, playlistItemId, scoreId, position)

    init {
        foreignKey(roomId, playlistItemId, scoreId, target = LazerScoreTable.primaryKey)
    }
}

object LazerRoomParserQueueTable : Table("lazer_room_parser_queue") {
    val roomId = int4Long("room_id")
    val lastChecked = timestamp("last_checked")
    val status = text("status")
    val lastParsedEventId = long("last_parsed_event_id")
    val errorText = text("error_text").nullable()
    val rawJson = text("raw_json").nullable()

    override val primaryKey = PrimaryKey(roomId)
}

/** Rooms rejected by the realtime events endpoint, kept for a future parser. */
object LazerNonRealtimeRoomTable : Table("lazer_non_realtime_room") {
    val roomId = int4Long("room_id")
    val detectedAt = timestamp("detected_at")

    override val primaryKey = PrimaryKey(roomId)
}

/** Durable scan position, independent of completed or missing room records. */
object LazerRoomScanStateTable : Table("lazer_room_scan_state") {
    val id = integer("id")
    val nextRoomId = long("next_room_id")
    override val primaryKey = PrimaryKey(id)
}

package osu.mps.osu.parser

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import osu.mps.core.json.JsonCursor
import osu.mps.core.json.requireEnum
import osu.mps.data.*
import java.time.Duration
import java.time.Instant

data class LazerRoomPage(
    val room: LazerRoomDto,
    val events: List<LazerRoomEventDto>,
    val items: List<LazerPlaylistItemDto>,
    val scores: List<LazerScoreDto>,
    val itemMods: List<LazerPlaylistItemModDto>,
    val scoreMods: List<LazerScoreModDto>,
    val players: List<PlayerDto>,
    val beatmaps: List<BeatmapDto>,
    val beatmapsets: List<BeatmapsetDto>,
    val lastEventId: Long?,
)

class LazerRoomParser(private val parserVersion: Short) {
    fun parse(body: String, expectedRoomId: Long, after: Long): LazerRoomPage {
        val root = JsonCursor.root(Json.parseToJsonElement(body))
        val r = root["room"]
        val roomId = r["id"].requireLong()
        require(roomId == expectedRoomId) { "Room id does not match request" }
        val start = r["starts_at"].requireString()
        val base = Instant.parse(start)
        fun delta(value: String): Int = Math.toIntExact(Duration.between(base, Instant.parse(value)).seconds)
        val room = LazerRoomDto(
            id = roomId, name = r["name"].requireString(), description = r["description"].contentOrNull,
            category = r["category"].requireString(), status = r["status"].requireString(), type = r["type"].requireString(),
            userId = r["user_id"].requireLong(), startsAt = start, endsAt = r["ends_at"].contentOrNull,
            maxAttempts = r["max_attempts"].intOrNull, maxParticipants = r["max_participants"].intOrNull,
            participantCount = r["participant_count"].requireInt(), channelId = r["channel_id"].longOrNull,
            active = r["active"].requireBoolean(), hasPassword = r["has_password"].requireBoolean(),
            queueMode = r["queue_mode"].requireString(), autoSkip = r["auto_skip"].requireBoolean(), pinned = r["pinned"].requireBoolean(),
            currentPlaylistItemId = root["current_playlist_item_id"].longOrNull,
            firstEventId = root["first_event_id"].requireLong(), lastEventId = root["last_event_id"].requireLong(), parserVersion = parserVersion,
        )
        val events = root["events"].mapArray { e ->
            LazerRoomEventDto(roomId, e["id"].requireLong(), e["event_type"].requireString(), e["user_id"].longOrNull,
                e["playlist_item_id"].longOrNull, delta(e["created_at"].requireString()), e["created_at"].requireString())
        }
        require(events.zipWithNext().all { (a, b) -> a.id < b.id } && events.all { it.id > after }) { "Events are not ordered after the requested cursor" }
        require(events.lastOrNull()?.id?.let { it <= room.lastEventId } != false) { "Event id exceeds last_event_id" }
        val itemMods = mutableListOf<LazerPlaylistItemModDto>()
        val scoreMods = mutableListOf<LazerScoreModDto>()
        val scores = mutableListOf<LazerScoreDto>()
        val items = root["playlist_items"].mapArray { item ->
            val id = item["id"].requireLong()
            require(item["room_id"].requireLong() == roomId) { "Playlist item room_id mismatch" }
            for (kind in listOf("required", "allowed")) {
                item["${kind}_mods"].mapArray { it }.forEachIndexed { index, mod ->
                    itemMods.add(LazerPlaylistItemModDto(id, kind, index, mod["acronym"].requireString(), mod.opt("settings")?.jsonObject))
                }
            }
            item["scores"].mapArray { it }.forEach { score ->
                val scoreId = score["id"].requireLong()
                require(score["solo_score_id"].requireLong() == scoreId) { "Score solo_score_id differs from id: $scoreId" }
                require(score["type"].requireString() == "solo_score") { "Unexpected score type" }
                require(score["room_id"].requireLong() == roomId && score["playlist_item_id"].requireLong() == id) { "Score room or playlist item mismatch" }
                score["mods"].mapArray { it }.forEachIndexed { index, mod ->
                    scoreMods.add(LazerScoreModDto(roomId, id, scoreId, index, mod["acronym"].requireString(), mod.opt("settings")?.jsonObject))
                }
                scores.add(LazerScoreDto(
                    roomId = roomId, playlistItemId = id, id = scoreId, soloScoreId = score["solo_score_id"].longOrNull,
                    beatmapId = score["beatmap_id"].requireLong(), userId = score["user_id"].requireLong(), rulesetId = score["ruleset_id"].requireInt(),
                    totalScore = score["total_score"].requireLong(), classicTotalScore = score["classic_total_score"].longOrNull,
                    totalScoreWithoutMods = score.opt("total_score_without_mods")?.longOrNull,
                    accuracy = requireNotNull(score["accuracy"].doubleOrNull), maxCombo = score["max_combo"].requireInt(), rank = LazerScoreRank.valueOf(score["rank"].requireString()),
                    passed = score["passed"].requireBoolean(), pp = score["pp"].doubleOrNull,
                    startedDeltatime = score["started_at"].contentOrNull?.let(::delta), endedDeltatime = score["ended_at"].contentOrNull?.let(::delta),
                    statistics = score["statistics"].requireObject(), maximumStatistics = score["maximum_statistics"].requireObject(),
                    buildId = score["build_id"].longOrNull,
                    type = score["type"].requireString(), preserve = score["preserve"].requireBoolean(), processed = score["processed"].requireBoolean(),
                    ranked = score["ranked"].requireBoolean(), hasReplay = score["has_replay"].requireBoolean(),
                    isPerfectCombo = score["is_perfect_combo"].requireBoolean(), legacyPerfect = score["legacy_perfect"].requireBoolean(),
                    replay = score["replay"].requireBoolean(),
                ))
            }
            val details = item["details"]
            LazerPlaylistItemDto(id, roomId, item["beatmap_id"].requireLong(), item["ruleset_id"].requireInt(), item["owner_id"].requireLong(),
                item["playlist_order"].intOrNull, item["freestyle"].requireBoolean(), item["expired"].requireBoolean(),
                delta(item["created_at"].requireString()), item["played_at"].contentOrNull?.let(::delta),
                details["started_at"].contentOrNull?.let(::delta), details["room_type"].requireString(), details.opt("slots")?.jsonObject,
                details.opt("teams")?.takeUnless { it.isNull }?.element)
        }
        val itemIds = items.map { it.id }.toSet()
        require(itemIds.size == items.size && events.all { it.playlistItemId == null || it.playlistItemId in itemIds }) { "Missing or duplicate playlist item in page" }
        val players = root["users"].mapArray { u ->
            PlayerDto(u["id"].requireInt(), u["username"].contentOrNull, u["country_code"].contentOrNull, u["avatar_url"].contentOrNull,
                u["default_group"].contentOrNull, u["profile_colour"].contentOrNull, u["profile_hue"].intOrNull,
                u["country"].takeUnless { it.isNull }?.let { CountryDto(it["code"].requireString(), it["name"].requireString()) })
        }
        val beatmaps = root["beatmaps"].mapArray { b ->
            BeatmapDto(id = b["id"].requireInt(), beatmapsetId = b["beatmapset_id"].requireInt(), status = b["status"].requireString(),
                difficultyRating = b["difficulty_rating"].floatOrNull, version = b["version"].requireString(),
                mode = b["mode"].requireEnum(GameMode.Companion::dbValueOf), totalLength = b["total_length"].requireInt(),
                creatorId = b["user_id"].requireInt(), lazerOnly = b["lazer_only"].requireBoolean())
        }
        val sets = root["beatmapsets"].mapArray { b ->
            BeatmapsetDto(id = b["id"].requireInt(), artist = b["artist"].contentOrNull, artistUnicode = b["artist_unicode"].contentOrNull,
                title = b["title"].contentOrNull, titleUnicode = b["title_unicode"].contentOrNull, creatorId = b["user_id"].intOrNull,
                creatorName = b["creator"].contentOrNull, genreId = b["genre_id"].intOrNull, languageId = b["language_id"].intOrNull,
                animeCover = b["anime_cover"].requireBoolean(), source = b["source"].requireString(), spotlight = b["spotlight"].requireBoolean(),
                nsfw = b["nsfw"].requireBoolean(), status = b["status"].requireString(), trackId = b["track_id"].intOrNull,
                hasTrackId = true, video = b["video"].requireBoolean())
        }
        return LazerRoomPage(room, events, items, scores, itemMods, scoreMods, players, beatmaps, sets, events.lastOrNull()?.id)
    }
}

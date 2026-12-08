package osu.mps.osu.parser

import kotlinx.serialization.json.Json
import osu.mps.core.json.JsonCursor
import osu.mps.core.json.requireEnum
import osu.mps.data.*
import java.time.Duration
import java.time.Instant

data class LazerRoomSnapshot(
    val room: LazerRoomDto,
    val items: List<LazerPlaylistItemDto>,
    val itemMods: List<LazerPlaylistItemModDto>,
    val players: List<PlayerDto>,
    val beatmaps: List<BeatmapDto>,
    val beatmapsets: List<BeatmapsetDto>,
)

class LazerRoomSnapshotParser {
    fun parse(body: String, previous: LazerRoomDto): LazerRoomSnapshot {
        val root = JsonCursor.root(Json.parseToJsonElement(body))
        require(root["id"].requireLong() == previous.id) { "Room snapshot id mismatch" }
        val startsAt = root["starts_at"].requireString()
        require(Instant.parse(startsAt) == Instant.parse(previous.startsAt)) { "Room starts_at differs between responses" }
        fun delta(s: String): Int = Math.toIntExact(Duration.between(Instant.parse(startsAt), Instant.parse(s)).seconds)
        val room = previous.copy(name = root["name"].requireString(), description = root["description"].contentOrNull,
            category = root["category"].requireString(), status = root["status"].requireString(), type = root["type"].requireString(),
            userId = root["user_id"].requireLong(), endsAt = root["ends_at"].contentOrNull, maxAttempts = root["max_attempts"].intOrNull,
            maxParticipants = root["max_participants"].intOrNull, participantCount = root["participant_count"].requireInt(),
            channelId = root["channel_id"].longOrNull, active = root["active"].requireBoolean(), hasPassword = root["has_password"].requireBoolean(),
            queueMode = root["queue_mode"].requireString(), autoSkip = root["auto_skip"].requireBoolean(), pinned = root["pinned"].requireBoolean())
        fun player(u: JsonCursor): PlayerDto = PlayerDto(u["id"].requireInt(), u["username"].contentOrNull,
            u["country_code"].contentOrNull, u["avatar_url"].contentOrNull, u["default_group"].contentOrNull,
            u["profile_colour"].contentOrNull, u["profile_hue"].intOrNull,
            u.opt("country")?.takeUnless { it.isNull }?.let { CountryDto(it["code"].requireString(), it["name"].requireString()) })
        val users = mutableListOf<PlayerDto>()
        root["host"].takeUnless { it.isNull }?.let { users.add(player(it)) }
        users.addAll(root["recent_participants"].mapArray(::player))
        val maps = mutableListOf<BeatmapDto>()
        val sets = mutableListOf<BeatmapsetDto>()
        val mods = mutableListOf<LazerPlaylistItemModDto>()
        val items = root["playlist"].mapArray { x ->
            val id = x["id"].requireLong()
            require(x["room_id"].requireLong() == previous.id) { "Playlist item room_id mismatch" }
            for (kind in listOf("required", "allowed")) x["${kind}_mods"].mapArray { it }.forEachIndexed { pos, mod ->
                mods.add(LazerPlaylistItemModDto(id, kind, pos, mod["acronym"].requireString(), mod.opt("settings")?.jsonObject))
            }
            x["beatmap"].takeUnless { it.isNull }?.let { b ->
                maps.add(BeatmapDto(id = b["id"].requireInt(), beatmapsetId = b["beatmapset_id"].requireInt(), status = b["status"].requireString(),
                    difficultyRating = b["difficulty_rating"].floatOrNull, version = b["version"].requireString(), mode = b["mode"].requireEnum(GameMode.Companion::dbValueOf),
                    totalLength = b["total_length"].requireInt(), creatorId = b["user_id"].requireInt(), lazerOnly = b["lazer_only"].requireBoolean()))
                b["beatmapset"].takeUnless { it.isNull }?.let { s ->
                    sets.add(BeatmapsetDto(id = s["id"].requireInt(), artist = s["artist"].contentOrNull, artistUnicode = s["artist_unicode"].contentOrNull,
                        title = s["title"].contentOrNull, titleUnicode = s["title_unicode"].contentOrNull, creatorId = s["user_id"].intOrNull,
                        creatorName = s["creator"].contentOrNull, genreId = s["genre_id"].intOrNull, languageId = s["language_id"].intOrNull,
                        animeCover = s["anime_cover"].requireBoolean(), source = s["source"].requireString(), spotlight = s["spotlight"].requireBoolean(),
                        nsfw = s["nsfw"].requireBoolean(), status = s["status"].requireString(), trackId = s["track_id"].intOrNull,
                        hasTrackId = true, video = s["video"].requireBoolean()))
                }
            }
            LazerPlaylistItemDto(id, previous.id, x["beatmap_id"].requireLong(), x["ruleset_id"].requireInt(), x["owner_id"].requireLong(),
                x["playlist_order"].intOrNull, x["freestyle"].requireBoolean(), x["expired"].requireBoolean(),
                delta(x["created_at"].requireString()), x["played_at"].contentOrNull?.let(::delta), null, null, null, null)
        }
        require(items.map { it.id }.toSet().size == items.size) { "Duplicate playlist item in room snapshot" }
        return LazerRoomSnapshot(room, items, mods, users, maps, sets)
    }
}

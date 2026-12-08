package osu.mps.osu.parser

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import osu.mps.core.json.JsonCursor
import osu.mps.core.json.JsonCursorException
import osu.mps.core.json.get
import osu.mps.core.json.longOrNull
import osu.mps.core.json.requireEnum
import osu.mps.core.minus
import osu.mps.core.toInstant
import osu.mps.data.BeatmapDto
import osu.mps.data.BeatmapsetDto
import osu.mps.data.CountryDto
import osu.mps.data.StableEventDto
import osu.mps.data.StableEventType
import osu.mps.data.StableGameDto
import osu.mps.data.GameMode
import osu.mps.data.StableMatchDto
import osu.mps.data.StableMatchTeam
import osu.mps.data.StableMatchTitleChangeDto
import osu.mps.data.PlayerDto
import osu.mps.data.StableScoreDto
import osu.mps.data.StableScoringType
import osu.mps.data.StableTeamType
import osu.mps.data.modsListToInt
import osu.mps.data.withoutPostgresNul
import osu.mps.osu.StableGetMatchResult

class StableMatchParser(val jsonText: String, val lastParsedMatchTitle: String?) {

    val json = Json { ignoreUnknownKeys = true }

    fun parse(): StableGetMatchResult {
        val jsonObject = json.parseToJsonElement(jsonText)

        if (jsonObject !is JsonObject || jsonObject.isEmpty()) {
            return StableGetMatchResult.Failure("Invalid json", jsonText)
        }

        try {
            val jsonCursor = JsonCursor.root(jsonObject)
            val match = parseMatch(jsonCursor)
            val events = parseEvents(jsonCursor, match)
            val games = parseGames(jsonCursor, match)
            val jsonEventsCount = jsonObject["events"]?.jsonArray?.count() ?: 0
            if (jsonEventsCount != games.size + events.size) {
                return StableGetMatchResult.Failure("Events parsing error: parsed events count hasnt match json events count", jsonText)
            }
            val scores = parseScores(jsonCursor, games)
            val players = parsePlayers(jsonCursor)
            val beatmapsets = parseBeatmapsets(jsonCursor)
            val beatmaps = parseBeatmaps(jsonCursor)
            val titleChanges = parseMatchTitleChanges(jsonCursor)
            val lastEventId = parseLastEventId(jsonCursor)
            val isReachedEnd = calculateIsReachedEnd(jsonCursor)

            return StableGetMatchResult.Success(
                match = match,
                games = games,
                scores = scores,
                events = events,
                players = players,
                beatmapsets = beatmapsets,
                beatmaps = beatmaps,
                matchTitleChanges = titleChanges,
                lastParsedEventId = lastEventId,
                isReachedEnd = isReachedEnd
            )
        } catch (e: JsonCursorException) {
            return StableGetMatchResult.Failure(e.message ?: "JSON parse error", jsonText)
        } catch (e: ResultFailureException) {
            return e.result
        } catch (e: Exception) {
            return StableGetMatchResult.Failure(e.message ?: "Unknown error", jsonText)
        }
    }

    private fun parseMatch(jsonCursor: JsonCursor): StableMatchDto {
        val match = jsonCursor["match"]
        return StableMatchDto(
            id = match["id"].requireInt(),
            name = match["name"].contentOrNull,
            startTime = match["start_time"].requireString(),
            endTime = match["end_time"].contentOrNull,
        )
    }

    private fun parseEvents(jsonCursor: JsonCursor, match: StableMatchDto): List<StableEventDto> {
        return jsonCursor["events"].mapNotNullArray { event ->
            if (event.containsKey("game")) return@mapNotNullArray null

            StableEventDto(
                matchId = match.id,
                id = event["id"].requireLong(),
                type = event["detail"]["type"].requireEnum(StableEventType.Companion::dbValueOf),
                userId = event["user_id"].intOrNull,
                deltatime = (event["timestamp"].requireInstant() - match.startTime.toInstant()).epochSecond.toInt()
            )
        }
    }

    private fun parseGames(jsonCursor: JsonCursor, match: StableMatchDto): List<StableGameDto> {
        return jsonCursor["events"].mapNotNullArray { event ->
            if (!event.containsKey("game")) return@mapNotNullArray null

            val game = event["game"]

            StableGameDto(
                matchId = match.id,
                id = game["id"].requireLong(),
                eventId = event["id"].requireLong(),
                startDeltatime = (game["start_time"].requireInstant() - match.startTime.toInstant()).epochSecond.toInt(),
                endDeltatime = game["end_time"].instantOrNull?.minus(game["start_time"].requireInstant())?.epochSecond?.toInt(),
                mods = game["mods"].mapArray(JsonCursor::requireString).let(::modsListToInt)
                    .orThrowFailureException("Unknown mods"),
                gameMode = game["mode"].requireEnum(GameMode.Companion::dbValueOf),
                beatmapId = game["beatmap_id"].requireInt(),
                scoringType = game["scoring_type"].requireEnum(StableScoringType.Companion::dbValueOf),
                teamType = game["team_type"].requireEnum(StableTeamType.Companion::dbValueOf),
            )
        }
    }

    private fun parseScores(jsonCursor: JsonCursor, games: List<StableGameDto>): List<StableScoreDto> {
        val gamesJson = jsonCursor["events"].filterArray { it.containsKey("game") }
        if (gamesJson.count() != games.size) throw ResultFailureException(StableGetMatchResult.Failure("Games sizes dont match while parsing scores", jsonText))

        return gamesJson.flatMap { gameJson ->
            val game = games.find { it.id == gameJson["game"]["id"].requireLong() }.orThrowFailureException("Game not found while parsing scores")
            gameJson["game"]["scores"].mapArray { score ->
                val statistics = score["statistics"]
                val matchInfo = score["match"]

                StableScoreDto(
                    matchId = game.matchId,
                    gameId = game.id,
                    userId = score["user_id"].requireInt(),
                    score = score["score"].requireInt(),
                    mods = score["mods"].mapArray(JsonCursor::requireString).let(::modsListToInt)
                        .orThrowFailureException("Unknown mods"),
                    maxCombo = score["max_combo"].requireShort(),
                    count100 = statistics["count_100"].requireShort(),
                    count300 = statistics["count_300"].requireShort(),
                    count50 = statistics["count_50"].requireShort(),
                    countGeki = statistics["count_geki"].requireShort(),
                    countKatu = statistics["count_katu"].requireShort(),
                    countMiss = statistics["count_miss"].requireShort(),
                    passed = score["passed"].requireBoolean(),
                    matchSlot = matchInfo["slot"].requireShort(),
                    matchTeam = matchInfo["team"].requireEnum(StableMatchTeam.Companion::dbValueOf),
                    matchPass = matchInfo["pass"].requireBoolean(),
                )
            }
        }
    }

    private fun parseBeatmapsets(jsonCursor: JsonCursor): List<BeatmapsetDto> {
        return jsonCursor["events"]
            .mapNotNullArray { if (it.containsKey("game")) it["game"] else null }
            .mapNotNull { game ->
                val beatmap = game.opt("beatmap") ?: return@mapNotNull null
                val id = beatmap["beatmapset_id"].requireInt()
                if (id == 0) return@mapNotNull null

                val beatmapset = beatmap["beatmapset"]

                if (beatmapset.isNull) return@mapNotNull null

                BeatmapsetDto(
                    id = id,
                    artist = beatmapset["artist"].contentOrNull,
                    artistUnicode = beatmapset["artist_unicode"].contentOrNull,
                    title = beatmapset["title"].contentOrNull,
                    titleUnicode = beatmapset["title_unicode"].contentOrNull,
                    creatorId = beatmapset["user_id"].intOrNull,
                    creatorName = beatmapset["creator"].contentOrNull,
                    genreId = beatmapset["genre_id"].intOrNull,
                    languageId = beatmapset["language_id"].intOrNull,
                    animeCover = beatmapset["anime_cover"].requireBoolean(),
                    source = beatmapset["source"].requireString(),
                    spotlight = beatmapset["spotlight"].requireBoolean(),
                    nsfw = beatmapset["nsfw"].requireBoolean(),
                    status = beatmapset["status"].requireString(),
                    trackId = beatmapset.opt("track_id")?.intOrNull,
                    hasTrackId = beatmapset.containsKey("track_id"),
                    video = beatmapset["video"].requireBoolean(),
                )
            }
    }

    private fun parseBeatmaps(jsonCursor: JsonCursor): List<BeatmapDto> {
        return jsonCursor["events"]
            .mapNotNullArray { if (it.containsKey("game")) it["game"] else null }
            .mapNotNull { game ->
                val id = game["beatmap_id"].requireInt()
                if (id == 0) return@mapNotNull null

                val beatmap = game.opt("beatmap") ?: return@mapNotNull null

                BeatmapDto(
                    id = id,
                    beatmapsetId = beatmap["beatmapset_id"].requireInt(),
                    status = beatmap["status"].contentOrNull,
                    difficultyRating = beatmap["difficulty_rating"].floatOrNull,
                    version = beatmap["version"].contentOrNull,
                    mode = beatmap["mode"].contentOrNull?.let(GameMode.Companion::dbValueOf),
                    totalLength = beatmap["total_length"].intOrNull,
                    creatorId = beatmap["user_id"].intOrNull,
                    lazerOnly = beatmap.opt("lazer_only")?.requireBoolean() ?: false,
                )
            }
    }

    private fun parsePlayers(jsonCursor: JsonCursor): List<PlayerDto> {
        return jsonCursor["users"].mapArray { user ->
            PlayerDto(
                id = user["id"].requireInt(),
                username = user["username"].contentOrNull,
                countryCode = user["country_code"].contentOrNull,
                avatarUrl = user["avatar_url"].contentOrNull,
                defaultGroup = user["default_group"].contentOrNull,
                profileColour = user["profile_colour"].contentOrNull,
                profileHue = user["profile_hue"].intOrNull,
                country = user.opt("country")?.takeUnless { it.isNull }?.let { country ->
                    CountryDto(code = country["code"].requireString(), name = country["name"].requireString())
                },
            )
        }
    }

    private fun parseMatchTitleChanges(jsonCursor: JsonCursor): List<StableMatchTitleChangeDto> {
        var lastMatchTitle = (lastParsedMatchTitle ?: jsonCursor["match"]["name"].requireString()).withoutPostgresNul()

        val titleChanges = mutableListOf<StableMatchTitleChangeDto>()

        val matchId = jsonCursor["match"]["id"].requireInt()

        jsonCursor["events"].forEachArray { event ->
            val type = event["detail"]["type"].requireString()

            if (type == "other") {
                val text = event["detail"]["text"].requireString().withoutPostgresNul()
                if (text != lastMatchTitle) {
                    titleChanges.add(
                        StableMatchTitleChangeDto(
                            matchId = matchId,
                            eventId = event["id"].requireLong(),
                            timestamp = event["timestamp"].requireString(),
                            title = text
                        )
                    )
                    lastMatchTitle = text
                }
            }
        }

        return titleChanges
    }

    private fun parseLastEventId(jsonCursor: JsonCursor): Long {
        val events = jsonCursor["events"].requireArray()
        val currentGameId = jsonCursor["current_game_id"].longOrNull
        val currentGameEventJson = currentGameId?.let { gameId ->
            events.find { event ->
                event["game"]?.jsonObject?.get("id")?.longOrNull == gameId
            }?.jsonObject
        }
        val latestEventId = jsonCursor["latest_event_id"].longOrNull
        val matchEndTime = jsonCursor["match"]["end_time"].contentOrNull
        return when {
            currentGameEventJson != null && matchEndTime == null -> {
                currentGameEventJson["id"]?.longOrNull.orThrowMissingField("current game event id") - 1
            }
            events.isNotEmpty() -> {
                events.maxOfOrNull { it["id"]?.longOrNull.orThrowMissingField("events.id") }
                    .orThrowFailureException("Cannot find max event id")
            }
            latestEventId != null -> {
                latestEventId
            }
            else -> throw ResultFailureException(StableGetMatchResult.Failure("Unknown exception: cannot parse last event id", jsonText))
        }
    }

    private fun calculateIsReachedEnd(jsonCursor: JsonCursor): Boolean {
        if (jsonCursor["match"]["end_time"].contentOrNull == null) return false

        val maxEventId = jsonCursor["events"].requireArray().maxOfOrNull {
            it["id"]?.longOrNull.orThrowMissingField("events.id")
        }

        val mpLastEventId = jsonCursor["latest_event_id"].requireLong()

        return maxEventId == mpLastEventId
    }

    private fun <T> T?.orThrowFailureException(message: String): T {
        return this ?: throw ResultFailureException(StableGetMatchResult.Failure(message, jsonText))
    }

    private fun <T> T?.orThrowMissingField(fieldName: String): T {
        return this ?: throw missingFieldResultException(fieldName)
    }

    private fun missingFieldResult(field: String): StableGetMatchResult.Failure {
        return StableGetMatchResult.Failure("Missing field: $field", jsonText)
    }

    private fun missingFieldResultException(field: String): ResultFailureException {
        return ResultFailureException(missingFieldResult(field))
    }

    private class ResultFailureException(
        val result: StableGetMatchResult.Failure
    ) : Throwable()
}

package osu.mps.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

enum class LazerScoreRank { XH, X, SH, S, A, B, C, D, F }

/** All deltatime fields are seconds relative to the room's startsAt. */
@Serializable
data class LazerRoomDto(
    val id: Long,
    val name: String,
    val description: String?,
    val category: String,
    val status: String,
    val type: String,
    val userId: Long,
    val startsAt: String,
    val endsAt: String?,
    val maxAttempts: Int?,
    val maxParticipants: Int?,
    val participantCount: Int,
    val channelId: Long?,
    val active: Boolean,
    val hasPassword: Boolean,
    val queueMode: String,
    val autoSkip: Boolean,
    val pinned: Boolean,
    val currentPlaylistItemId: Long?,
    val firstEventId: Long,
    val lastEventId: Long,
    val parserVersion: Short,
)

@Serializable
data class LazerRoomEventDto(
    val roomId: Long,
    val id: Long,
    val eventType: String,
    val userId: Long?,
    val playlistItemId: Long?,
    val deltatime: Int,
    val createdAt: String,
)

@Serializable
data class LazerPlaylistItemDto(
    val id: Long,
    val roomId: Long,
    val beatmapId: Long,
    val rulesetId: Int,
    val ownerId: Long,
    val playlistOrder: Int?,
    val freestyle: Boolean,
    val expired: Boolean,
    val createdDeltatime: Int,
    val playedDeltatime: Int?,
    val startedDeltatime: Int?,
    val roomType: String?,
    val slots: JsonObject?,
    val teams: JsonElement?,
)

@Serializable
data class LazerScoreDto(
    val roomId: Long,
    val playlistItemId: Long,
    val id: Long,
    val soloScoreId: Long?,
    val beatmapId: Long,
    val userId: Long,
    val rulesetId: Int,
    val totalScore: Long,
    val classicTotalScore: Long?,
    val totalScoreWithoutMods: Long?,
    val accuracy: Double,
    val maxCombo: Int,
    val rank: LazerScoreRank,
    val passed: Boolean,
    val pp: Double?,
    val startedDeltatime: Int?,
    val endedDeltatime: Int?,
    val statistics: JsonObject,
    val maximumStatistics: JsonObject,
    val buildId: Long?,
    val type: String,
    val preserve: Boolean,
    val processed: Boolean,
    val ranked: Boolean,
    val hasReplay: Boolean,
    val isPerfectCombo: Boolean,
    val legacyPerfect: Boolean,
    val replay: Boolean,
)

@Serializable
data class LazerPlaylistItemModDto(
    val playlistItemId: Long,
    /** "required" or "allowed"; validated against the API schema when parsed. */
    val kind: String,
    val position: Int,
    val acronym: String,
    val settings: JsonObject?,
)

@Serializable
data class LazerScoreModDto(
    val roomId: Long,
    val playlistItemId: Long,
    val scoreId: Long,
    val position: Int,
    val acronym: String,
    val settings: JsonObject?,
)

@Serializable
data class LazerRoomParserQueueDto(
    val roomId: Long,
    val lastChecked: String,
    val status: String,
    val lastParsedEventId: Long,
    val errorText: String?,
    val rawJson: String?,
)

@Serializable
data class LazerRoomApiResponseDto(
    val id: Long? = null,
    val roomId: Long,
    val endpoint: String,
    val requestParams: JsonObject,
    val fetchedAt: String,
    val responseBody: JsonElement,
)

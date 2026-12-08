package osu.mps.osu

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.call.body
import io.ktor.client.engine.cio.CIO
import io.ktor.client.engine.cio.CIOEngineConfig
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory
import osu.mps.config.AppConfig
import osu.mps.core.ratelimiter.PriorityRateLimiter
import osu.mps.core.ratelimiter.RequestPriority
import osu.mps.data.BeatmapDto
import osu.mps.data.BeatmapsetDto
import osu.mps.data.StableEventDto
import osu.mps.data.StableGameDto
import osu.mps.data.StableMatchDto
import osu.mps.data.StableMatchTitleChangeDto
import osu.mps.data.PlayerDto
import osu.mps.data.StableScoreDto
import osu.mps.osu.parser.StableMatchParser
import osu.mps.osu.parser.LazerRoomPage
import osu.mps.osu.parser.LazerRoomParser
import osu.mps.osu.parser.LazerRoomSnapshot
import osu.mps.osu.parser.LazerRoomSnapshotParser
import osu.mps.data.LazerRoomDto

sealed class StableGetMatchResult {
    data class Success(
        val match: StableMatchDto,
        val games: List<StableGameDto>,
        val scores: List<StableScoreDto>,
        val events: List<StableEventDto>,
        val players: List<PlayerDto>,
        val beatmapsets: List<BeatmapsetDto>,
        val beatmaps: List<BeatmapDto>,
        val matchTitleChanges: List<StableMatchTitleChangeDto>,
        val lastParsedEventId: Long,
        val isReachedEnd: Boolean,
    ) : StableGetMatchResult()

    data object Private : StableGetMatchResult()

    data object NotFound : StableGetMatchResult()

    data class Failure(
        val reason: String,
        val rawJson: String?,
    ) : StableGetMatchResult()
}

sealed class GetLazerRoomResult {
    data class Success(val page: LazerRoomPage, val rawJson: String) : GetLazerRoomResult()
    data class Failure(val reason: String, val rawJson: String?) : GetLazerRoomResult()
    data object NotFound : GetLazerRoomResult()
    data object NotRealtime : GetLazerRoomResult()
}

sealed class GetLazerSnapshotResult {
    data class Success(val snapshot: LazerRoomSnapshot) : GetLazerSnapshotResult()
    data class Failure(val reason: String, val rawJson: String?) : GetLazerSnapshotResult()
    data object NotFound : GetLazerSnapshotResult()
}

class OsuApiService(
    private val clientId: String,
    private val clientSecret: String,
    private val rateLimiter: PriorityRateLimiter = PriorityRateLimiter(60_000L / AppConfig.osuApiRateLimit()),
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val json = Json { ignoreUnknownKeys = true }

    private val httpClient = createOsuHttpClient()

    private val authorizedHttpClient = createOsuHttpClient {
        defaultRequest { url(API_V2_BASE) }
    }

    private fun createOsuHttpClient(
        configure: HttpClientConfig<CIOEngineConfig>.() -> Unit = {}
    ): HttpClient = HttpClient(CIO) {
        install(HttpTimeout) {
            connectTimeoutMillis = CONNECT_TIMEOUT_MS
            socketTimeoutMillis = SOCKET_TIMEOUT_MS
            requestTimeoutMillis = REQUEST_TIMEOUT_MS
        }
        install(ContentNegotiation) {
            json(this@OsuApiService.json)
        }
        configure()
    }

    private suspend fun authorizedGet(
        path: String,
        priority: RequestPriority = RequestPriority.Normal,
        configure: HttpRequestBuilder.() -> Unit = {},
    ): HttpResponse {
        val token = getAccessToken()
        return rateLimitedRequest(rateLimiter, priority) {
            authorizedHttpClient.get(path) {
                headers.append(HttpHeaders.Authorization, "Bearer $token")
                configure()
            }
        }
    }

    suspend fun getLastMatchId(): Int? {
        val response = authorizedGet("matches", RequestPriority.High) {
            parameter("limit", 1)
        }

        if (response.status.value !in 200..299) {
            logger.error("Failed to get last match id")
            return null
        }

        runCatching {
            json.parseToJsonElement(response.bodyAsText())
                .jsonObject["matches"]
                ?.jsonArray?.get(0)
                ?.jsonObject?.get("id")
                ?.jsonPrimitive?.intOrNull
        }.onSuccess {
            return it
        }.onFailure {
            logger.error("Failed to parse last match id: $it")
            return null
        }
        return null
    }

    suspend fun getLastRealtimeRoomId(): Long? {
        val response = authorizedGet("rooms", RequestPriority.High) {
            parameter("type_group", "realtime")
            parameter("limit", 1)
        }

        if (response.status.value !in 200..299) {
            logger.error("Failed to get last room id: HTTP {}", response.status.value)
            return null
        }

        val body = response.bodyAsText()
        val id = runCatching { parseLastRealtimeRoomId(body) }.getOrElse {
            logger.error("Failed to parse last room id", it)
            return null
        }
        if (id == null) logger.warn("Realtime room list is empty or does not contain a valid room id")
        return id
    }

    suspend fun getLazerRoomEvents(id: Long, after: Long, parserVersion: Short): GetLazerRoomResult {
        val response = authorizedGet("rooms/$id/events") {
            parameter("after", after)
            parameter("limit", 100)
        }
        val body = response.bodyAsText()
        if (response.status.value == 404) return GetLazerRoomResult.NotFound
        if (response.status.value == 422 && runCatching {
                json.parseToJsonElement(body).jsonObject["error"]?.jsonPrimitive?.content ==
                    "retrieving events is only supported for realtime rooms"
            }.getOrDefault(false)) return GetLazerRoomResult.NotRealtime
        if (response.status.value !in 200..299) return GetLazerRoomResult.Failure("HTTP ${response.status.value}", body)

        return try {
            val validation = GetRoomEventsResponseSchemaValidator.validate(body)
            if (!validation.isValid || validation.warnings.isNotEmpty()) {
                val details = (validation.errors + validation.warnings).joinToString("; ") { "${it.path}: ${it.message}" }
                GetLazerRoomResult.Failure("Schema validation failed: $details", body)
            } else {
                GetLazerRoomResult.Success(LazerRoomParser(parserVersion).parse(body, id, after), body)
            }
        } catch (e: Exception) {
            GetLazerRoomResult.Failure("Room parse failed: ${e.message}", body)
        }
    }

    suspend fun getLazerRoomSnapshot(room: LazerRoomDto): GetLazerSnapshotResult {
        val response = authorizedGet("rooms/${room.id}")
        val body = response.bodyAsText()
        if (response.status.value == 404) return GetLazerSnapshotResult.NotFound
        if (response.status.value !in 200..299) return GetLazerSnapshotResult.Failure("Room snapshot HTTP ${response.status.value}", body)
        return try {
            val validation = GetRoomResponseSchemaValidator.validate(body)
            if (!validation.isValid || validation.warnings.isNotEmpty()) {
                val details = (validation.errors + validation.warnings).joinToString("; ") { "${it.path}: ${it.message}" }
                GetLazerSnapshotResult.Failure("Room snapshot schema validation failed: $details", body)
            } else {
                GetLazerSnapshotResult.Success(LazerRoomSnapshotParser().parse(body, room))
            }
        } catch (e: Exception) {
            GetLazerSnapshotResult.Failure("Room snapshot parse failed: ${e.message}", body)
        }
    }

    suspend fun getMatch(id: Int, afterEventId: Long, lastParsedMatchTitle: String?): StableGetMatchResult {
        val response = authorizedGet("matches/${id}") {
            parameter("limit", 100)
            parameter("after", afterEventId)
        }
        val body = response.bodyAsText()

        if (response.status.value == 401) {
            val lastMatchId = getLastMatchId()
            return if (lastMatchId != null) {
                StableGetMatchResult.Private
            } else {
                StableGetMatchResult.Failure(response.status.description, body)
            }
        }

        if (response.status.value == 404) {
            val lastMatchId = getLastMatchId()
            return if (lastMatchId != null) {
                StableGetMatchResult.NotFound
            } else {
                StableGetMatchResult.Failure(response.status.description, body)
            }
        }

        if (response.status.value !in 200..299) {
            return StableGetMatchResult.Failure(response.status.description, body)
        }

        val validation = StableGetMatchResponseSchemaValidator.validate(body)
        if (!validation.isValid || validation.warnings.isNotEmpty()) {
            val details = (validation.errors + validation.warnings).joinToString("; ") { "${it.path}: ${it.message}" }
            return StableGetMatchResult.Failure("Schema validation failed: $details", body)
        }

        return StableMatchParser(body, lastParsedMatchTitle).parse()
    }

    private suspend fun getAccessToken(): String {
        val existing = cachedToken
        if (existing != null && !existing.isExpired()) return existing.value

        return tokenLock.withLock {
            val current = cachedToken
            if (current != null && !current.isExpired()) return@withLock current.value

            val tokenResponse = rateLimitedRequest(rateLimiter, RequestPriority.High) {
                httpClient.post(OAUTH_TOKEN_URL) {
                    contentType(ContentType.Application.Json)
                    setBody(
                        mapOf(
                            "client_id" to clientId,
                            "client_secret" to clientSecret,
                            "grant_type" to "client_credentials",
                            "scope" to "public"
                        )
                    )
                }.body<TokenResponse>()
            }

            val token = Token(
                value = tokenResponse.accessToken,
                expiresAtEpochMs = System.currentTimeMillis() +
                    ((tokenResponse.expiresIn - 120).coerceAtLeast(30) * 1000)
            )
            cachedToken = token
            token.value
        }
    }

    @Serializable
    private data class TokenResponse(
        @SerialName("access_token") val accessToken: String,
        @SerialName("expires_in") val expiresIn: Long
    )

    private data class Token(
        val value: String,
        val expiresAtEpochMs: Long
    ) {
        fun isExpired(): Boolean = System.currentTimeMillis() >= expiresAtEpochMs
    }

    private val tokenLock = Mutex()
    private var cachedToken: Token? = null

    companion object {
        private const val API_V2_BASE = "https://osu.ppy.sh/api/v2/"
        private const val OAUTH_TOKEN_URL = "https://osu.ppy.sh/oauth/token"
        private const val CONNECT_TIMEOUT_MS = 10_000L
        private const val SOCKET_TIMEOUT_MS = 30_000L
        private const val REQUEST_TIMEOUT_MS = 60_000L
    }
}

internal suspend fun <T> rateLimitedRequest(
    limiter: PriorityRateLimiter,
    priority: RequestPriority,
    request: suspend () -> T,
): T {
    limiter.acquire(priority)
    return request()
}

internal fun parseLastRealtimeRoomId(body: String): Long? =
    Json.parseToJsonElement(body).jsonArray.firstOrNull()
        ?.jsonObject?.get("id")?.jsonPrimitive?.takeUnless { it.isString }
        ?.longOrNull?.takeIf { it > 0 }

package osu.mps.config

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.net.URI

class OsuApiEndpointConfig(
    val name: String,
    baseUrl: String,
    val clientId: String,
    val clientSecret: String,
    val rateLimitPerMinute: Int,
) {
    val baseUrl: String = baseUrl.trimEnd('/')

    init {
        require(name.isNotBlank()) { "Endpoint name must not be blank" }
        val uri = runCatching { URI(this.baseUrl) }.getOrNull()
        require(uri != null && uri.scheme in listOf("http", "https") && uri.host != null &&
            uri.userInfo == null && uri.query == null && uri.fragment == null) { "Invalid base URL for endpoint $name" }
        require(clientId.isNotBlank() && clientSecret.isNotBlank()) { "Credentials are required for endpoint $name" }
        require(rateLimitPerMinute in 1..60_000) { "Rate limit for endpoint $name must be between 1 and 60000 requests per minute" }
    }
}

@Serializable
private data class EndpointsFile(val endpoints: List<EndpointFile>)

@Serializable
private data class EndpointFile(
    val name: String,
    @SerialName("base_url") val baseUrl: String,
    @SerialName("client_id_env") val clientIdEnv: String,
    @SerialName("client_secret_env") val clientSecretEnv: String,
    @SerialName("rate_limit_per_minute") val rateLimitPerMinute: Int,
)

internal fun parseOsuApiEndpoints(contents: String, environment: (String) -> String?): List<OsuApiEndpointConfig> {
    val file = Json.decodeFromString<EndpointsFile>(contents)
    require(file.endpoints.isNotEmpty()) { "At least one osu! API endpoint is required" }
    require(file.endpoints.map { it.name }.toSet().size == file.endpoints.size) { "Endpoint names must be unique" }
    val endpoints = file.endpoints.map { item ->
        fun credential(variable: String): String = environment(variable)?.takeIf { it.isNotBlank() }
            ?: error("Environment variable $variable for endpoint ${item.name} is missing")
        OsuApiEndpointConfig(item.name, item.baseUrl, credential(item.clientIdEnv), credential(item.clientSecretEnv), item.rateLimitPerMinute)
    }
    require(endpoints.sumOf { it.rateLimitPerMinute.toLong() } <= Int.MAX_VALUE / 2) { "Combined API rate limit is too large" }
    return endpoints
}

fun loadOsuApiEndpoints(): List<OsuApiEndpointConfig> {
    val path = System.getenv("OSU_API_ENDPOINTS_CONFIG")?.takeIf { it.isNotBlank() }
    return if (path == null) {
        listOf(OsuApiEndpointConfig("direct", "https://osu.ppy.sh", AppConfig.osuClientId(), AppConfig.osuClientSecret(), AppConfig.osuApiRateLimit()))
    } else {
        parseOsuApiEndpoints(File(path).readText(), System::getenv)
    }
}

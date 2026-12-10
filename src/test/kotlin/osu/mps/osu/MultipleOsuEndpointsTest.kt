package osu.mps.osu

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import osu.mps.config.OsuApiEndpointConfig
import osu.mps.config.parseOsuApiEndpoints
import java.net.InetSocketAddress
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertIs
import kotlin.test.assertTrue

class MultipleOsuEndpointsTest {
    @Test
    fun `configuration resolves credentials and rejects invalid endpoints`() {
        val config = """{"endpoints":[{"name":"proxy","base_url":"https://example.org/prefix/","client_id_env":"ID","client_secret_env":"SECRET","rate_limit_per_minute":30}]}"""
        val variables = mapOf("ID" to "123", "SECRET" to "secret")
        val endpoint = parseOsuApiEndpoints(config, variables::get).single()
        assertEquals("https://example.org/prefix", endpoint.baseUrl)
        assertEquals("123", endpoint.clientId)
        assertEquals(30, endpoint.rateLimitPerMinute)
        assertFails { parseOsuApiEndpoints(config, emptyMap<String, String>()::get) }
        assertFails { parseOsuApiEndpoints(config.replace("30", "0"), variables::get) }
        assertFails { parseOsuApiEndpoints(config.replace("https://example.org/prefix/", "https://user:password@example.org"), variables::get) }
        assertFails { parseOsuApiEndpoints("""{"endpoints":[]}""", variables::get) }
    }

    @Test
    fun `requests use weighted endpoints with separate tokens and limits`() = runBlocking {
        val first = TestEndpoint("first")
        val second = TestEndpoint("second")
        try {
            val api = OsuApiService(listOf(first.config(12_000), second.config(6_000)))
            assertEquals(18_000, api.totalRateLimitPerMinute)
            val results = (1..18).map { async { api.getLastMatchId() } }.awaitAll()
            assertTrue(results.all { it == 42 })
            assertEquals(12, first.apiRequests.size)
            assertEquals(6, second.apiRequests.size)
            for (endpoint in listOf(first, second)) {
                assertEquals(1, endpoint.tokenRequests.size)
                val credentials = Json.parseToJsonElement(endpoint.tokenRequests.single()).jsonObject
                assertEquals(endpoint.name, credentials.getValue("client_id").jsonPrimitive.content)
                assertEquals("secret-${endpoint.name}", credentials.getValue("client_secret").jsonPrimitive.content)
                assertTrue(endpoint.apiRequests.all { it == "Bearer token-${endpoint.name}" })
            }
        } finally {
            first.close()
            second.close()
        }
    }

    @Test
    fun `private match confirmation uses the same endpoint`() = runBlocking {
        val first = TestEndpoint("first", failMatchConfirmation = true)
        val second = TestEndpoint("second")
        try {
            val api = OsuApiService(listOf(first.config(60_000), second.config(60_000)))
            assertIs<StableGetMatchResult.Failure>(api.getMatch(123, 0, null))
            assertEquals(2, first.apiRequests.size)
            assertEquals(0, second.apiRequests.size)
        } finally {
            first.close()
            second.close()
        }
    }

    private class TestEndpoint(val name: String, failMatchConfirmation: Boolean = false) : AutoCloseable {
        val tokenRequests: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val apiRequests: MutableList<String> = Collections.synchronizedList(mutableListOf())
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/prefix/oauth/token") { exchange ->
                tokenRequests.add(exchange.requestBody.bufferedReader().readText())
                val body = """{"access_token":"token-$name","expires_in":3600}""".toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            createContext("/prefix/api/v2/matches") { exchange ->
                apiRequests.add(exchange.requestHeaders.getFirst("Authorization") ?: "")
                val status = if (failMatchConfirmation) 401 else 200
                val body = """{"matches":[{"id":42}]}""".toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(status, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            start()
        }
        fun config(rate: Int) = OsuApiEndpointConfig(name, "http://127.0.0.1:${server.address.port}/prefix", name, "secret-$name", rate)
        override fun close() = server.stop(0)
    }
}

package com.yyh.aiphone.agent

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class OpenAiClientTest {

    private lateinit var server: MockWebServer
    private lateinit var client: OpenAiClient

    private val fakeKey = "sk-test-1234567890"

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = OpenAiClient(
            httpClient = OkHttpClient.Builder()
                .connectTimeout(2, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .build(),
        )
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
    }

    @Test
    fun `normalizes base urls to chat completions`() {
        assertEquals(
            "https://api.deepseek.com/v1/chat/completions",
            OpenAiClient.normalizeEndpoint("https://api.deepseek.com/v1"),
        )
        assertEquals(
            "https://api.deepseek.com/v1/chat/completions",
            OpenAiClient.normalizeEndpoint("https://api.deepseek.com/v1/"),
        )
        assertEquals(
            "https://api.deepseek.com/chat/completions",
            OpenAiClient.normalizeEndpoint("https://api.deepseek.com"),
        )
        assertEquals(
            "https://api.deepseek.com/v1/chat/completions",
            OpenAiClient.normalizeEndpoint("https://api.deepseek.com/v1/chat/completions"),
        )
        assertEquals(
            "https://api.deepseek.com/v1/chat/completions",
            OpenAiClient.normalizeEndpoint("  https://api.deepseek.com/v1/  "),
        )
    }

    @Test
    fun `uses chat completions path when base url ends with v1`() = runBlocking {
        server.enqueue(okResponse())
        val result = client.testConnection(config(baseUrl = server.url("/v1").toString()))
        assertTrue(result is ConnectionTestResult.Success)
        assertEquals("/v1/chat/completions", server.takeRequest().path)
    }

    @Test
    fun `uses chat completions path when base url has trailing slash`() = runBlocking {
        server.enqueue(okResponse())
        val result = client.testConnection(config(baseUrl = server.url("/v1/").toString()))
        assertTrue(result is ConnectionTestResult.Success)
        assertEquals("/v1/chat/completions", server.takeRequest().path)
    }

    @Test
    fun `keeps an existing chat completions path unchanged`() = runBlocking {
        server.enqueue(okResponse())
        val result = client.testConnection(config(baseUrl = server.url("/v1/chat/completions").toString()))
        assertTrue(result is ConnectionTestResult.Success)
        assertEquals("/v1/chat/completions", server.takeRequest().path)
    }

    @Test
    fun `appends chat completions when base url has no version segment`() = runBlocking {
        server.enqueue(okResponse())
        val result = client.testConnection(config(baseUrl = server.url("/").toString()))
        assertTrue(result is ConnectionTestResult.Success)
        assertEquals("/chat/completions", server.takeRequest().path)
    }

    @Test
    fun `rejects non http protocols without a request`() = runBlocking {
        val result = client.testConnection(config(baseUrl = "ftp://example.com/v1"))
        assertTrue(result is ConnectionTestResult.Failure)
        assertTrue((result as ConnectionTestResult.Failure).message.contains("http"))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `rejects blank api key without a request`() = runBlocking {
        val result = client.testConnection(config(apiKey = ""))
        assertTrue(result is ConnectionTestResult.Failure)
        assertTrue((result as ConnectionTestResult.Failure).message.contains("API Key"))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `success parses content and sends expected request`() = runBlocking {
        server.enqueue(okResponse(content = "pong"))
        val result = client.testConnection(config()) as ConnectionTestResult.Success

        assertEquals("pong", result.replyPreview)
        assertEquals("deepseek-flash", result.model)
        assertTrue(result.latencyMs >= 0)

        val recorded = server.takeRequest()
        assertEquals("Bearer $fakeKey", recorded.getHeader("Authorization"))
        assertTrue(recorded.getHeader("Content-Type")!!.startsWith("application/json"))

        val body = Json.parseToJsonElement(recorded.body.readUtf8()).jsonObject
        assertEquals("deepseek-flash", body["model"]!!.jsonPrimitive.content)
        assertEquals(8, body["max_tokens"]!!.jsonPrimitive.content.toInt())
        assertEquals("false", body["stream"]!!.jsonPrimitive.content)
        assertFalse(body.containsKey("thinking"))

        val message = body["messages"]!!.jsonArray[0].jsonObject
        assertEquals("user", message["role"]!!.jsonPrimitive.content)
        assertEquals("ping", message["content"]!!.jsonPrimitive.content)
    }

    @Test
    fun `reasoning content is used when content is empty`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"choices":[{"message":{"role":"assistant","content":"","reasoning_content":"thinking hard"}}]}""",
                ),
        )
        val result = client.testConnection(config()) as ConnectionTestResult.Success
        assertEquals("thinking hard", result.replyPreview)
    }

    @Test
    fun `http 2xx with empty body is still a success`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
        val result = client.testConnection(config())
        assertTrue(result is ConnectionTestResult.Success)
        assertEquals("", (result as ConnectionTestResult.Success).replyPreview)
    }

    @Test
    fun `401 is mapped and never exposes the full api key`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(401)
                .setBody("""{"error":{"message":"Incorrect API key provided: $fakeKey"}}"""),
        )
        val result = client.testConnection(config()) as ConnectionTestResult.Failure

        assertTrue(result.message.contains("401"))
        assertTrue(result.message.contains("API Key"))
        assertFalse(result.message.contains(fakeKey))
        assertTrue(result.message.contains("sk-t****7890"))
    }

    @Test
    fun `common http errors map to actionable chinese messages`() = runBlocking {
        for (code in listOf(403, 404, 429, 500)) {
            server.enqueue(MockResponse().setResponseCode(code).setBody("""{"error":"code-$code"}"""))
            val result = client.testConnection(config()) as ConnectionTestResult.Failure
            assertTrue("HTTP $code should be mentioned", result.message.contains("HTTP $code"))
        }
    }

    @Test
    fun `network failure returns failure instead of throwing`() = runBlocking {
        val baseUrl = server.url("/v1").toString()
        server.shutdown()
        val result = client.testConnection(config(baseUrl = baseUrl))
        assertTrue(result is ConnectionTestResult.Failure)
        assertTrue((result as ConnectionTestResult.Failure).message.isNotBlank())
    }

    @Test
    fun `invalid base url returns failure instead of throwing`() = runBlocking {
        val result = client.testConnection(config(baseUrl = "not a url"))
        assertTrue(result is ConnectionTestResult.Failure)
    }

    @Test
    fun `masked secrets keep four leading and trailing characters`() {
        assertEquals("****", OpenAiClient.maskSecret("short"))
        assertEquals("sk-t****7890", OpenAiClient.maskSecret(fakeKey))
    }

    @Test
    fun `complete retries once without thinking when server rejects the field`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(400)
                .setBody("""{"error":{"message":"unknown field: thinking"}}"""),
        )
        server.enqueue(okResponse(content = "hello"))

        val result = client.complete(
            config = config(),
            messages = listOf(ChatMessage(role = "user", content = "hi")),
            maxTokens = 16,
            thinking = true,
        )

        assertTrue(result.isSuccess)
        assertEquals("hello", result.getOrNull())

        val firstBody = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertEquals("enabled", firstBody["thinking"]!!.jsonObject["type"]!!.jsonPrimitive.content)

        val secondBody = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertFalse(secondBody.containsKey("thinking"))
    }

    private fun config(
        baseUrl: String = server.url("/v1").toString(),
        apiKey: String = fakeKey,
        model: String = "deepseek-flash",
    ): ApiConfig = ApiConfig(baseUrl = baseUrl, apiKey = apiKey, model = model)

    private fun okResponse(content: String = "pong"): MockResponse = MockResponse()
        .setResponseCode(200)
        .setHeader("Content-Type", "application/json")
        .setBody(
            """{"id":"chatcmpl-test","choices":[{"index":0,"message":{"role":"assistant","content":"$content"}}],""" +
                """"usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}""",
        )
}

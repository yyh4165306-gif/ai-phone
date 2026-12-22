package com.yyh.aiphone.agent

import java.util.Base64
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
    fun `normalizes models endpoint and lists sorted model ids`() = runBlocking {
        assertEquals(
            "http://192.168.1.23:3425/v1/models",
            OpenAiClient.normalizeModelsEndpoint("http://192.168.1.23:3425/v1"),
        )
        assertEquals(
            "http://192.168.1.23:3425/v1/models",
            OpenAiClient.normalizeModelsEndpoint("http://192.168.1.23:3425/v1/"),
        )
        assertEquals(
            "http://192.168.1.23:3425/v1/models",
            OpenAiClient.normalizeModelsEndpoint(
                "http://192.168.1.23:3425/v1/chat/completions",
            ),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"object":"list","data":[{"id":"z-model"},{"id":"auto/deepseek-v4.1-flash"},""" +
                        """{"id":"a-model"},{"id":"auto/deepseek-v4.1-flash"}]}""",
                ),
        )
        val result = client.listModels(config(baseUrl = server.url("/v1").toString()))
        assertEquals(
            listOf("a-model", "auto/deepseek-v4.1-flash", "z-model"),
            result.getOrThrow(),
        )
        val recorded = server.takeRequest()
        assertEquals("/v1/models", recorded.path)
        assertEquals("GET", recorded.method)
        assertEquals("Bearer $fakeKey", recorded.getHeader("Authorization"))
    }

    @Test
    fun `list models reports http errors without leaking secrets`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401).setBody("bad $fakeKey"))
        val result = client.listModels(config(baseUrl = server.url("/v1").toString()))
        assertTrue(result.isFailure)
        assertFalse(result.exceptionOrNull()!!.message.orEmpty().contains(fakeKey))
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
    fun `complete can reject reasoning-only responses`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"choices":[{"message":{"role":"assistant","content":"","reasoning_content":"internal reasoning"}}]}""",
                ),
        )
        val result = client.complete(
            config = config(),
            messages = listOf(ChatMessage(role = "user", content = "summarize")),
            maxTokens = 64,
            thinking = false,
            allowReasoningFallback = false,
        )

        assertTrue(result.isSuccess)
        assertEquals("", result.getOrNull())
    }

    @Test
    fun `complete keeps reasoning fallback enabled by default`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"choices":[{"message":{"role":"assistant","content":"","reasoning_content":"fallback text"}}]}""",
                ),
        )
        val result = client.complete(
            config = config(),
            messages = listOf(ChatMessage(role = "user", content = "hi")),
            maxTokens = 16,
        )

        assertEquals("fallback text", result.getOrNull())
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

    @Test
    fun `describe screenshot sends jpeg with thinking disabled and parses elements`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"choices":[{"message":{"content":"[1] 搜索 (Edit, 500,120)"}}]}""",
                ),
        )
        val logs = mutableListOf<String>()
        val visionClient = OpenAiClient(
            httpClient = OkHttpClient.Builder()
                .connectTimeout(2, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .build(),
            logger = logs::add,
        )
        val jpeg = ByteArray(16) { 1 }

        val result = visionClient.describeScreenshot(
            config = config(),
            jpeg = jpeg,
            width = 720,
            height = 1600,
        )

        assertEquals("[1] 搜索 (Edit, 500,120)", result.getOrNull())

        val recorded = server.takeRequest()
        assertEquals("/v1/chat/completions", recorded.path)
        assertEquals("Bearer $fakeKey", recorded.getHeader("Authorization"))

        val body = Json.parseToJsonElement(recorded.body.readUtf8()).jsonObject
        assertEquals("deepseek-flash", body["model"]!!.jsonPrimitive.content)
        assertEquals(2048, body["max_tokens"]!!.jsonPrimitive.content.toInt())
        assertEquals("false", body["stream"]!!.jsonPrimitive.content)
        assertEquals(
            "disabled",
            body["thinking"]!!.jsonObject["type"]!!.jsonPrimitive.content,
        )

        val messages = body["messages"]!!.jsonArray
        assertEquals("system", messages[0].jsonObject["role"]!!.jsonPrimitive.content)
        assertEquals(
            "只输出最终元素列表，不要输出思考过程或解释。",
            messages[0].jsonObject["content"]!!.jsonArray[0]
                .jsonObject["text"]!!.jsonPrimitive.content,
        )
        assertEquals("user", messages[1].jsonObject["role"]!!.jsonPrimitive.content)
        val content = messages[1].jsonObject["content"]!!.jsonArray
        assertEquals("text", content[0].jsonObject["type"]!!.jsonPrimitive.content)
        assertTrue(
            content[0].jsonObject["text"]!!.jsonPrimitive.content.contains("720x1600"),
        )
        assertEquals("image_url", content[1].jsonObject["type"]!!.jsonPrimitive.content)
        val imageUrl = content[1].jsonObject["image_url"]!!
            .jsonObject["url"]!!.jsonPrimitive.content
        assertEquals("data:image/jpeg;base64," + Base64.getEncoder().encodeToString(jpeg), imageUrl)

        assertFalse(logs.any { it.contains(fakeKey) })
        assertFalse(logs.any { it.contains("base64") })
    }

    @Test
    fun `describe screenshot retries without thinking when server rejects the field`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(400)
                .setBody("""{"error":{"message":"unknown field: thinking"}}"""),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"choices":[{"message":{"content":"[1] 微信 (Click, 500,900)"}}]}"""),
        )
        val logs = mutableListOf<String>()
        val visionClient = OpenAiClient(
            httpClient = OkHttpClient.Builder()
                .connectTimeout(2, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .build(),
            logger = logs::add,
        )

        val result = visionClient.describeScreenshot(
            config = config(),
            jpeg = ByteArray(16) { 1 },
            width = 720,
            height = 1600,
        )

        assertEquals("[1] 微信 (Click, 500,900)", result.getOrNull())

        val firstBody = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertEquals(
            "disabled",
            firstBody["thinking"]!!.jsonObject["type"]!!.jsonPrimitive.content,
        )
        val secondBody = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertFalse(secondBody.containsKey("thinking"))

        assertTrue(logs.any { it.contains("retried=false") })
        assertTrue(logs.any { it.contains("retried=true") })
        assertFalse(logs.any { it.contains(fakeKey) })
        assertFalse(logs.any { it.contains("base64") })
    }

    @Test
    fun `describe screenshot extracts element lines from reasoning when content is empty`() =
        runBlocking {
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/json")
                    .setBody(
                        """{"choices":[{"message":{"role":"assistant","content":"",""" +
                            """"reasoning_content":"界面如下：\n[1] 搜索 (Edit, 500,120)\n""" +
                            """[2] 瑞幸咖啡 (Click, 320,450)\n[3] 去结算 (Click, 850,920)\n""" +
                            """以上是全部元素。"}}]}""",
                    ),
            )
            val logs = mutableListOf<String>()
            val visionClient = OpenAiClient(
                httpClient = OkHttpClient.Builder()
                    .connectTimeout(2, TimeUnit.SECONDS)
                    .readTimeout(5, TimeUnit.SECONDS)
                    .build(),
                logger = logs::add,
            )

            val result = visionClient.describeScreenshot(
                config = config(),
                jpeg = ByteArray(16) { 1 },
                width = 720,
                height = 1600,
            )

            assertEquals(
                "[1] 搜索 (Edit, 500,120)\n[2] 瑞幸咖啡 (Click, 320,450)\n" +
                    "[3] 去结算 (Click, 850,920)",
                result.getOrNull(),
            )
            assertTrue(logs.any { it.contains("从 reasoning 提取元素列表") })
        }

    @Test
    fun `describe screenshot maps http 400 to a vision hint after retry`() = runBlocking {
        repeat(2) {
            server.enqueue(
                MockResponse()
                    .setResponseCode(400)
                    .setBody(
                        """{"error":{"message":"unsupported image input for $fakeKey """ +
                            """data:image/jpeg;base64,AAAA"}}""",
                    ),
            )
        }

        val result = client.describeScreenshot(
            config = config(),
            jpeg = ByteArray(16) { 1 },
            width = 720,
            height = 1600,
        )

        val message = result.exceptionOrNull()!!.message.orEmpty()
        assertTrue(message.contains("HTTP 400"))
        assertTrue(message.contains("图片") || message.contains("视觉"))
        assertFalse(message.contains(fakeKey))
        assertFalse(message.contains("data:image"))
        assertEquals(2, server.requestCount)
        val firstBody = Json.parseToJsonElement(
            server.takeRequest().body.readUtf8(),
        ).jsonObject
        val secondBody = Json.parseToJsonElement(
            server.takeRequest().body.readUtf8(),
        ).jsonObject
        assertTrue(firstBody.containsKey("thinking"))
        assertFalse(secondBody.containsKey("thinking"))
    }

    @Test
    fun `describe screenshot rejects empty jpeg without a request`() = runBlocking {
        val result = client.describeScreenshot(
            config = config(),
            jpeg = ByteArray(0),
            width = 720,
            height = 1600,
        )

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message.orEmpty().contains("截图数据为空"))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `describe screenshot fails when reasoning has no element lines`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"choices":[{"message":{"role":"assistant","content":"",""" +
                        """"reasoning_content":"thinking hard"}}]}""",
                ),
        )

        val result = client.describeScreenshot(
            config = config(),
            jpeg = ByteArray(16) { 1 },
            width = 720,
            height = 1600,
        )

        assertTrue(result.isFailure)
        val message = result.exceptionOrNull()!!.message.orEmpty()
        assertTrue(message.contains("思考"))
        assertFalse(message.contains("thinking hard"))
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

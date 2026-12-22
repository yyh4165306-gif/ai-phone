package com.yyh.aiphone.agent

import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.RequestBody.Companion.toRequestBody

data class ApiConfig(
    val baseUrl: String,
    val apiKey: String,
    val model: String,
)

sealed interface ConnectionTestResult {
    data class Success(
        val latencyMs: Long,
        val model: String,
        val replyPreview: String,
    ) : ConnectionTestResult

    data class Failure(val message: String) : ConnectionTestResult
}

class OpenAiException(message: String, cause: Throwable? = null) : Exception(message, cause)

@Serializable
data class ChatMessage(
    val role: String,
    val content: String,
)

/**
 * Small OpenAI-compatible chat client used for connectivity checks and, later, the agent loop.
 *
 * Intentionally free of Android dependencies so it can be unit tested on the JVM. The API key is
 * never logged or included in error messages in clear text.
 */
class OpenAiClient(
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val json: Json = defaultJson(),
    private val logger: (String) -> Unit = {},
) {

    /**
     * Returns a client that shares this client's connection pool and JSON/logger setup but uses a
     * longer read timeout. Meeting minutes are a single long non-streaming completion and can
     * exceed the 45 s timeout that keeps interactive agent steps responsive.
     */
    fun withReadTimeout(seconds: Long): OpenAiClient {
        require(seconds > 0L) { "read timeout must be positive" }
        return OpenAiClient(
            httpClient = httpClient.newBuilder()
                .readTimeout(seconds, TimeUnit.SECONDS)
                .build(),
            json = json,
            logger = logger,
        )
    }

    /**
     * Lists model ids from an OpenAI-compatible `/models` endpoint. Used by the meeting assistant
     * model picker (the LAN Magpie gateway exposes its available DeepSeek/other routes there).
     */
    suspend fun listModels(config: ApiConfig): Result<List<String>> = withContext(Dispatchers.IO) {
        validate(config)?.let { return@withContext Result.failure(OpenAiException(it)) }
        val endpoint = normalizeModelsEndpoint(config.baseUrl)
        val request = Request.Builder()
            .url(endpoint)
            .header("Authorization", "Bearer ${config.apiKey}")
            .get()
            .build()
        try {
            httpClient.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return@withContext Result.failure(
                        OpenAiException(buildHttpError(response.code, body, config.apiKey)),
                    )
                }
                val root = runCatching { json.parseToJsonElement(body) }.getOrNull() as? JsonObject
                    ?: return@withContext Result.failure(OpenAiException("模型列表响应格式无效"))
                val data = root["data"] as? JsonArray
                    ?: return@withContext Result.failure(OpenAiException("模型列表缺少 data"))
                val ids = data.mapNotNull { element ->
                    ((element as? JsonObject)?.get("id") as? JsonPrimitive)?.contentOrNull
                }.map { it.trim() }.filter { it.isNotEmpty() }.distinct().sorted()
                if (ids.isEmpty()) {
                    Result.failure(OpenAiException("服务器未返回任何模型"))
                } else {
                    Result.success(ids)
                }
            }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            Result.failure(OpenAiException(mapNetworkError(error, config.apiKey), error))
        }
    }

    suspend fun testConnection(config: ApiConfig): ConnectionTestResult = withContext(Dispatchers.IO) {
        validate(config)?.let { return@withContext ConnectionTestResult.Failure(it) }

        val endpoint = normalizeEndpoint(config.baseUrl)
        val payload = ChatRequest(
            model = config.model.trim(),
            messages = listOf(ChatMessage(role = "user", content = "ping")),
            maxTokens = 8,
            temperature = 0.0,
            stream = false,
            thinking = null,
        )
        val startedAt = System.nanoTime()

        try {
            val response = execute(config, endpoint, payload)
            val body = response.use { it.body?.string().orEmpty() }
            val latencyMs = (System.nanoTime() - startedAt) / 1_000_000

            if (!response.isSuccessful) {
                ConnectionTestResult.Failure(
                    buildHttpError(response.code, body, config.apiKey),
                )
            } else {
                ConnectionTestResult.Success(
                    latencyMs = latencyMs,
                    model = config.model.trim(),
                    replyPreview = previewOf(parseContent(body)),
                )
            }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            ConnectionTestResult.Failure(mapNetworkError(error, config.apiKey))
        }
    }

    /**
     * Reusable completion call for later stages. When [thinking] is non-null it is sent as
     * `{"thinking":{"type":"enabled"|"disabled"}}`; if the server rejects that field with HTTP 400,
     * the request is retried once without it.
     *
     * [allowReasoningFallback] defaults to true for backward compatibility. Meeting summaries pass
     * false because `reasoning_content` must never be persisted as the final Markdown summary.
     */
    suspend fun complete(
        config: ApiConfig,
        messages: List<ChatMessage>,
        maxTokens: Int = 256,
        thinking: Boolean? = null,
        allowReasoningFallback: Boolean = true,
    ): Result<String> = withContext(Dispatchers.IO) {
        validate(config)?.let { return@withContext Result.failure(OpenAiException(it)) }

        val endpoint = normalizeEndpoint(config.baseUrl)
        val payload = ChatRequest(
            model = config.model.trim(),
            messages = messages,
            maxTokens = maxTokens,
            temperature = 0.0,
            stream = false,
            thinking = thinking?.let { ThinkingConfig(type = if (it) "enabled" else "disabled") },
        )

        try {
            var response = execute(config, endpoint, payload)
            var body = response.use { it.body?.string().orEmpty() }

            if (!response.isSuccessful && response.code == 400 && thinking != null) {
                log("服务端拒绝 thinking 参数（HTTP 400），去掉该字段重试一次")
                response = execute(config, endpoint, payload.copy(thinking = null))
                body = response.use { it.body?.string().orEmpty() }
            }

            if (!response.isSuccessful) {
                Result.failure(
                    OpenAiException(buildHttpError(response.code, body, config.apiKey)),
                )
            } else {
                Result.success(parseContent(body, allowReasoningFallback))
            }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            Result.failure(OpenAiException(mapNetworkError(error, config.apiKey), error))
        }
    }

    /**
     * Sends a JPEG screenshot to an OpenAI-compatible vision model and returns its compact element
     * list. The image is base64-encoded in memory and is never written to disk or logs.
     *
     * `deepseek-flash` spends its whole `max_tokens` budget on `reasoning_content` when thinking is
     * enabled, leaving `content` empty. Vision requests therefore send
     * `{"thinking":{"type":"disabled"}}` by default (retried once without the field if rejected)
     * and use a dedicated system message that asks for the final element list only. If `content`
     * is still empty but `reasoning_content` contains at least three element lines, those lines are
     * extracted as a last resort.
     */
    suspend fun describeScreenshot(
        config: ApiConfig,
        jpeg: ByteArray,
        width: Int,
        height: Int,
        maxTokens: Int = 2048,
        disableThinking: Boolean = true,
    ): Result<String> = withContext(Dispatchers.IO) {
        validate(config)?.let { return@withContext Result.failure(OpenAiException(it)) }
        if (jpeg.isEmpty()) {
            return@withContext Result.failure(OpenAiException("截图数据为空"))
        }

        val endpoint = normalizeEndpoint(config.baseUrl)
        val dataUrl = "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(jpeg)
        var payload = VisionRequest(
            model = config.model.trim(),
            messages = listOf(
                VisionMessage(
                    role = "system",
                    content = listOf(
                        VisionContentPart(type = "text", text = VISION_SYSTEM_PROMPT),
                    ),
                ),
                VisionMessage(
                    role = "user",
                    content = listOf(
                        VisionContentPart(
                            type = "text",
                            text = visionPrompt(width, height),
                        ),
                        VisionContentPart(
                            type = "image_url",
                            imageUrl = VisionImageUrl(url = dataUrl),
                        ),
                    ),
                ),
            ),
            maxTokens = maxTokens,
            temperature = 0.0,
            stream = false,
            thinking = if (disableThinking) ThinkingConfig(type = "disabled") else null,
        )

        val startedAt = System.nanoTime()
        log("视觉请求开始 jpeg=${jpeg.size}B")
        try {
            var response = executeVision(config, endpoint, payload)
            var body = response.use { it.body?.string().orEmpty() }
            val latencyMs = (System.nanoTime() - startedAt) / 1_000_000
            log(
                "视觉请求完成 http=${response.code} response=${body.length}B " +
                    "${latencyMs}ms retried=false",
            )

            if (!response.isSuccessful && response.code == 400 && payload.thinking != null) {
                log("视觉请求被拒绝 thinking 参数（HTTP 400），去掉该字段重试一次")
                payload = payload.copy(thinking = null)
                val retryStartedAt = System.nanoTime()
                response = executeVision(config, endpoint, payload)
                body = response.use { it.body?.string().orEmpty() }
                val retryLatencyMs = (System.nanoTime() - retryStartedAt) / 1_000_000
                log(
                    "视觉请求重试完成 http=${response.code} response=${body.length}B " +
                        "${retryLatencyMs}ms retried=true",
                )
            }

            if (!response.isSuccessful) {
                return@withContext Result.failure(
                    OpenAiException(
                        buildHttpError(response.code, body, config.apiKey, vision = true),
                    ),
                )
            }

            when (val parsed = parseVisionContent(body)) {
                is VisionContent.Content -> Result.success(parsed.text)
                is VisionContent.ReasoningOnly -> {
                    val extracted = extractElementLines(parsed.reasoning)
                    if (extracted.size >= MIN_REASONING_ELEMENT_LINES) {
                        log("从 reasoning 提取元素列表（${extracted.size} 行）")
                        Result.success(extracted.joinToString("\n"))
                    } else {
                        Result.failure(
                            OpenAiException("模型只返回了思考内容，请重试或关闭思考模式"),
                        )
                    }
                }
                VisionContent.Empty -> Result.failure(OpenAiException("视觉模型返回为空"))
            }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            Result.failure(OpenAiException(mapNetworkError(error, config.apiKey), error))
        }
    }

    private fun executeVision(
        config: ApiConfig,
        endpoint: String,
        payload: VisionRequest,
    ): Response {
        val request = Request.Builder()
            .url(endpoint)
            .header("Authorization", "Bearer ${config.apiKey}")
            .header("Content-Type", "application/json")
            .post(json.encodeToString(payload).toRequestBody(JSON_MEDIA_TYPE))
            .build()
        return httpClient.newCall(request).execute()
    }

    private fun execute(config: ApiConfig, endpoint: String, payload: ChatRequest): Response {
        log("POST $endpoint model=${config.model.trim()} key=${maskSecret(config.apiKey)}")
        val request = Request.Builder()
            .url(endpoint)
            .header("Authorization", "Bearer ${config.apiKey}")
            .header("Content-Type", "application/json")
            .post(json.encodeToString(payload).toRequestBody(JSON_MEDIA_TYPE))
            .build()
        return httpClient.newCall(request).execute()
    }

    private fun validate(config: ApiConfig): String? {
        val baseUrl = config.baseUrl.trim()
        if (baseUrl.isEmpty()) return "Base URL 不能为空，请填写 OpenAI 兼容接口地址。"
        val lower = baseUrl.lowercase()
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            return "Base URL 必须以 http:// 或 https:// 开头。"
        }
        if (config.apiKey.isBlank()) return "API Key 不能为空。"
        if (config.model.isBlank()) return "模型名称不能为空。"
        return null
    }

    private fun buildHttpError(
        code: Int,
        body: String,
        apiKey: String,
        vision: Boolean = false,
    ): String {
        // Vision responses may echo request data; never include the server body in an exception,
        // so neither the API key nor the base64 image can leak. Summary below stays actionable.
        val detail = if (vision) {
            ""
        } else {
            redact(body, apiKey)
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(ERROR_BODY_MAX_LENGTH)
        }
        val summary = when (code) {
            400 -> if (vision) {
                "图片请求被拒绝（HTTP 400）：模型可能不支持图片输入，或请求格式不被接受；" +
                    "请换支持视觉的模型。"
            } else {
                "请求格式不被接受（HTTP 400）：请检查模型名称和请求参数。"
            }
            401, 403 -> "认证失败（HTTP $code）：请检查 API Key 是否正确，以及账号是否有该模型的权限。"
            404 -> "接口不存在（HTTP 404）：请检查 Base URL，通常应类似 https://api.deepseek.com/v1。"
            429 -> "请求被限流或额度不足（HTTP 429）：请稍后重试或检查账户余额。"
            in 500..599 -> "服务端异常（HTTP $code）：服务暂时不可用，请稍后重试。"
            else -> "请求失败（HTTP $code）。"
        }
        return if (detail.isBlank()) summary else "$summary 服务端返回：$detail"
    }

    private fun mapNetworkError(error: Exception, apiKey: String): String {
        val detail = redact(error.message ?: error.javaClass.simpleName, apiKey)
        return when (error) {
            is SocketTimeoutException -> "连接超时：请检查网络、代理或稍后重试。"
            is UnknownHostException -> "无法解析服务器地址：请检查 Base URL 和网络连接。"
            is ConnectException -> "无法连接到服务器：请检查网络、代理或 Base URL。"
            is IOException -> "网络请求失败：$detail"
            is IllegalArgumentException -> "请求地址无效：$detail"
            else -> "请求失败：$detail"
        }
    }

    private fun parseContent(body: String, allowReasoningFallback: Boolean = true): String {
        if (body.isBlank()) return ""
        val root = runCatching { json.parseToJsonElement(body) }.getOrNull() as? JsonObject ?: return ""
        val choices = root["choices"] as? JsonArray ?: return ""
        val first = choices.firstOrNull() as? JsonObject ?: return ""
        val message = first["message"] as? JsonObject ?: return ""
        val content = (message["content"] as? JsonPrimitive)?.contentOrNull
        val realContent = content?.takeIf { it.isNotBlank() }
        if (realContent != null) return realContent
        if (!allowReasoningFallback) return ""
        return (message["reasoning_content"] as? JsonPrimitive)?.contentOrNull.orEmpty()
    }

    /**
     * Vision replies must contain a real `content` list. A missing content with a non-empty
     * `reasoning_content` is reported separately so the caller can try extracting element lines
     * instead of feeding free-form reasoning to the UI.
     */
    private fun parseVisionContent(body: String): VisionContent {
        if (body.isBlank()) return VisionContent.Empty
        val root = runCatching { json.parseToJsonElement(body) }.getOrNull() as? JsonObject
            ?: return VisionContent.Empty
        val choices = root["choices"] as? JsonArray ?: return VisionContent.Empty
        val first = choices.firstOrNull() as? JsonObject ?: return VisionContent.Empty
        val message = first["message"] as? JsonObject ?: return VisionContent.Empty

        val content = (message["content"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        if (content.isNotEmpty()) return VisionContent.Content(content)

        val reasoning = (message["reasoning_content"] as? JsonPrimitive)
            ?.contentOrNull
            ?.trim()
            .orEmpty()
        return if (reasoning.isNotEmpty()) {
            VisionContent.ReasoningOnly(reasoning)
        } else {
            VisionContent.Empty
        }
    }

    /** Keeps only reasoning lines matching the documented `[n] ... (Type, x,y)` format. */
    private fun extractElementLines(reasoning: String): List<String> = reasoning
        .lineSequence()
        .map { line ->
            line.trim().trim { it.isWhitespace() || it == '-' || it == '*' || it == '•' || it == '`' }
        }
        .filter { line -> ELEMENT_LINE_REGEX.matches(line) }
        .toList()

    private fun visionPrompt(width: Int, height: Int): String = """
        你是 Android GUI Agent 的视觉感知模块。请阅读这张手机截图（${width}x${height}），只输出当前界面的元素列表，不要解释。
        每行格式（方括号里写从 1 开始的递增数字）：
        [1] 文本 (类型, x,y)
        - 文本：按钮/输入框/列表项的可见文字；没有文字时用极简图标描述
        - 类型：Click / Edit / Scroll / Text / Image
        - x,y：元素中心坐标，归一化到 0~999（x = 中心x / 宽度 * 999，y = 中心y / 高度 * 999）
        只列出画面中真实清晰可见的元素，不要猜测或补全未显示的图标。
        最多 40 行；若界面全黑或没有内容，只输出 EMPTY。
    """.trimIndent()

    private fun previewOf(content: String): String {
        val singleLine = content.replace(Regex("\\s+"), " ").trim()
        return if (singleLine.length > PREVIEW_MAX_LENGTH) {
            singleLine.take(PREVIEW_MAX_LENGTH) + "…"
        } else {
            singleLine
        }
    }

    private fun redact(text: String, apiKey: String): String {
        if (apiKey.isBlank()) return text
        return text.replace(apiKey, maskSecret(apiKey))
    }

    private fun log(message: String) {
        runCatching { logger(message) }
    }

    companion object {
        const val PREVIEW_MAX_LENGTH = 120
        private const val ERROR_BODY_MAX_LENGTH = 300
        private const val MIN_REASONING_ELEMENT_LINES = 3
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val ELEMENT_LINE_REGEX =
            Regex("""^(?:\[\s*[^\]\s]{1,12}\s*]\s*)?(.+?)\(\s*[A-Za-z]+\s*,\s*\d+\s*,\s*\d+\s*\)$""")
        private const val VISION_SYSTEM_PROMPT = "只输出最终元素列表，不要输出思考过程或解释。"

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .build()

        fun defaultJson(): Json = Json {
            ignoreUnknownKeys = true
            isLenient = true
            explicitNulls = false
            encodeDefaults = true
        }

        /** Normalizes a user-entered base URL to a full `/chat/completions` endpoint. */
        fun normalizeEndpoint(baseUrl: String): String {
            val trimmed = baseUrl.trim().trimEnd('/')
            return if (trimmed.endsWith("/chat/completions")) {
                trimmed
            } else {
                "$trimmed/chat/completions"
            }
        }

        /** Normalizes a user-entered Base URL to its `/models` endpoint. */
        fun normalizeModelsEndpoint(baseUrl: String): String {
            val trimmed = baseUrl.trim().trimEnd('/')
            val base = if (trimmed.endsWith("/chat/completions")) {
                trimmed.removeSuffix("/chat/completions")
            } else {
                trimmed
            }
            return if (base.endsWith("/models")) base else "$base/models"
        }

        /** Shows at most the first and last four characters; short secrets are fully masked. */
        fun maskSecret(secret: String): String {
            if (secret.length <= 8) return "****"
            return secret.take(4) + "****" + secret.takeLast(4)
        }
    }

    @Serializable
    private data class ChatRequest(
        val model: String,
        val messages: List<ChatMessage>,
        @SerialName("max_tokens") val maxTokens: Int,
        val temperature: Double,
        val stream: Boolean,
        val thinking: ThinkingConfig? = null,
    )

    @Serializable
    private data class ThinkingConfig(val type: String)

    @Serializable
    private data class VisionRequest(
        val model: String,
        val messages: List<VisionMessage>,
        @SerialName("max_tokens") val maxTokens: Int,
        val temperature: Double,
        val stream: Boolean,
        val thinking: ThinkingConfig? = null,
    )

    @Serializable
    private data class VisionMessage(
        val role: String,
        val content: List<VisionContentPart>,
    )

    @Serializable
    private data class VisionContentPart(
        val type: String,
        val text: String? = null,
        @SerialName("image_url") val imageUrl: VisionImageUrl? = null,
    )

    @Serializable
    private data class VisionImageUrl(val url: String)

    private sealed interface VisionContent {
        data class Content(val text: String) : VisionContent
        data class ReasoningOnly(val reasoning: String) : VisionContent
        data object Empty : VisionContent
    }
}

package cn.lizmt.cpuweb.schedule

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.lizmt.cpuweb.schedule.agenda.AgendaItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.time.LocalDate
import java.time.format.TextStyle
import java.util.Locale

/** Device-local OpenAI-compatible API configuration (BYOK) for bypassing site AI points. */
data class CustomAiConfig(
    val enabled: Boolean,
    val baseUrl: String,
    val apiKey: String,
    val model: String,
) {
    val isReady: Boolean
        get() = enabled && baseUrl.isNotBlank() && apiKey.isNotBlank() && model.isNotBlank()
}

/** Persists custom OpenAI-compatible API settings strictly on this device. */
class CustomAiSettings(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var enabled by mutableStateOf(prefs.getBoolean(KEY_ENABLED, false))
        private set

    var baseUrl by mutableStateOf(prefs.getString(KEY_BASE_URL, DEFAULT_BASE_URL).orEmpty())
        private set

    var apiKey by mutableStateOf(prefs.getString(KEY_API_KEY, "").orEmpty())
        private set

    var model by mutableStateOf(prefs.getString(KEY_MODEL, DEFAULT_MODEL).orEmpty())
        private set

    fun updateEnabled(on: Boolean) {
        enabled = on
        prefs.edit().putBoolean(KEY_ENABLED, on).apply()
    }

    fun updateBaseUrl(value: String) {
        val cleaned = value.trim()
        baseUrl = cleaned
        prefs.edit().putString(KEY_BASE_URL, cleaned).apply()
    }

    fun updateApiKey(value: String) {
        val cleaned = value.trim()
        apiKey = cleaned
        prefs.edit().putString(KEY_API_KEY, cleaned).apply()
    }

    fun updateModel(value: String) {
        val cleaned = value.trim()
        model = cleaned
        prefs.edit().putString(KEY_MODEL, cleaned).apply()
    }

    fun snapshot(): CustomAiConfig = CustomAiConfig(
        enabled = enabled,
        baseUrl = baseUrl,
        apiKey = apiKey,
        model = model,
    )

    companion object {
        private const val PREFS_NAME = "custom_ai_byok"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_BASE_URL = "base_url"
        private const val KEY_API_KEY = "api_key"
        private const val KEY_MODEL = "model"

        const val DEFAULT_BASE_URL = "https://api.openai.com/v1"
        const val DEFAULT_MODEL = "gpt-4o-mini"

        fun load(context: Context): CustomAiConfig {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return CustomAiConfig(
                enabled = prefs.getBoolean(KEY_ENABLED, false),
                baseUrl = prefs.getString(KEY_BASE_URL, DEFAULT_BASE_URL).orEmpty().trim(),
                apiKey = prefs.getString(KEY_API_KEY, "").orEmpty().trim(),
                model = prefs.getString(KEY_MODEL, DEFAULT_MODEL).orEmpty().trim(),
            )
        }
    }
}

/**
 * Lightweight OpenAI-compatible client (zero extra dependencies) for native
 * 截图识别 / 粘贴通知识别 so the test build can use a user-supplied API key
 * without consuming site AI points.
 */
object CustomAiClient {
    private const val CONNECT_TIMEOUT_MS = 20_000
    private const val READ_TIMEOUT_MS = 90_000

    /** Resolves user-entered Base URL into a `/chat/completions` endpoint URL. */
    fun chatCompletionsUrl(rawBaseUrl: String): String {
        val trimmed = rawBaseUrl.trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        return when {
            trimmed.endsWith("/chat/completions") -> trimmed
            trimmed.endsWith("/v1") -> "$trimmed/chat/completions"
            Regex(".*/v\\d+(?:beta\\d*)?$").matches(trimmed) -> "$trimmed/chat/completions"
            else -> "$trimmed/v1/chat/completions"
        }
    }

    /** Strips optional ```json ... ``` fences and returns the outermost JSON object string. */
    fun extractJsonObject(rawContent: String): String {
        var text = rawContent.trim()
        if (text.startsWith("```")) {
            text = text.removePrefix("```json").removePrefix("```JSON").removePrefix("```").trim()
            if (text.endsWith("```")) {
                text = text.removeSuffix("```").trim()
            }
        }
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        return if (start >= 0 && end > start) text.substring(start, end + 1) else text
    }

    /** Parses an OpenAI chat completion response body into normalized [AgendaItem]s. */
    fun parseAgendaCompletion(rawHttpBody: String): Result<List<AgendaItem>> {
        val root = runCatching { JSONObject(rawHttpBody) }.getOrNull()
            ?: return Result.failure(IllegalStateException("自定义 AI 返回格式无法解析"))
        root.optJSONObject("error")?.let { err ->
            val msg = err.optString("message").ifEmpty { err.toString() }
            return Result.failure(IllegalStateException("自定义 AI 报错：$msg"))
        }
        val choices = root.optJSONArray("choices")
        val content = choices?.optJSONObject(0)
            ?.optJSONObject("message")
            ?.optString("content")
            .orEmpty()
        if (content.isBlank()) {
            return Result.failure(IllegalStateException("自定义 AI 未返回有效内容"))
        }
        val jsonPayload = extractJsonObject(content)
        return AgendaExtract.parse(jsonPayload)
    }

    /** Calls the configured OpenAI-compatible model to extract agenda items from a screenshot or notice. */
    suspend fun extractAgenda(
        config: CustomAiConfig,
        imageDataUrl: String? = null,
        text: String? = null,
        today: LocalDate = LocalDate.now(),
    ): Result<List<AgendaItem>> = withContext(Dispatchers.IO) {
        if (!config.isReady) {
            return@withContext Result.failure(IllegalStateException("请先在设置里填完整 Base URL、API Key 和模型名"))
        }
        val endpoint = chatCompletionsUrl(config.baseUrl)
        val weekday = today.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.CHINA)
        val systemPrompt = """
            你是校园日程提取助手。请从用户提供的活动通知截图或文字中提取所有明确的日程/截止时间，严格只输出一个 JSON 对象，不要包含多余解释。
            今天是 $today（$weekday），所有相对日期（如“明天”“本周五”）请换算为具体 YYYY-MM-DD。
            输出格式：
            {"items":[{"title":"简短标题(<=40字)","date":"YYYY-MM-DD","start":"HH:MM","end":"HH:MM","location":"地点","note":"注意事项","remind":30,"repeat":"none"}],"message":""}
            规则：
            1. 没写结束时间时 end 留空字符串 ""；全天事项 start 和 end 均留空 ""。
            2. remind 只能取 -1, 0, 5, 15, 30, 60, 1440；repeat 只能取 none, daily, weekdays, weekly, monthly。
            3. 如果内容里没有任何活动或截止时间，返回 {"items":[],"message":"没有找到明确的时间和安排"}。
        """.trimIndent()

        val userMessage = JSONObject().put("role", "user")
        if (!imageDataUrl.isNullOrBlank()) {
            val parts = JSONArray()
                .put(
                    JSONObject()
                        .put("type", "text")
                        .put("text", text?.takeIf { it.isNotBlank() } ?: "请识别这张截图里的活动或截止时间，按要求输出 JSON。"),
                )
                .put(
                    JSONObject()
                        .put("type", "image_url")
                        .put("image_url", JSONObject().put("url", imageDataUrl)),
                )
            userMessage.put("content", parts)
        } else {
            userMessage.put("content", text.orEmpty().trim().take(4_000))
        }

        val requestBody = JSONObject()
            .put("model", config.model)
            .put("temperature", 0.1)
            .put(
                "messages",
                JSONArray()
                    .put(JSONObject().put("role", "system").put("content", systemPrompt))
                    .put(userMessage),
            )

        postChatCompletion(endpoint, config.apiKey, requestBody).fold(
            onSuccess = { body -> parseAgendaCompletion(body) },
            onFailure = { Result.failure(it) },
        )
    }

    /** Sends a minimal ping request to verify Base URL, API Key, and model availability. */
    suspend fun testConnection(config: CustomAiConfig): Result<String> = withContext(Dispatchers.IO) {
        if (config.baseUrl.isBlank() || config.apiKey.isBlank() || config.model.isBlank()) {
            return@withContext Result.failure(IllegalStateException("请先填写 Base URL、API Key 和模型名"))
        }
        val endpoint = chatCompletionsUrl(config.baseUrl)
        val requestBody = JSONObject()
            .put("model", config.model)
            .put("max_tokens", 8)
            .put(
                "messages",
                JSONArray().put(JSONObject().put("role", "user").put("content", "Reply OK")),
            )
        postChatCompletion(endpoint, config.apiKey, requestBody).mapCatching { body ->
            val root = JSONObject(body)
            root.optJSONObject("error")?.let { err ->
                throw IllegalStateException(err.optString("message").ifEmpty { err.toString() })
            }
            val reply = root.optJSONArray("choices")
                ?.optJSONObject(0)
                ?.optJSONObject("message")
                ?.optString("content")
                .orEmpty()
                .trim()
            if (reply.isEmpty()) "连接成功" else "连接成功：$reply"
        }
    }

    private fun postChatCompletion(endpoint: String, apiKey: String, payload: JSONObject): Result<String> = runCatching {
        val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            setRequestProperty("Authorization", "Bearer $apiKey")
        }
        try {
            connection.outputStream.use { out ->
                out.write(payload.toString().toByteArray(StandardCharsets.UTF_8))
            }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.use {
                BufferedReader(InputStreamReader(it, StandardCharsets.UTF_8)).readText()
            }.orEmpty()
            if (code !in 200..299) {
                val apiMsg = runCatching { JSONObject(body).optJSONObject("error")?.optString("message") }.getOrNull()
                throw IllegalStateException(apiMsg?.takeIf { it.isNotBlank() } ?: "HTTP $code：请求失败")
            }
            body
        } finally {
            connection.disconnect()
        }
    }
}

/** Drop-in Compose settings block for configuring a personal OpenAI-compatible API key. */
@Composable
fun CustomAiSettingsSection(context: Context) {
    val settings = remember(context) { CustomAiSettings(context) }
    val scope = rememberCoroutineScope()
    val meta = MaterialTheme.colorScheme.onSurfaceVariant
    var showKey by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var statusIsError by remember { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("使用自己的 API Key（不扣站点点数）", fontSize = 15.sp)
                Text(
                    "开启后，截图识别与粘贴通知识别日程将直连你填写的 OpenAI 兼容接口。",
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    color = meta,
                )
            }
            Spacer(Modifier.width(10.dp))
            Switch(checked = settings.enabled, onCheckedChange = { settings.updateEnabled(it) })
        }

        if (settings.enabled) {
            OutlinedTextField(
                value = settings.baseUrl,
                onValueChange = { settings.updateBaseUrl(it) },
                label = { Text("Base URL") },
                placeholder = { Text(CustomAiSettings.DEFAULT_BASE_URL) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = settings.apiKey,
                onValueChange = { settings.updateApiKey(it) },
                label = { Text("API Key") },
                placeholder = { Text("sk-...") },
                singleLine = true,
                visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    TextButton(onClick = { showKey = !showKey }) {
                        Text(if (showKey) "隐藏" else "显示", fontSize = 12.sp)
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = settings.model,
                onValueChange = { settings.updateModel(it) },
                label = { Text("模型名称（截图识别需支持视觉）") },
                placeholder = { Text("gpt-4o-mini / qwen-vl-max / gemini-2.5-flash") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedButton(
                onClick = {
                    testing = true
                    status = ""
                    statusIsError = false
                    scope.launch {
                        val result = CustomAiClient.testConnection(settings.snapshot())
                        testing = false
                        result.onSuccess {
                            status = it
                            statusIsError = false
                        }.onFailure {
                            status = it.message.orEmpty().ifEmpty { "连接失败，请检查地址与 Key" }
                            statusIsError = true
                        }
                    }
                },
                enabled = !testing,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (testing) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text("测试中…")
                } else {
                    Text("测试 API 连接")
                }
            }
            if (status.isNotEmpty()) {
                Text(
                    status,
                    fontSize = 12.sp,
                    color = if (statusIsError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                )
            }
            Spacer(Modifier.height(2.dp))
        }
    }
}

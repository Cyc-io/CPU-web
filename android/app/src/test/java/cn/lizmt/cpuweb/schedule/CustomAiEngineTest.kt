package cn.lizmt.cpuweb.schedule

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class CustomAiEngineTest {
    @Test
    fun normalizesOpenAiCompatibleEndpointUrls() {
        assertEquals(
            "https://api.openai.com/v1/chat/completions",
            CustomAiClient.chatCompletionsUrl("https://api.openai.com/v1"),
        )
        assertEquals(
            "https://api.openai.com/v1/chat/completions",
            CustomAiClient.chatCompletionsUrl("https://api.openai.com/v1/"),
        )
        assertEquals(
            "https://api.example.com/v1/chat/completions",
            CustomAiClient.chatCompletionsUrl("https://api.example.com"),
        )
        assertEquals(
            "https://api.example.com/v1/chat/completions",
            CustomAiClient.chatCompletionsUrl("https://api.example.com/v1/chat/completions"),
        )
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/chat/completions",
            CustomAiClient.chatCompletionsUrl("https://generativelanguage.googleapis.com/v1beta/"),
        )
    }

    @Test
    fun parsesFencedJsonCompletionIntoAgendaItems() {
        val fenced = """
            ```json
            {"items":[{"title":"学术讲座","date":"2026-12-15","start":"14:00","end":"16:00","location":"药学楼101","note":"带学生证","remind":30,"repeat":"none"}],"message":""}
            ```
        """.trimIndent()
        val responseBody = JSONObject()
            .put(
                "choices",
                JSONArray().put(
                    JSONObject().put("message", JSONObject().put("content", fenced)),
                ),
            )
            .toString()

        val items = CustomAiClient.parseAgendaCompletion(responseBody).getOrThrow()
        assertEquals(1, items.size)
        val item = items.single()
        assertEquals("学术讲座", item.title)
        assertEquals("2026-12-15", item.date)
        assertEquals("14:00", item.start)
        assertEquals("16:00", item.end)
        assertEquals("药学楼101", item.location)
        assertEquals(30, item.remind)
        assertEquals("assistant", item.origin)
    }

    @Test
    fun surfacesApiErrorsFromCompletionPayload() {
        val errorBody = JSONObject()
            .put("error", JSONObject().put("message", "Invalid API key"))
            .toString()
        val result = CustomAiClient.parseAgendaCompletion(errorBody)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("Invalid API key"))
    }

    @Test
    fun persistsCustomAiSettingsOnDevice() {
        val context = RuntimeEnvironment.getApplication()
        val settings = CustomAiSettings(context)
        assertFalse(settings.snapshot().isReady)

        settings.updateEnabled(true)
        settings.updateBaseUrl("https://api.siliconflow.cn/v1")
        settings.updateApiKey("sk-test-123")
        settings.updateModel("Qwen/Qwen2.5-VL-72B-Instruct")

        val loaded = CustomAiSettings.load(context)
        assertTrue(loaded.isReady)
        assertEquals("https://api.siliconflow.cn/v1", loaded.baseUrl)
        assertEquals("sk-test-123", loaded.apiKey)
        assertEquals("Qwen/Qwen2.5-VL-72B-Instruct", loaded.model)
    }
}

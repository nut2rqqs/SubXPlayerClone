package com.subxclone.player.data.translation

import com.subxclone.player.data.settings.ApiKeySettingsStore
import com.subxclone.player.domain.model.SubtitleCue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

data class WordBreakdownResult(
    val reading: String,
    val meaningThai: String,
    val vocabList: List<String>
)

class SubtitleWordExplainer(private val settingsStore: ApiKeySettingsStore) {
    private val json = Json { ignoreUnknownKeys = true }
    private val mediaType = "application/json; charset=utf-8".toMediaType()
    private val counter = AtomicInteger(0)
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    suspend fun explainCue(cue: SubtitleCue): WordBreakdownResult = withContext(Dispatchers.IO) {
        val groqKeys = settingsStore.getParsedGroqKeys()
        if (groqKeys.isNotEmpty()) {
            val key = groqKeys[(counter.getAndIncrement() and Int.MAX_VALUE) % groqKeys.size]
            callExplainApi(
                url = "https://api.groq.com/openai/v1/chat/completions",
                key = key,
                model = "qwen/qwen3.8-27b",
                disableReasoning = true,
                sourceText = cue.sourceText
            )?.let { return@withContext it }
        }

        val fb = settingsStore.getFallbackConfig()
        if (fb.apiKeys.isNotEmpty() && fb.modelId.isNotBlank()) {
            val key = fb.apiKeys[(counter.getAndIncrement() and Int.MAX_VALUE) % fb.apiKeys.size]
            callExplainApi(
                url = fb.endpointUrl,
                key = key,
                model = fb.modelId,
                disableReasoning = false,
                sourceText = cue.sourceText
            )?.let { return@withContext it }
        }

        WordBreakdownResult(
            reading = cue.sourceText,
            meaningThai = cue.translatedText ?: "กรุณาตั้งค่า API Key เพื่อดูคำอธิบายศัพท์รายคำ",
            vocabList = emptyList()
        )
    }

    private fun callExplainApi(
        url: String,
        key: String,
        model: String,
        disableReasoning: Boolean,
        sourceText: String
    ): WordBreakdownResult? = runCatching {
        val prompt = """
Analyze this CJK dialogue line for a Thai learner without censoring slang:
"$sourceText"
Return strictly JSON object with keys:
- "reading": romanization / pronunciation (Pinyin, Romaji, or Revised Romanization)
- "meaning_th": natural Thai translation
- "words": array of strings formatted as "คำศัพท์ (คำอ่าน) = ความหมายไทย"
""".trimIndent()

        val bodyJson = buildJsonObject {
            put("model", model)
            if (disableReasoning) put("reasoning_effort", "none")
            put("temperature", 0.3)
            put("max_completion_tokens", 700)
            putJsonObject("response_format") { put("type", "json_object") }
            put("messages", buildJsonArray {
                add(buildJsonObject { put("role", "user"); put("content", prompt) })
            })
        }.toString()

        val req = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer $key")
            .post(bodyJson.toRequestBody(mediaType))
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val raw = resp.body?.string() ?: return null
            val content = json.parseToJsonElement(raw).jsonObject["choices"]
                ?.jsonArray?.firstOrNull()?.jsonObject?.get("message")
                ?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull ?: return null
            val cleaned = content.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
            val obj = json.parseToJsonElement(cleaned).jsonObject
            val reading = obj["reading"]?.jsonPrimitive?.contentOrNull ?: ""
            val meaning = obj["meaning_th"]?.jsonPrimitive?.contentOrNull ?: ""
            val words = obj["words"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList()
            if (reading.isBlank() && words.isEmpty()) return null
            WordBreakdownResult(reading, meaning, words)
        }
    }.getOrNull()
}

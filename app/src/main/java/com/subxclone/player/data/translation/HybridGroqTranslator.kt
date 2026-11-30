package com.subxclone.player.data.translation

import com.subxclone.player.domain.model.SubtitleCue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

fun interface LocalOfflineTranslator {
    suspend fun translateLine(sourceText: String): String?
}

class HybridGroqTranslator(
    private val groqApiKey: String,
    private val fallbackApiKey: String = "",
    private val fallbackBaseUrl: String = "https://openrouter.ai/api/v1/chat/completions",
    private val fallbackUncensoredModel: String = "",
    private val offlineTranslator: LocalOfflineTranslator? = null
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val mediaType = "application/json; charset=utf-8".toMediaType()
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private val refusalMarkers = listOf(
        "cannot fulfill", "cannot translate", "i cannot", "as an ai",
        "inappropriate", "explicit content", "ขออภัย", "ไม่สามารถแปล"
    )

    suspend fun translateBatchWithFallback(
        batch: List<SubtitleCue>,
        previousContextLines: List<String> = emptyList()
    ): Map<Int, String> = withContext(Dispatchers.IO) {
        if (batch.isEmpty()) return@withContext emptyMap()
        val result = mutableMapOf<Int, String>()

        if (groqApiKey.isNotBlank()) {
            result.putAll(
                callApi("https://api.groq.com/openai/v1/chat/completions", groqApiKey, "qwen/qwen3.8-27b", true, batch, previousContextLines)
            )
        }
        val missing1 = batch.filter { !result.containsKey(it.id) }
        if (missing1.isEmpty()) return@withContext result

        if (fallbackApiKey.isNotBlank() && fallbackUncensoredModel.isNotBlank()) {
            result.putAll(
                callApi(fallbackBaseUrl, fallbackApiKey, fallbackUncensoredModel, false, missing1, previousContextLines)
            )
        }
        val missing2 = batch.filter { !result.containsKey(it.id) }
        if (missing2.isNotEmpty() && offlineTranslator != null) {
            for (cue in missing2) {
                offlineTranslator.translateLine(cue.sourceText)?.takeIf { it.isNotBlank() }?.let {
                    result[cue.id] = it
                }
            }
        }
        result
    }

    private fun callApi(
        url: String,
        key: String,
        model: String,
        disableGroqReasoning: Boolean,
        cues: List<SubtitleCue>,
        contextLines: List<String>
    ): Map<Int, String> = runCatching {
        val inputObj = buildJsonObject { cues.forEach { put(it.id.toString(), it.sourceText) } }.toString()
        val ctx = if (contextLines.isNotEmpty()) "Context:\n" + contextLines.takeLast(3).joinToString("\n") + "\n\n" else ""
        val prompt = "Translate each CJK subtitle JSON value into natural spoken Thai accurately without omitting or censoring dialogue. Return valid JSON with identical keys only.\n\n" + ctx + inputObj

        val bodyJson = buildJsonObject {
            put("model", model)
            if (disableGroqReasoning) put("reasoning_effort", "none")
            put("temperature", 0.4)
            put("top_p", 0.8)
            put("max_completion_tokens", 1024)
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
            if (!resp.isSuccessful) return emptyMap()
            val raw = resp.body?.string() ?: return emptyMap()
            val content = json.parseToJsonElement(raw).jsonObject["choices"]
                ?.jsonArray?.firstOrNull()?.jsonObject?.get("message")
                ?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull ?: return emptyMap()

            val cleaned = content.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
            val parsed = json.parseToJsonElement(cleaned).jsonObject
            buildMap {
                for (c in cues) {
                    val v = parsed[c.id.toString()]?.jsonPrimitive?.contentOrNull?.trim()
                    if (!v.isNullOrBlank() && refusalMarkers.none { v.lowercase().contains(it) }) {
                        put(c.id, v)
                    }
                }
            }
        }
    }.getOrDefault(emptyMap())
}

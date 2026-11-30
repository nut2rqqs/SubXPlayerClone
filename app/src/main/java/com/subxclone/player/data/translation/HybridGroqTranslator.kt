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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

fun interface LocalOfflineTranslator {
    suspend fun translateLine(sourceText: String): String?
}

class HybridGroqTranslator(
    private val settingsStore: ApiKeySettingsStore,
    private val offlineTranslator: LocalOfflineTranslator? = null
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val mediaType = "application/json; charset=utf-8".toMediaType()
    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .build()

    /** Last HTTP status from a translation API call (-1 = network/parse error). For diagnostics. */
    @Volatile var lastHttpCode: Int = 0
        private set

    private val groqRoundRobin = AtomicInteger(0)
    private val fallbackRoundRobin = AtomicInteger(0)
    private val keyCooldownUntilMs = ConcurrentHashMap<String, Long>()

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

        // ชั้นที่ 1: หมุนเวียนคีย์ Groq (Multi-Key Round-Robin + สลับคีย์ทันทีเมื่อเจอ HTTP 429)
        val groqKeys = settingsStore.getParsedGroqKeys()
        if (groqKeys.isNotEmpty()) {
            val groqOut = callWithKeyRotation(
                keys = groqKeys,
                counter = groqRoundRobin,
                url = "https://api.groq.com/openai/v1/chat/completions",
                model = "qwen/qwen3.8-27b",
                disableGroqReasoning = true,
                cues = batch,
                contextLines = previousContextLines
            )
            result.putAll(groqOut)
        }

        val missingAfterGroq = batch.filter { !result.containsKey(it.id) }
        if (missingAfterGroq.isEmpty()) return@withContext result

        // ชั้นที่ 2: คีย์สำรอง 18+ Uncensored (เช่น OpenRouter)
        val fb = settingsStore.getFallbackConfig()
        if (fb.apiKeys.isNotEmpty() && fb.modelId.isNotBlank()) {
            val fbOut = callWithKeyRotation(
                keys = fb.apiKeys,
                counter = fallbackRoundRobin,
                url = fb.endpointUrl,
                model = fb.modelId,
                disableGroqReasoning = false,
                cues = missingAfterGroq,
                contextLines = previousContextLines
            )
            result.putAll(fbOut)
        }

        // ชั้นที่ 3: Google ML Kit บนเครื่อง (ไม่มีการปฏิเสธคำแปล 100%)
        val stillMissing = batch.filter { !result.containsKey(it.id) }
        if (stillMissing.isNotEmpty() && offlineTranslator != null) {
            for (cue in stillMissing) {
                offlineTranslator.translateLine(cue.sourceText)?.takeIf { it.isNotBlank() }?.let {
                    result[cue.id] = it
                }
            }
        }
        result
    }

    private fun callWithKeyRotation(
        keys: List<String>,
        counter: AtomicInteger,
        url: String,
        model: String,
        disableGroqReasoning: Boolean,
        cues: List<SubtitleCue>,
        contextLines: List<String>
    ): Map<Int, String> {
        val now = System.currentTimeMillis()
        val total = keys.size
        val startIdx = (counter.getAndIncrement() and Int.MAX_VALUE) % total

        for (attempt in 0 until total) {
            val key = keys[(startIdx + attempt) % total]
            val cooldownUntil = keyCooldownUntilMs[key] ?: 0L
            if (now < cooldownUntil && total > 1) continue

            val (httpCode, parsedMap) = executeSingleRequest(url, key, model, disableGroqReasoning, cues, contextLines)
            lastHttpCode = httpCode
            if (httpCode == 429) {
                // พักคีย์ที่ติด Rate Limit 60 วินาที แล้ววนไปลองคีย์ตัวถัดไปทันที
                keyCooldownUntilMs[key] = System.currentTimeMillis() + 60_000L
                continue
            }
            if (parsedMap.isNotEmpty()) return parsedMap
        }
        return emptyMap()
    }

    private fun executeSingleRequest(
        url: String,
        key: String,
        model: String,
        disableGroqReasoning: Boolean,
        cues: List<SubtitleCue>,
        contextLines: List<String>
    ): Pair<Int, Map<Int, String>> = runCatching {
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
            val code = resp.code
            if (!resp.isSuccessful) return Pair(code, emptyMap())
            val raw = resp.body?.string() ?: return Pair(code, emptyMap())
            val content = json.parseToJsonElement(raw).jsonObject["choices"]
                ?.jsonArray?.firstOrNull()?.jsonObject?.get("message")
                ?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull ?: return Pair(code, emptyMap())

            val cleaned = content.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
            val parsed = json.parseToJsonElement(cleaned).jsonObject
            val valid = buildMap {
                for (c in cues) {
                    val v = parsed[c.id.toString()]?.jsonPrimitive?.contentOrNull?.trim()
                    if (!v.isNullOrBlank() && refusalMarkers.none { v.lowercase().contains(it) }) {
                        put(c.id, v)
                    }
                }
            }
            Pair(code, valid)
        }
    }.getOrDefault(Pair(-1, emptyMap()))
}

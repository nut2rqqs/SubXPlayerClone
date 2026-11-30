package com.subxclone.player.data.settings

import android.content.Context
import com.subxclone.player.BuildConfig

data class FallbackConfig(
    val apiKeys: List<String>,
    val endpointUrl: String,
    val modelId: String
)

class ApiKeySettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences("subx_ai_settings", Context.MODE_PRIVATE)

    fun getRawGroqKeysText(): String =
        prefs.getString("groq_keys", null)?.takeIf { it.isNotBlank() } ?: BuildConfig.GROQ_API_KEY

    fun getRawFallbackKeysText(): String =
        prefs.getString("fallback_keys", null)?.takeIf { it.isNotBlank() } ?: BuildConfig.FALLBACK_API_KEY

    fun getFallbackModel(): String =
        prefs.getString("fallback_model", null)?.takeIf { it.isNotBlank() }
            ?: BuildConfig.FALLBACK_MODEL.ifBlank { "qwen/qwen-2.5-72b-instruct" }

    fun getFallbackEndpoint(): String =
        prefs.getString("fallback_url", null)?.takeIf { it.isNotBlank() }
            ?: "https://openrouter.ai/api/v1/chat/completions"

    fun getParsedGroqKeys(): List<String> = parseKeyList(getRawGroqKeysText())

    fun getFallbackConfig(): FallbackConfig = FallbackConfig(
        apiKeys = parseKeyList(getRawFallbackKeysText()),
        endpointUrl = getFallbackEndpoint(),
        modelId = getFallbackModel()
    )

    fun saveSettings(groqKeysRaw: String, fallbackKeysRaw: String, fallbackModel: String, fallbackUrl: String) {
        prefs.edit()
            .putString("groq_keys", groqKeysRaw.trim())
            .putString("fallback_keys", fallbackKeysRaw.trim())
            .putString("fallback_model", fallbackModel.trim())
            .putString("fallback_url", fallbackUrl.trim())
            .apply()
    }

    private fun parseKeyList(raw: String): List<String> =
        raw.split(',', '\n', '\r', ';', ' ')
            .map { it.trim() }
            .filter { it.length >= 12 }
            .distinct()
}

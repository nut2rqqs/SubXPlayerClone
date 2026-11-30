package com.subxclone.player.data.translation

import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.tasks.await

class MlKitOfflineTranslator : LocalOfflineTranslator {
    private val langIdentifier = LanguageIdentification.getClient()

    override suspend fun translateLine(sourceText: String): String? = runCatching {
        val detected = langIdentifier.identifyLanguage(sourceText).await()
        val srcLang = when {
            detected.startsWith("ja") -> TranslateLanguage.JAPANESE
            detected.startsWith("ko") -> TranslateLanguage.KOREAN
            else -> TranslateLanguage.CHINESE
        }
        val options = TranslatorOptions.Builder()
            .setSourceLanguage(srcLang)
            .setTargetLanguage(TranslateLanguage.THAI)
            .build()
        val client = Translation.getClient(options)
        try {
            client.downloadModelIfNeeded(DownloadConditions.Builder().build()).await()
            client.translate(sourceText).await()
        } finally {
            client.close()
        }
    }.getOrNull()
}

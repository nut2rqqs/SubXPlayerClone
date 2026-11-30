package com.subxclone.player.data.model

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

data class ModelDownloadState(
    val isInstalled: Boolean = false,
    val isDownloading: Boolean = false,
    val progressPercent: Int = 0,
    val downloadedMb: Float = 0f,
    val totalMb: Float = 228.5f,
    val errorMessage: String? = null
)

class ModelDownloadManager(private val modelDir: File) {
    companion object {
        private const val BASE_HF =
            "https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main"
        private const val MODEL_URL = "$BASE_HF/model.int8.onnx"
        private const val TOKENS_URL = "$BASE_HF/tokens.txt"
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val _state = MutableStateFlow(ModelDownloadState(isInstalled = checkInstalled()))
    val state: StateFlow<ModelDownloadState> = _state.asStateFlow()

    fun checkInstalled(): Boolean {
        val m = File(modelDir, "model.int8.onnx")
        val t = File(modelDir, "tokens.txt")
        return m.exists() && m.length() > 100_000_000L && t.exists() && t.length() > 10_000L
    }

    suspend fun downloadSenseVoiceModel(onComplete: () -> Unit) = withContext(Dispatchers.IO) {
        if (_state.value.isDownloading) return@withContext
        modelDir.mkdirs()
        _state.value = ModelDownloadState(isInstalled = false, isDownloading = true, progressPercent = 1)

        runCatching {
            downloadFile(TOKENS_URL, File(modelDir, "tokens.txt.tmp"), File(modelDir, "tokens.txt"), trackProgress = false)
            downloadFile(MODEL_URL, File(modelDir, "model.int8.onnx.tmp"), File(modelDir, "model.int8.onnx"), trackProgress = true)
        }.onSuccess {
            val installed = checkInstalled()
            _state.value = ModelDownloadState(isInstalled = installed, isDownloading = false, progressPercent = 100)
            if (installed) onComplete()
        }.onFailure { err ->
            _state.value = ModelDownloadState(
                isInstalled = checkInstalled(),
                isDownloading = false,
                errorMessage = "ดาวน์โหลดไม่สำเร็จ: ${err.localizedMessage ?: "ตรวจสอบอินเทอร์เน็ต"}"
            )
        }
    }

    private fun downloadFile(url: String, tmpFile: File, finalFile: File, trackProgress: Boolean) {
        val req = Request.Builder().url(url).build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("HTTP ${resp.code}")
            val body = resp.body ?: error("Empty response body")
            val totalBytes = body.contentLength().takeIf { it > 0L } ?: 239_233_841L

            body.byteStream().use { input ->
                FileOutputStream(tmpFile).use { output ->
                    val buf = ByteArray(64 * 1024)
                    var downloaded = 0L
                    var read: Int
                    var lastEmitMs = 0L
                    while (input.read(buf).also { read = it } != -1) {
                        output.write(buf, 0, read)
                        downloaded += read
                        if (trackProgress) {
                            val now = System.currentTimeMillis()
                            if (now - lastEmitMs > 150L) {
                                lastEmitMs = now
                                val pct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(1, 99)
                                _state.value = _state.value.copy(
                                    progressPercent = pct,
                                    downloadedMb = downloaded / 1_048_576f,
                                    totalMb = totalBytes / 1_048_576f
                                )
                            }
                        }
                    }
                    output.flush()
                }
            }
            if (finalFile.exists()) finalFile.delete()
            if (!tmpFile.renameTo(finalFile)) {
                tmpFile.copyTo(finalFile, overwrite = true)
                tmpFile.delete()
            }
        }
    }
}

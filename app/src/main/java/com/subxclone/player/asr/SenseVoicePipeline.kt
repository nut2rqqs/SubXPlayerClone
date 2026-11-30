package com.subxclone.player.asr

import android.net.Uri
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.subxclone.player.data.translation.HybridGroqTranslator
import com.subxclone.player.domain.model.SrtCacheManager
import com.subxclone.player.domain.model.SubtitleCue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

class SenseVoiceRecognizer(modelDir: File) {
    private val recognizer: OfflineRecognizer? = runCatching {
        val modelFile = File(modelDir, "model.int8.onnx")
        val tokensFile = File(modelDir, "tokens.txt")
        if (!modelFile.exists() || !tokensFile.exists()) return@runCatching null

        val senseVoiceConfig = OfflineSenseVoiceModelConfig(
            model = modelFile.absolutePath,
            language = "",
            useInverseTextNormalization = true
        )
        val modelConfig = OfflineModelConfig(
            senseVoice = senseVoiceConfig,
            tokens = tokensFile.absolutePath,
            numThreads = 4,
            provider = "cpu"
        )
        val config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
            modelConfig = modelConfig
        )
        OfflineRecognizer(assetManager = null, config = config)
    }.getOrNull()

    fun isReady(): Boolean = recognizer != null

    fun transcribe16kMono(samples: FloatArray): String {
        val engine = recognizer ?: return ""
        val stream = engine.createStream()
        return try {
            stream.acceptWaveform(samples, 16000)
            engine.decode(stream)
            engine.getResult(stream).text.trim()
        } finally {
            stream.release()
        }
    }

    fun release() {
        recognizer?.release()
    }
}

class LookAheadSubtitleController(
    private val scope: CoroutineScope,
    private val extractor: Mp4PcmLookAheadExtractor,
    private val recognizer: SenseVoiceRecognizer,
    private val translator: HybridGroqTranslator,
    private val cacheDir: File
) {
    private var activeJob: Job? = null
    private val _cues = MutableStateFlow<List<SubtitleCue>>(emptyList())
    val cues: StateFlow<List<SubtitleCue>> = _cues.asStateFlow()

    fun startOrSeek(uri: Uri, startPositionMs: Long, playbackPosProvider: () -> Long) {
        activeJob?.cancel()
        if (!recognizer.isReady()) return

        activeJob = scope.launch(Dispatchers.IO) {
            val pending = mutableListOf<SubtitleCue>()
            val recentSource = ArrayDeque<String>()

            extractor.extractSpeechSegments(uri, startPositionMs, playbackPosProvider).collect { seg ->
                val text = recognizer.transcribe16kMono(seg.pcm16kMono)
                if (text.isNotBlank()) {
                    pending.add(SubtitleCue(seg.index, seg.startMs, seg.endMs, text))
                    val threshold = if (_cues.value.isEmpty()) 2 else 8
                    if (pending.size >= threshold) {
                        flushBatch(uri, pending.toList(), recentSource.toList())
                        pending.forEach {
                            recentSource.addLast(it.sourceText)
                            if (recentSource.size > 3) recentSource.removeFirst()
                        }
                        pending.clear()
                    }
                }
            }
            if (pending.isNotEmpty()) {
                flushBatch(uri, pending.toList(), recentSource.toList())
            }
        }
    }

    private suspend fun flushBatch(uri: Uri, batch: List<SubtitleCue>, contextLines: List<String>) {
        val translated = translator.translateBatchWithFallback(batch, contextLines)
        val merged = batch.map { it.copy(translatedText = translated[it.id] ?: it.sourceText) }
        _cues.update { old ->
            val filtered = old.filter { existing -> merged.none { m -> m.startMs == existing.startMs } }
            (filtered + merged).sortedBy { it.startMs }
        }
        val srtFile = File(cacheDir, "subcache_${uri.toString().hashCode()}.srt")
        runCatching { SrtCacheManager.exportToSrt(_cues.value, srtFile) }
    }
}

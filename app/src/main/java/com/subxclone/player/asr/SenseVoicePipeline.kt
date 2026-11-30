package com.subxclone.player.asr

import android.content.Context
import android.net.Uri
import com.k2fsa.sherpa.onnx.*
import com.subxclone.player.data.translation.HybridGroqTranslator
import com.subxclone.player.domain.model.SrtCacheManager
import com.subxclone.player.domain.model.SubtitleCue
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.File

private const val MAX_TRANSLATE_BATCH = 4

class SenseVoicePipeline(
    private val context: Context,
    private val modelDir: File,
    private val translator: HybridGroqTranslator,
    private val scope: CoroutineScope
) {
    private val extractor = Mp4PcmLookAheadExtractor(context, maxLookAheadMs = 45_000L)
    private var recognizer: OfflineRecognizer? = null
    private var activeJob: Job? = null

    private val _cues = MutableStateFlow<List<SubtitleCue>>(emptyList())
    val cues: StateFlow<List<SubtitleCue>> = _cues.asStateFlow()

    private val _statusText = MutableStateFlow("พร้อมทำงาน")
    val statusText: StateFlow<String> = _statusText.asStateFlow()

    init {
        reloadModelIfAvailable()
    }

    @Synchronized
    fun isModelReady(): Boolean = recognizer != null

    @Synchronized
    fun reloadModelIfAvailable(): Boolean {
        val modelFile = File(modelDir, "model.int8.onnx")
        val tokensFile = File(modelDir, "tokens.txt")
        if (!modelFile.exists() || !tokensFile.exists() || modelFile.length() < 100_000_000L) {
            _statusText.value = "ยังไม่ได้ติดตั้งโมเดล SenseVoice (กดดาวน์โหลดที่หน้าแรก)"
            return false
        }
        return runCatching {
            recognizer?.release()
            val senseConfig = OfflineSenseVoiceModelConfig(
                model = modelFile.absolutePath,
                language = "auto",
                useInverseTextNormalization = true
            )
            val modelConfig = OfflineModelConfig(
                senseVoice = senseConfig,
                tokens = tokensFile.absolutePath,
                numThreads = 4,
                debug = false,
                provider = "cpu"
            )
            recognizer = OfflineRecognizer(
                assetManager = null,
                config = OfflineRecognizerConfig(
                    featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
                    modelConfig = modelConfig
                )
            )
            _statusText.value = "โมเดล SenseVoice CJK พร้อมใช้งาน"
            true
        }.getOrElse { err ->
            _statusText.value = "โหลดโมเดลไม่สำเร็จ: ${err.localizedMessage ?: "ไฟล์ไม่สมบูรณ์"}"
            false
        }
    }

    fun startOrSeek(
        videoUri: Uri,
        startPosMs: Long,
        srtCacheFile: File,
        positionProvider: () -> Long
    ) {
        activeJob?.cancel()

        // โหลดซับที่เคยแคชไว้ขึ้นมาแสดงทันทีหากเปิดคลิปซ้ำ
        if (_cues.value.isEmpty() && srtCacheFile.exists()) {
            val cached = SrtCacheManager.loadFromSrt(srtCacheFile)
            if (cached.isNotEmpty()) {
                _cues.value = cached
                _statusText.value = "โหลดซับจากแคชแล้ว ${cached.size} ประโยค"
            }
        }

        val activeRecognizer = recognizer
        if (activeRecognizer == null && !reloadModelIfAvailable()) {
            _statusText.value = "กรุณากลับไปหน้าแรกเพื่อกดดาวน์โหลดโมเดล AI ก่อน"
            return
        }

        activeJob = scope.launch(Dispatchers.Default) {
            // ASR and translation run in parallel: ASR never waits for the network.
            val translateChannel = kotlinx.coroutines.channels.Channel<SubtitleCue>(kotlinx.coroutines.channels.Channel.UNLIMITED)
            val translateJob = launch(Dispatchers.IO) {
                val history = ArrayDeque<String>(4)
                while (true) {
                    val first = translateChannel.receiveCatching().getOrNull() ?: break
                    val batch = mutableListOf(first)
                    // gather a few more cues, but never wait longer than ~0.8s
                    withTimeoutOrNull(800L) {
                        while (batch.size < MAX_TRANSLATE_BATCH) {
                            val next = translateChannel.receiveCatching().getOrNull() ?: break
                            batch.add(next)
                        }
                    }
                    flushBatch(batch.toList(), history, srtCacheFile)
                }
            }
            _statusText.value = "กำลังสกัดเสียงล่วงหน้า..."

            try {
                extractor.extractSpeechSegments(videoUri, startPosMs, positionProvider)
                    .collect { seg ->
                        val rec = recognizer ?: return@collect
                        // ข้ามช่วงที่มีซับในแคชอยู่แล้ว
                        val alreadyCovered = _cues.value.any {
                            kotlin.math.abs(it.startMs - seg.startMs) < 600L && !it.translatedText.isNullOrBlank()
                        }
                        if (alreadyCovered) return@collect

                        val stream = rec.createStream()
                        val text = try {
                            stream.acceptWaveform(seg.pcm16kMono, 16000)
                            rec.decode(stream)
                            rec.getResult(stream).text.trim()
                        } finally {
                            stream.release()
                        }

                        if (text.isNotEmpty()) {
                            val cue = SubtitleCue(seg.startMs.toInt(), seg.startMs, seg.endMs, text) // id = startMs: stable across seeks
                            upsertCue(cue)
                            translateChannel.trySend(cue)
                            _statusText.value = "ถอดเสียงล่วงหน้าได้ ${_cues.value.size} ประโยค"
                        }
                    }
            } finally {
                translateChannel.close()
            }
            translateJob.join()
            _statusText.value = "พร้อมเล่นซับครบ ${_cues.value.size} ประโยค"
        }
    }

    fun resetForNewVideo() {
        activeJob?.cancel()
        _cues.value = emptyList()
    }

    private suspend fun flushBatch(
        batch: List<SubtitleCue>,
        history: ArrayDeque<String>,
        srtCacheFile: File
    ) {
        _statusText.value = "กำลังแปลไทย (${batch.size} ประโยค)..."
        val translatedMap = translator.translateBatchWithFallback(batch, history.toList())
        _cues.update { list ->
            list.map { c -> translatedMap[c.id]?.let { t -> c.copy(translatedText = t) } ?: c }
        }
        batch.forEach { c ->
            if (history.size >= 3) history.removeFirst()
            history.addLast("${c.sourceText} -> ${translatedMap[c.id] ?: ""}")
        }
        runCatching { SrtCacheManager.exportToSrt(_cues.value, srtCacheFile) }
        _statusText.value = if (translatedMap.size < batch.size)
            "แปลไม่ครบ ${translatedMap.size}/${batch.size} (HTTP ${translator.lastHttpCode})"
        else "ซับพร้อมแสดงผล (${_cues.value.size} ประโยค)"
    }

    private fun upsertCue(cue: SubtitleCue) {
        _cues.update { cur -> (cur.filterNot { it.id == cue.id } + cue).sortedBy { it.startMs } }
    }

    @Synchronized
    fun release() {
        activeJob?.cancel()
        recognizer?.release()
        recognizer = null
    }
}

package com.subxclone.player.asr

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sqrt

data class SpeechSegment(
    val index: Int,
    val startMs: Long,
    val endMs: Long,
    val pcm16kMono: FloatArray
)

/**
 * Mp4PcmLookAheadExtractor
 *
 * ดึงเฉพาะรางเสียง (Audio Track) จากไฟล์ MP4 แยกอิสระจาก ExoPlayer
 * ถอดรหัสล่วงหน้าด้วยความเร็วสูง (20x-40x), รวมช่องเสียงเป็น Mono,
 * แปลง Sample Rate เป็น 16kHz Float PCM [-1.0f..1.0f] และตัดท่อนเสียงพูดส่งให้ SenseVoice
 */
class Mp4PcmLookAheadExtractor(
    private val context: Context,
    private val maxLookAheadMs: Long = 45_000L
) {
    companion object {
        private const val TARGET_SAMPLE_RATE = 16_000
        private const val CODEC_TIMEOUT_US = 10_000L
        private const val ENERGY_THRESHOLD = 0.012f
        private const val MIN_SPEECH_MS = 350L
        private const val MAX_SEGMENT_MS = 8_000L
        private const val SILENCE_HANGOVER_MS = 380L
    }

    fun extractSpeechSegments(
        uri: Uri,
        startPositionMs: Long,
        playbackPositionProvider: () -> Long
    ): Flow<SpeechSegment> = flow {
        val pfd = context.contentResolver.openFileDescriptor(uri, "r")
            ?: throw IllegalArgumentException("ไม่สามารถเปิดไฟล์วิดีโอจาก URI: $uri")

        val extractor = MediaExtractor()
        var codec: MediaCodec? = null

        try {
            extractor.setDataSource(pfd.fileDescriptor)
            val audioTrackIndex = findAudioTrack(extractor)
            if (audioTrackIndex < 0) return@flow

            extractor.selectTrack(audioTrackIndex)
            val trackFormat = extractor.getTrackFormat(audioTrackIndex)
            val mime = trackFormat.getString(MediaFormat.KEY_MIME) ?: return@flow

            // กระโดดไปยังเวลาที่ผู้ใช้กำลังดูหรือเพิ่งกด Seek ทันที
            if (startPositionMs > 0L) {
                extractor.seekTo(startPositionMs * 1_000L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            }

            var sampleRate = trackFormat.getIntegerOrDefault(MediaFormat.KEY_SAMPLE_RATE, 44_100)
            var channelCount = trackFormat.getIntegerOrDefault(MediaFormat.KEY_CHANNEL_COUNT, 2)
            var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT

            codec = MediaCodec.createDecoderByType(mime).apply {
                configure(trackFormat, null, null, 0)
                start()
            }

            val bufferInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var segmentIndex = 0

            // ตัวสะสมเสียงพูด 16kHz Mono สำหรับตัดส่งให้ SenseVoice
            val speechAccumulator = FloatArrayList(TARGET_SAMPLE_RATE * 10)
            var segmentStartMs = -1L
            var lastVoiceActiveMs = -1L
            var currentDecodedMs = startPositionMs

            while (!outputDone) {
                currentCoroutineContext().ensureActive()

                // คุมระยะ Look-Ahead ไม่ให้ถอดล่วงหน้าไกลเกิน 45 วินาที เพื่อประหยัดแบตและ RAM
                val playerPosMs = playbackPositionProvider()
                if (currentDecodedMs - playerPosMs > maxLookAheadMs) {
                    delay(250L)
                    continue
                }

                // 1. ป้อนข้อมูลเสียงบีบอัด (เช่น AAC) จาก MP4 เข้า MediaCodec
                if (!inputDone) {
                    val inputIndex = codec.dequeueInputBuffer(CODEC_TIMEOUT_US)
                    if (inputIndex >= 0) {
                        val inputBuffer = codec.getInputBuffer(inputIndex)!!
                        val sampleSize = extractor.readSampleData(inputBuffer, 0)
                        if (sampleSize < 0) {
                            codec.queueInputBuffer(
                                inputIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            inputDone = true
                        } else {
                            val presentationTimeUs = extractor.sampleTime
                            codec.queueInputBuffer(
                                inputIndex, 0, sampleSize, presentationTimeUs, 0
                            )
                            extractor.advance()
                        }
                    }
                }

                // 2. ดึงข้อมูลเสียงดิบ (PCM) ออกจาก MediaCodec
                val outputIndex = codec.dequeueOutputBuffer(bufferInfo, CODEC_TIMEOUT_US)
                when {
                    outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val newFormat = codec.outputFormat
                        sampleRate = newFormat.getIntegerOrDefault(MediaFormat.KEY_SAMPLE_RATE, sampleRate)
                        channelCount = newFormat.getIntegerOrDefault(MediaFormat.KEY_CHANNEL_COUNT, channelCount)
                        pcmEncoding = newFormat.getIntegerOrDefault(
                            MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT
                        )
                    }

                    outputIndex >= 0 -> {
                        val outputBuffer = codec.getOutputBuffer(outputIndex)
                        val ptsMs = bufferInfo.presentationTimeUs / 1_000L
                        currentDecodedMs = ptsMs

                        // ข้ามเฟรมที่อยู่ก่อนจุดกด Seek เล็กน้อย (เนื่องจาก SEEK_TO_PREVIOUS_SYNC)
                        if (outputBuffer != null && bufferInfo.size > 0 && ptsMs >= startPositionMs) {
                            outputBuffer.position(bufferInfo.offset)
                            outputBuffer.limit(bufferInfo.offset + bufferInfo.size)

                            val monoSource = decodeAndDownmixToMono(
                                buffer = outputBuffer,
                                sizeBytes = bufferInfo.size,
                                channelCount = channelCount,
                                pcmEncoding = pcmEncoding
                            )
                            val pcm16k = resampleLinear(monoSource, sampleRate, TARGET_SAMPLE_RATE)

                            if (pcm16k.isNotEmpty()) {
                                val rms = computeRms(pcm16k)
                                val chunkDurationMs = (pcm16k.size * 1_000L) / TARGET_SAMPLE_RATE
                                val isSpeech = rms >= ENERGY_THRESHOLD

                                if (isSpeech) {
                                    if (segmentStartMs < 0L) segmentStartMs = ptsMs
                                    lastVoiceActiveMs = ptsMs + chunkDurationMs
                                    speechAccumulator.addAll(pcm16k)
                                } else if (segmentStartMs >= 0L) {
                                    speechAccumulator.addAll(pcm16k)
                                }

                                val accumulatedMs = (speechAccumulator.size * 1_000L) / TARGET_SAMPLE_RATE
                                val silenceElapsedMs = (ptsMs + chunkDurationMs) - lastVoiceActiveMs

                                val shouldFlushBySilence = segmentStartMs >= 0L && silenceElapsedMs >= SILENCE_HANGOVER_MS
                                val shouldFlushByMaxLen = segmentStartMs >= 0L && accumulatedMs >= MAX_SEGMENT_MS

                                if (shouldFlushBySilence || shouldFlushByMaxLen) {
                                    if (accumulatedMs >= MIN_SPEECH_MS) {
                                        emit(
                                            SpeechSegment(
                                                index = ++segmentIndex,
                                                startMs = segmentStartMs,
                                                endMs = segmentStartMs + accumulatedMs,
                                                pcm16kMono = speechAccumulator.toFloatArray()
                                            )
                                        )
                                    }
                                    speechAccumulator.clear()
                                    segmentStartMs = -1L
                                }
                            }
                        }

                        codec.releaseOutputBuffer(outputIndex, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                }
            }

            // ส่งก้อนเสียงพูดท้ายคลิปที่ค้างอยู่
            val remainingMs = (speechAccumulator.size * 1_000L) / TARGET_SAMPLE_RATE
            if (segmentStartMs >= 0L && remainingMs >= MIN_SPEECH_MS) {
                emit(
                    SpeechSegment(
                        index = ++segmentIndex,
                        startMs = segmentStartMs,
                        endMs = segmentStartMs + remainingMs,
                        pcm16kMono = speechAccumulator.toFloatArray()
                    )
                )
            }
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
            runCatching { pfd.close() }
        }
    }.flowOn(Dispatchers.IO)

    private fun findAudioTrack(extractor: MediaExtractor): Int {
        for (i in 0 until extractor.trackCount) {
            val format = extractor.getTrackFormat(i)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("audio/")) return i
        }
        return -1
    }

    private fun decodeAndDownmixToMono(
        buffer: ByteBuffer,
        sizeBytes: Int,
        channelCount: Int,
        pcmEncoding: Int
    ): FloatArray {
        val safeChannels = channelCount.coerceAtLeast(1)
        val ordered = buffer.slice().order(ByteOrder.LITTLE_ENDIAN)

        return if (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
            val floatBuf = ordered.asFloatBuffer()
            val frameCount = (sizeBytes / 4) / safeChannels
            FloatArray(frameCount) { frame ->
                var sum = 0f
                for (ch in 0 until safeChannels) {
                    sum += floatBuf.get(frame * safeChannels + ch)
                }
                (sum / safeChannels).coerceIn(-1f, 1f)
            }
        } else {
            val shortBuf = ordered.asShortBuffer()
            val frameCount = (sizeBytes / 2) / safeChannels
            FloatArray(frameCount) { frame ->
                var sum = 0f
                for (ch in 0 until safeChannels) {
                    sum += shortBuf.get(frame * safeChannels + ch) / 32768f
                }
                (sum / safeChannels).coerceIn(-1f, 1f)
            }
        }
    }

    private fun resampleLinear(input: FloatArray, srcRate: Int, dstRate: Int): FloatArray {
        if (input.isEmpty() || srcRate == dstRate) return input
        val ratio = srcRate.toDouble() / dstRate.toDouble()
        val outLength = (input.size / ratio).toInt().coerceAtLeast(1)
        return FloatArray(outLength) { i ->
            val srcPos = i * ratio
            val idx0 = srcPos.toInt().coerceIn(0, input.lastIndex)
            val idx1 = (idx0 + 1).coerceIn(0, input.lastIndex)
            val frac = (srcPos - idx0).toFloat()
            input[idx0] * (1f - frac) + input[idx1] * frac
        }
    }

    private fun computeRms(samples: FloatArray): Float {
        if (samples.isEmpty()) return 0f
        var sumSq = 0.0
        for (s in samples) sumSq += (s * s).toDouble()
        return sqrt(sumSq / samples.size).toFloat()
    }

    private fun MediaFormat.getIntegerOrDefault(key: String, default: Int): Int =
        if (containsKey(key)) getInteger(key) else default
}

private class FloatArrayList(initialCapacity: Int = 16_000) {
    private var data = FloatArray(initialCapacity)
    var size: Int = 0
        private set

    fun addAll(items: FloatArray) {
        if (size + items.size > data.size) {
            var newCap = data.size * 2
            while (newCap < size + items.size) newCap *= 2
            data = data.copyOf(newCap)
        }
        System.arraycopy(items, 0, data, size, items.size)
        size += items.size
    }

    fun toFloatArray(): FloatArray = data.copyOf(size)

    fun clear() {
        size = 0
    }
}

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
import kotlin.math.sqrt

data class SpeechSegment(
    val index: Int,
    val startMs: Long,
    val endMs: Long,
    val pcm16kMono: FloatArray
)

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
        val pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: return@flow
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null

        try {
            extractor.setDataSource(pfd.fileDescriptor)
            val audioTrackIndex = (0 until extractor.trackCount).firstOrNull { idx ->
                extractor.getTrackFormat(idx).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return@flow

            extractor.selectTrack(audioTrackIndex)
            val trackFormat = extractor.getTrackFormat(audioTrackIndex)
            val mime = trackFormat.getString(MediaFormat.KEY_MIME) ?: return@flow

            if (startPositionMs > 0L) {
                extractor.seekTo(startPositionMs * 1_000L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            }

            var sampleRate = if (trackFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44_100
            var channelCount = if (trackFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
            var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT

            codec = MediaCodec.createDecoderByType(mime).apply {
                configure(trackFormat, null, null, 0)
                start()
            }

            val bufferInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var segmentIndex = 0
            val acc = FloatArrayList(TARGET_SAMPLE_RATE * 10)
            var segStartMs = -1L
            var lastActiveMs = -1L
            var currentDecodedMs = startPositionMs

            while (!outputDone) {
                currentCoroutineContext().ensureActive()
                if (currentDecodedMs - playbackPositionProvider() > maxLookAheadMs) {
                    delay(250L)
                    continue
                }

                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(CODEC_TIMEOUT_US)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)!!
                        val sampleSize = extractor.readSampleData(inBuf, 0)
                        if (sampleSize < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(bufferInfo, CODEC_TIMEOUT_US)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val fmt = codec.outputFormat
                        if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) sampleRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channelCount = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        if (fmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) pcmEncoding = fmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                    }
                    outIdx >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        val ptsMs = bufferInfo.presentationTimeUs / 1_000L
                        currentDecodedMs = ptsMs

                        if (outBuf != null && bufferInfo.size > 0 && ptsMs >= startPositionMs) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            val mono = downmixToMono(outBuf, bufferInfo.size, channelCount, pcmEncoding)
                            val pcm16k = resampleLinear(mono, sampleRate, TARGET_SAMPLE_RATE)

                            if (pcm16k.isNotEmpty()) {
                                val rms = computeRms(pcm16k)
                                val durMs = (pcm16k.size * 1_000L) / TARGET_SAMPLE_RATE
                                if (rms >= ENERGY_THRESHOLD) {
                                    if (segStartMs < 0L) segStartMs = ptsMs
                                    lastActiveMs = ptsMs + durMs
                                    acc.addAll(pcm16k)
                                } else if (segStartMs >= 0L) {
                                    acc.addAll(pcm16k)
                                }

                                val accMs = (acc.size * 1_000L) / TARGET_SAMPLE_RATE
                                val silenceMs = (ptsMs + durMs) - lastActiveMs
                                if (segStartMs >= 0L && (silenceMs >= SILENCE_HANGOVER_MS || accMs >= MAX_SEGMENT_MS)) {
                                    if (accMs >= MIN_SPEECH_MS) {
                                        emit(SpeechSegment(++segmentIndex, segStartMs, segStartMs + accMs, acc.toFloatArray()))
                                    }
                                    acc.clear()
                                    segStartMs = -1L
                                }
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
                    }
                }
            }

            val remMs = (acc.size * 1_000L) / TARGET_SAMPLE_RATE
            if (segStartMs >= 0L && remMs >= MIN_SPEECH_MS) {
                emit(SpeechSegment(++segmentIndex, segStartMs, segStartMs + remMs, acc.toFloatArray()))
            }
        } finally {
            runCatching { codec?.stop(); codec?.release() }
            runCatching { extractor.release() }
            runCatching { pfd.close() }
        }
    }.flowOn(Dispatchers.IO)

    private fun downmixToMono(buf: ByteBuffer, sizeBytes: Int, channels: Int, encoding: Int): FloatArray {
        val chCount = channels.coerceAtLeast(1)
        val le = buf.slice().order(ByteOrder.LITTLE_ENDIAN)
        return if (encoding == AudioFormat.ENCODING_PCM_FLOAT) {
            val fb = le.asFloatBuffer()
            val frames = (sizeBytes / 4) / chCount
            FloatArray(frames) { f ->
                var s = 0f
                for (c in 0 until chCount) s += fb.get(f * chCount + c)
                (s / chCount).coerceIn(-1f, 1f)
            }
        } else {
            val sb = le.asShortBuffer()
            val frames = (sizeBytes / 2) / chCount
            FloatArray(frames) { f ->
                var s = 0f
                for (c in 0 until chCount) s += sb.get(f * chCount + c) / 32768f
                (s / chCount).coerceIn(-1f, 1f)
            }
        }
    }

    private fun resampleLinear(input: FloatArray, srcRate: Int, dstRate: Int): FloatArray {
        if (input.isEmpty() || srcRate == dstRate) return input
        val ratio = srcRate.toDouble() / dstRate.toDouble()
        val outLen = (input.size / ratio).toInt().coerceAtLeast(1)
        return FloatArray(outLen) { i ->
            val pos = i * ratio
            val i0 = pos.toInt().coerceIn(0, input.lastIndex)
            val i1 = (i0 + 1).coerceIn(0, input.lastIndex)
            val frac = (pos - i0).toFloat()
            input[i0] * (1f - frac) + input[i1] * frac
        }
    }

    private fun computeRms(samples: FloatArray): Float {
        var sq = 0.0
        for (s in samples) sq += (s * s).toDouble()
        return sqrt(sq / samples.size).toFloat()
    }
}

private class FloatArrayList(cap: Int = 16_000) {
    private var arr = FloatArray(cap)
    var size: Int = 0
        private set

    fun addAll(src: FloatArray) {
        if (size + src.size > arr.size) {
            var nc = arr.size * 2
            while (nc < size + src.size) nc *= 2
            arr = arr.copyOf(nc)
        }
        System.arraycopy(src, 0, arr, size, src.size)
        size += src.size
    }

    fun toFloatArray(): FloatArray = arr.copyOf(size)
    fun clear() { size = 0 }
}

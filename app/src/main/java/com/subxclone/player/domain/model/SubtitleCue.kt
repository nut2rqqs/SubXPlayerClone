package com.subxclone.player.domain.model

import java.io.File
import java.util.Locale

data class SubtitleCue(
    val id: Int,
    val startMs: Long,
    val endMs: Long,
    val sourceText: String,
    val translatedText: String? = null
)

object SrtCacheManager {
    fun exportToSrt(cues: List<SubtitleCue>, outputFile: File) {
        val text = buildString {
            cues.sortedBy { it.startMs }.forEachIndexed { idx, cue ->
                appendLine(idx + 1)
                appendLine("${formatTime(cue.startMs)} --> ${formatTime(cue.endMs)}")
                appendLine(cue.translatedText ?: cue.sourceText)
                appendLine()
            }
        }
        outputFile.writeText(text)
    }

    private fun formatTime(ms: Long): String {
        val h = ms / 3_600_000
        val m = (ms % 3_600_000) / 60_000
        val s = (ms % 60_000) / 1_000
        val milli = ms % 1_000
        return String.format(Locale.US, "%02d:%02d:%02d,%03d", h, m, s, milli)
    }
}

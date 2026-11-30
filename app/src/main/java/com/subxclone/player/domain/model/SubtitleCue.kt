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

enum class SubtitleDisplayMode(val label: String) {
    DUAL("2 ภาษา (ไทย+CJK)"),
    THAI_ONLY("ไทยล้วน"),
    SOURCE_ONLY("ต้นฉบับ CJK"),
    OFF("ปิดซับ")
}

object SrtCacheManager {
    fun exportToSrt(cues: List<SubtitleCue>, outputFile: File) {
        val text = buildString {
            cues.sortedBy { it.startMs }.forEachIndexed { idx, cue ->
                appendLine(idx + 1)
                appendLine("${formatTime(cue.startMs)} --> ${formatTime(cue.endMs)}")
                appendLine(cue.translatedText ?: cue.sourceText)
                appendLine(cue.sourceText)
                appendLine()
            }
        }
        outputFile.writeText(text)
    }

    fun loadFromSrt(file: File): List<SubtitleCue> {
        if (!file.exists()) return emptyList()
        val blocks = file.readText().trim().split(Regex("\r?\n\r?\n"))
        val list = mutableListOf<SubtitleCue>()
        blocks.forEachIndexed { index, block ->
            val lines = block.lines().map { it.trim() }.filter { it.isNotEmpty() }
            if (lines.size >= 3 && lines[1].contains("-->")) {
                val parts = lines[1].split("-->")
                val start = parseTime(parts[0].trim())
                val end = parseTime(parts[1].trim())
                val trans = lines[2]
                val src = if (lines.size >= 4) lines[3] else trans
                list.add(SubtitleCue(start.toInt(), start, end, src, trans))
            }
        }
        return list
    }

    private fun formatTime(ms: Long): String {
        val h = ms / 3_600_000
        val m = (ms % 3_600_000) / 60_000
        val s = (ms % 60_000) / 1_000
        val milli = ms % 1_000
        return String.format(Locale.US, "%02d:%02d:%02d,%03d", h, m, s, milli)
    }

    private fun parseTime(raw: String): Long = runCatching {
        val clean = raw.replace(',', ':')
        val p = clean.split(':')
        p[0].toLong() * 3_600_000L + p[1].toLong() * 60_000L + p[2].toLong() * 1_000L + p[3].toLong()
    }.getOrDefault(0L)
}

package moe.antimony.hoshi.features.sasayaki

import java.nio.charset.StandardCharsets

object SasayakiParser {
    fun parseCues(data: ByteArray): List<SasayakiCue> =
        String(data, StandardCharsets.UTF_8)
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .trim()
            .split(Regex("""\n(?:[\t ]*\n)+"""))
            .mapIndexedNotNull { index, block ->
                val lines = block.lines()
                if (lines.size < 3 || !lines[1].contains("-->")) return@mapIndexedNotNull null
                val times = lines[1].split("-->", limit = 2)
                if (times.size != 2) return@mapIndexedNotNull null
                val startTime = parseTimestamp(times[0]) ?: return@mapIndexedNotNull null
                val endTime = parseTimestamp(times[1]) ?: return@mapIndexedNotNull null
                if (endTime < startTime) return@mapIndexedNotNull null
                SasayakiCue(
                    id = index.toString(),
                    startTime = startTime,
                    endTime = endTime,
                    text = lines.drop(2).joinToString("\n").trim(),
                )
            }.sortedBy { it.startTime }

    private fun parseTimestamp(timestamp: String): Double? {
        val parts = timestamp.trim().replace(',', '.').split(':')
        if (parts.size != 3) return null
        val hours = parts[0].toDoubleOrNull() ?: return null
        val minutes = parts[1].toDoubleOrNull() ?: return null
        val seconds = parts[2].toDoubleOrNull() ?: return null
        if (hours < 0 || minutes !in 0.0..<60.0 || seconds !in 0.0..<60.0) return null
        return (hours * 3600.0 + minutes * 60.0 + seconds).takeIf { it.isFinite() }
    }
}

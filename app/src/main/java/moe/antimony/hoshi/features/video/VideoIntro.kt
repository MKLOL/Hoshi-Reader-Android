package moe.antimony.hoshi.features.video

/** Music captions must bracket the entire opening. A lyric, a gap, or a time estimate alone is unsafe. */
internal data class VideoIntro(val startMs: Long, val endMs: Long, val nextSpeechMs: Long) {
    data class Offer(val revision: Long, val target: Long)

    /** Suppress only a stale frame from this exact skip. A timing correction may move the end. */
    fun offer(position: Long, delay: Long, duration: Long, revision: Long, skipped: Offer?): Offer? =
        target(position, delay, duration)?.let { Offer(revision, it) }?.takeUnless { it == skipped }

    fun target(position: Long, delay: Long, duration: Long): Long? {
        if (position < 0 || duration < 180_000 || delay !in -600_000L..600_000L) return null
        val start = startMs + delay
        val target = endMs + delay
        if (start !in -2_000L..minOf(480_000L, (duration * 0.4).toLong()) ||
            position !in start until target || target > duration - 60_000L || nextSpeechMs + delay >= duration
        ) return null
        return target
    }

    companion object {
        const val OFFER_MS = 10_000L

        private val opening = Regex("[♪♫♬♩🎵🎶][~～〜]+")
        private val closing = Regex("[~～〜]+[♪♫♬♩🎵🎶]")

        private fun VideoCue.marker(pattern: Regex) = endMs - startMs in 1L..15_000L &&
            text.length <= 64 && text.toByteArray().size <= 64 &&
            pattern.matches(text.filterNot { it.isWhitespace() || it == '\uFE0E' || it == '\uFE0F' })

        fun detect(cues: List<VideoCue>): VideoIntro? {
            var previousEnd = 0L
            for (i in 0 until cues.size - 2) {
                val first = cues[i]
                if (first.startMs > 480_000L) break
                val clear = previousEnd <= first.startMs
                previousEnd = maxOf(previousEnd, first.endMs)
                if (!clear || !first.marker(opening)) continue
                val last = cues[i + 1]
                if (last.startMs < first.endMs || !last.marker(closing) ||
                    last.endMs - first.startMs !in 70_000L..110_000L ||
                    cues[i + 2].startMs < last.endMs || cues.last().endMs - last.endMs < 60_000L
                ) continue
                val speech = cues.subList(i + 2, cues.size).firstOrNull { it.text.any(Char::isLetterOrDigit) } ?: break
                return VideoIntro(first.startMs, last.endMs, speech.startMs)
            }
            return null
        }
    }
}

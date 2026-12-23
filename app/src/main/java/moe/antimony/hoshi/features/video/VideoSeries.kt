package moe.antimony.hoshi.features.video

import java.text.Normalizer

/** Display metadata only. Never use show names to identify, move or fetch a file. */
internal data class VideoSeries(val show: String, val season: Int? = null, val episode: Int? = null) {
    val key get() = Normalizer.normalize(show.lowercase(), Normalizer.Form.NFC)

    fun isValid() = show.isNotBlank() && show.trim() == show && show.encodeToByteArray().size <= 256 &&
        show.none { it.isISOControl() || it.category == CharCategory.FORMAT } &&
        (season == null || season in 0..9999) && (episode == null || episode in 0..9999)
}

// A show name can contain a number of its own ("Mob Psycho 100 - S01E01"), so an explicit episode
// marker wins over a dashed number, and either wins over the first bare number in the title.
private val numberedTitles = listOf(
    """(?:s(\d{1,4})[ ._-]*)?e(?:p(?:isode)?)?[ ._-]*(\d{1,4})""" to "[ ._-]+",
    """()(\d{1,3})""" to """ +[-–—] +""",
    """()(\d{1,3})""" to "[ ._-]+",
).map { (number, separator) ->
    Regex("""^(.+?)$separator$number(?:[ ._-]+.*)?$""", RegexOption.IGNORE_CASE)
}

// Unmodified v1 uploads use the filename. An explicit empty name opts a movie out.
internal fun videoSeries(title: String, show: String? = null, season: Int? = null, episode: Int? = null): VideoSeries? {
    if (show != null) return VideoSeries(show, season, episode).takeIf { it.isValid() }
    val match = numberedTitles.firstNotNullOfOrNull { it.matchEntire(title.trim()) } ?: return null
    val (name, s, number) = match.destructured
    return VideoSeries(name.trim(), s.toIntOrNull(), number.toIntOrNull()).takeIf { it.isValid() }
}

// Bonus clips and movies belong below the numbered run, even for multi-season shows.
private fun <T> episodeOrder(series: (T) -> VideoSeries?) = compareBy<T>(
    { series(it)?.episode == null }, { series(it)?.season ?: 1 }, { series(it)?.episode },
)

internal data class VideoFolder<T>(val name: String?, val key: String, val episodes: List<T>)

internal fun <T> videoFolders(items: List<T>, series: (T) -> VideoSeries?): List<VideoFolder<T>> =
    items.groupBy { series(it)?.key.orEmpty() }.map { (key, entries) ->
        val ordered = if (key.isEmpty()) entries else entries.sortedWith(episodeOrder(series))
        VideoFolder(series(entries.first())?.show, key, ordered)
    }

/** A download is not proof of watching. Use the furthest started episode as the cursor. */
internal fun suggestedEpisode(entries: List<CloudVideo>, movies: List<VideoMovie>): CloudVideo? {
    val local = movies.associateBy { it.id }
    val episodes = entries.filter { it.series?.episode != null }.ifEmpty { entries }
    if (episodes.any { it.historyUnavailable }) return null
    val ordered = episodes.sortedWith(episodeOrder(CloudVideo::series))
    fun position(item: CloudVideo) = if (item.updatedAtMs > 0) item.positionMs else local[item.id]?.positionMs ?: item.positionMs
    val last = ordered.indexOfLast { position(it) > 0 }
    if (last >= 0) {
        val current = ordered[last]
        val duration = current.durationMs.takeIf { it > 0 } ?: local[current.id]?.durationMs ?: 0L
        val finished = duration > 0 && (position(current) >= duration - 1000 || position(current) >= duration * 0.95)
        if (!finished && local[current.id]?.playable != true) return current
    }
    return ordered.drop(last + 1).firstOrNull { local[it.id]?.playable != true }
}

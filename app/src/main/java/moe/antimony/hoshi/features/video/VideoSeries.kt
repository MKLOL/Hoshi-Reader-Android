package moe.antimony.hoshi.features.video

import java.text.Collator
import java.text.Normalizer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import moe.antimony.hoshi.core.shared.HoshiCore

/** Display metadata only. Never use show names to identify, move or fetch a file. */
internal data class VideoSeries(val show: String, val season: Int? = null, val episode: Int? = null) {
    val key get() = composed(show.lowercase())

    fun isValid() = show.isNotBlank() && show.trim() == show && show.encodeToByteArray().size <= 256 &&
        show.none { it.isISOControl() || it.category == CharCategory.FORMAT } &&
        (season == null || season in 0..9999) && (episode == null || episode in 0..9999)
}

// Unmodified v1 uploads use the filename. An explicit empty name opts a movie out.
internal fun videoSeries(title: String, show: String? = null, season: Int? = null, episode: Int? = null): VideoSeries? =
    if (show != null) VideoSeries(show, season, episode).takeIf { it.isValid() } else VideoNames.series(title)

/** Reads shows and episodes from file names, with the rules of the shared core. */
internal object VideoNames {
    @Serializable
    private class Found(val show: String, val season: Int? = null, val episode: Int? = null)

    // A row asks for its name again each time it is drawn.
    private val known = object : LinkedHashMap<String, VideoSeries?>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, VideoSeries?>) = size > 4096
    }

    /** What the name says on its own. "Show 12" can also be a film, so it says nothing without neighbours. */
    fun series(title: String): VideoSeries? = synchronized(known) {
        if (title !in known) known[title] = read(listOf(title), emptyList()).single()
        known[title]
    }

    /** Names of one list are each other's neighbours: "Show 12" is an episode beside "Show 11". */
    fun <T> neighbours(items: List<T>, title: (T) -> String, show: (T) -> String?): Map<String, VideoSeries?> {
        val titles = items.filter { show(it) == null }.map(title).distinct()
        return titles.zip(read(titles, items.mapNotNull(show).distinct())).toMap()
    }

    /** Places in the list of files. */
    @Serializable
    class SubtitleFiles(val japanese: Int? = null, val translation: Int? = null, val other: Int? = null)

    @Serializable
    private class Matches(val roles: List<String?> = emptyList(), val videos: List<SubtitleFiles> = emptyList())

    /** `Video.translated.srt` holds a translation, never Japanese subtitles. */
    fun isTranslation(file: String) = match(emptyList(), listOf(file)).roles.firstOrNull() == "translation"

    /**
     * The best Japanese file and the translation for each video, by their names alone. A file marked with
     * another language, as in `Video.en.srt`, is neither.
     */
    fun subtitleFiles(videos: List<String>, files: List<String>): List<SubtitleFiles> = match(videos, files).videos

    /**
     * A display name is not a file ID. Decide ownership for the whole batch before opening
     * any sidecar. Null means an ambiguous pair, so neither half may be attached by name.
     */
    fun automaticSubtitles(videos: List<String>, files: List<String>): List<SubtitleFiles?> {
        val matches = subtitleFiles(videos, files)
        val owners = matches.flatMap { listOfNotNull(it.japanese, it.translation) }.groupingBy { it }.eachCount()
        val names = files.map { composed(it).lowercase() }
        val copies = names.groupingBy { it }.eachCount()
        fun ambiguous(index: Int?) = index != null && (owners[index] != 1 || copies[names[index]] != 1)
        return matches.map { match -> match.takeUnless { ambiguous(it.japanese) || ambiguous(it.translation) } }
    }

    private fun match(videos: List<String>, files: List<String>): Matches {
        val request = buildJsonObject {
            put("videos", Json.encodeToJsonElement(videos.map(::composed)))
            // A provider's display name can hold a slash. It is not a path.
            put("files", Json.encodeToJsonElement(files.map { composed(it).replace('/', '_') }))
        }
        return try {
            HoshiCore.call("videos.subtitle-files", request, Matches.serializer())
        } catch (_: IllegalStateException) {
            Matches() // Never expected. Then no file matches.
        }
    }

    /** The likely answer for a form that a person can correct, also where the name alone does not say. */
    fun likely(title: String): VideoSeries? = read(listOf(title), emptyList(), doubtful = true).single()

    private fun read(titles: List<String>, shows: List<String>, doubtful: Boolean = false): List<VideoSeries?> {
        if (titles.isEmpty()) return emptyList()
        val request = buildJsonObject {
            put("titles", Json.encodeToJsonElement(titles.map(::composed)))
            put("shows", Json.encodeToJsonElement(shows.map(::composed)))
            put("doubtful", doubtful)
        }
        return try {
            HoshiCore.call("videos.episodes", request, ListSerializer(Found.serializer().nullable))
                .map { found -> found?.let { VideoSeries(it.show, it.season, it.episode) }?.takeIf(VideoSeries::isValid) }
                .also { check(it.size == titles.size) }
        } catch (_: IllegalStateException) {
            titles.map { null } // Never expected. Videos without a show stay in the list by their title.
        }
    }
}

/** [decided] is false when neither a person nor the names say whether the video belongs to a show. */
internal class UploadSuggestion(val series: VideoSeries?, val decided: Boolean)

/** The show and episode to start an upload with, from Book Sync, this device and the names in both. */
internal fun uploadSuggestion(movie: VideoMovie, entries: List<CloudVideo>, movies: List<VideoMovie>): UploadSuggestion {
    val existing = entries.firstOrNull { it.id == movie.id }
    val known = if (existing == null) movie.series else existing.series
    if (known != null) return UploadSuggestion(known, decided = true)
    if (if (existing == null) movie.standalone else existing.show != null) return UploadSuggestion(null, decided = true)
    // This device may hold only one episode of a show whose others are in Book Sync.
    val rows = entries.map { it.title to (it.show ?: it.series?.show) } +
        movies.filter { it.id != movie.id }.map { it.title to if (it.standalone) "" else it.series?.show } + (movie.title to null)
    val series = VideoNames.neighbours(rows, { it.first }, { it.second })[movie.title]
    return UploadSuggestion(series, decided = series != null)
}

/**
 * Names from a Mac can store ガ as two characters. The shared core compares names as they are given. A name
 * cut in the middle of an emoji cannot be sent to it at all, so the half that is left becomes a "?".
 */
internal fun composed(name: String): String = Normalizer.normalize(String(name.toByteArray()), Normalizer.Form.NFC)

/** Typing a name must find it however it is stored. */
internal fun videoMatches(text: String, query: String) = composed(text).contains(composed(query), true)

private val digits = Regex("[0-9]+")

/** Like the iOS list, "Movie 2" comes before "Movie 10". */
internal fun <T> videoTitleOrder(title: (T) -> String): Comparator<T> {
    val order = Collator.getInstance()
    fun key(item: T) = digits.replace(title(item)) { it.value.trimStart('0').padStart(20, '0') }
    return Comparator { a, b -> order.compare(key(a), key(b)) }
}

// Bonus clips and movies belong below the numbered run, even for multi-season shows.
private fun <T> episodeOrder(series: (T) -> VideoSeries?) = compareBy<T>(
    { series(it)?.episode == null }, { series(it)?.season ?: 1 }, { series(it)?.episode },
)

internal data class VideoFolder<T>(val name: String?, val key: String, val episodes: List<T>)

internal fun <T> videoFolders(
    items: List<T>, title: (T) -> String = { "" }, series: (T) -> VideoSeries?,
): List<VideoFolder<T>> {
    val order = episodeOrder(series).then(videoTitleOrder(title))
    return items.groupBy { series(it)?.key.orEmpty() }.map { (key, entries) ->
        val ordered = if (key.isEmpty()) entries else entries.sortedWith(order)
        VideoFolder(series(ordered.first())?.show, key, ordered)
    }.sortedWith(compareBy<VideoFolder<T>> { it.key.isEmpty() }.then(videoTitleOrder { it.key }))
}

/**
 * A download is not proof of watching. Use the furthest started episode as the cursor.
 * Suggest nothing while part of the show's history is unknown. Specials follow the seasons.
 * Bonus clips have no number, so they neither advance the cursor nor hold it back.
 */
internal fun suggestedEpisode(entries: List<CloudVideo>, movies: List<VideoMovie>): CloudVideo? {
    val local = movies.associateBy { it.id }
    val numbered = entries.filter { it.series?.episode != null }.ifEmpty { entries }
    if (numbered.any { !it.historyKnown }) return null
    val ordered = numbered.sortedWith(episodeOrder(CloudVideo::series))
    fun position(item: CloudVideo) = if (item.updatedAtMs > 0) item.positionMs else local[item.id]?.positionMs ?: item.positionMs
    fun missing(item: CloudVideo) = local[item.id]?.playable != true
    fun List<CloudVideo>.unstarted() = drop(indexOfLast { position(it) > 0 } + 1)
    val last = ordered.indexOfLast { position(it) > 0 }
    if (last >= 0) {
        val current = ordered[last]
        val duration = current.durationMs.takeIf { it > 0 } ?: local[current.id]?.durationMs ?: 0L
        val finished = duration > 0 && (position(current) >= duration - 1000 || position(current) >= duration * 0.95)
        if (!finished && missing(current)) return current
    }
    val (specials, episodes) = ordered.partition { it.series?.season == 0 }
    return episodes.unstarted().firstOrNull(::missing) ?: specials.unstarted().firstOrNull(::missing)
}

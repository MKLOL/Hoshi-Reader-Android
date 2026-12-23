package moe.antimony.hoshi.features.video

/** Videos on this device. The edition without the player keeps them but cannot open them. */
internal data class StoredVideos(val count: Int, val bytes: Long)

internal suspend fun VideoRepository.storedVideos(): StoredVideos? {
    val movies = try {
        list()
    } catch (_: VideoException) {
        return null
    }
    val files = movies.flatMap { listOfNotNull(it.file, it.source, it.translation) }
    return if (movies.isEmpty()) null else StoredVideos(movies.size, files.sumOf { it.length() })
}

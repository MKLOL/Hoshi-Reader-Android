package moe.antimony.hoshi.features.podcasts

import moe.antimony.hoshi.features.sync.http.HttpSyncSettings

typealias PodcastEpisode = moe.sui.booksync.PodcastEpisode
internal typealias PodcastWorkerStatus = moe.sui.booksync.PodcastWorkerStatus
internal typealias PodcastShow = moe.sui.booksync.PodcastShow
internal typealias PodcastGeneration = moe.sui.booksync.PodcastGeneration
internal typealias PodcastCatalogue = moe.sui.booksync.PodcastCatalogue

/** Attempts left before the server refuses Prepare, or null when the server did not say. */
internal fun podcastAttemptsLeft(maxFailures: Int?, failureCount: Int): Int? =
    maxFailures?.let { (it - failureCount).coerceAtLeast(0) }

internal fun podcastNeedsAdministrator(episode: PodcastEpisode, maxFailures: Int?): Boolean =
    episode.status == "failed" && (!episode.retryable || podcastAttemptsLeft(maxFailures, episode.failureCount) == 0)

/**
 * Server-supplied text as one bounded line, or null when there is nothing to show. Unicode
 * separators, control and format characters (ideographic space, zero-width joiners, bidi
 * overrides) collapse too, so a sentence cannot reorder or hide the text around it.
 */
internal fun podcastDisplayText(text: String?): String? =
    text?.replace(Regex("[\\p{Z}\\p{Cc}\\p{Cf}]+"), " ")?.trim()?.take(300)?.takeIf { it.isNotEmpty() }

/**
 * Progress worth drawing for this episode, or null to fall back to an indeterminate wait.
 * A record for another episode, a dead worker or a nonsensical count is never drawn: an
 * invented bar is worse than an honest spinner.
 */
internal fun podcastProgressFor(
    generating: PodcastGeneration?,
    episodeId: String,
    worker: PodcastWorkerStatus?,
    secondsSinceReceived: Long = 0,
): PodcastGeneration? = generating
    ?.takeIf { it.episode == episodeId && it.total >= 1 && worker?.alive != false }
    ?.takeIf { (it.ageSeconds ?: 0) >= 0 && (it.ageSeconds ?: 0).toLong() + secondsSinceReceived.coerceAtLeast(0) < 90 }
    ?.let { it.copy(percent = it.percent.coerceIn(0, 100), done = it.done.coerceIn(0, it.total)) }

/** The worker banner appears when the worker is down or recorded start-up problems. */
internal fun podcastWorkerNeedsAttention(status: PodcastWorkerStatus?): Boolean =
    status != null && (!status.alive || status.problems.isNotEmpty())

/** Download outcome codes the worker reports (see [DownloadProblem]); prose lives in resources. */
internal fun podcastDownloadReasonRes(code: String): Int? = when (code) {
    "account_changed" -> moe.antimony.hoshi.R.string.podcasts_reason_account_changed
    "content_type" -> moe.antimony.hoshi.R.string.podcasts_reason_content_type
    "empty" -> moe.antimony.hoshi.R.string.podcasts_reason_empty
    "too_large" -> moe.antimony.hoshi.R.string.podcasts_reason_too_large
    "incomplete" -> moe.antimony.hoshi.R.string.podcasts_reason_incomplete
    "save_failed" -> moe.antimony.hoshi.R.string.podcasts_reason_save_failed
    "transcript_invalid" -> moe.antimony.hoshi.R.string.podcasts_reason_transcript_invalid
    else -> null
}

/** A chip has to stay readable, so a show name gets far less room than an error sentence. */
private const val MAX_SHOW_NAME = 60

/** Shows whose name and id are safe to display, in the server's order. */
internal fun podcastVisibleShows(shows: List<PodcastShow>): List<PodcastShow> =
    shows.filter { it.id.isNotBlank() }.mapNotNull { show ->
        podcastDisplayText(show.name)?.take(MAX_SHOW_NAME)?.let { show.copy(name = it) }
    }

enum class PodcastLength(val minSeconds: Int, val maxSeconds: Int) {
    All(1, Int.MAX_VALUE), Short(1, 600), Medium(601, 1200), Long(1201, Int.MAX_VALUE);
    /** An unknown duration (missing or non-positive) is listed under [All] only. */
    fun includes(episode: PodcastEpisode) =
        if (episode.durationSeconds <= 0) this == All else episode.durationSeconds in minSeconds..maxSeconds
}

/** Names shared between the repository, worker, service, view and activity. */
internal object PodcastKeys {
    const val ACCESS_PREFS = "podcast-access"
    const val VALIDATED_ACCOUNT = "validatedAccount"
    const val POSITIONS_PREFS = "podcast-positions"
    const val OPEN_EXTRA = "openPodcasts"
    const val EPISODE_TAG_PREFIX = "episode-"
    /** Tags a transcript download; deliberately not under [EPISODE_TAG_PREFIX]. */
    const val TRANSCRIPT_TAG_PREFIX = "transcript-"
    const val PROGRESS_PERCENT = "percent"
    const val INPUT_ACCOUNT = "account"
    const val INPUT_EPISODE = "episode"
    /** What a download fetches: the lesson (default) or [KIND_TRANSCRIPT]. */
    const val INPUT_KIND = "kind"
    const val KIND_TRANSCRIPT = "transcript"
    /** Why a download finally failed, for the episode row. */
    const val OUTPUT_REASON = "reason"
    fun accountTag(account: String) = "podcast-$account"
    fun workName(account: String, episode: String) = "podcast-$account-$episode"
    fun transcriptWorkName(account: String, episode: String) = "podcast-$account-$episode-transcript"
}

internal fun podcastAccount(settings: HttpSyncSettings): String =
    moe.sui.booksync.httpSyncCacheIdentity(settings.baseUrl, settings.bearerToken)

internal fun validPodcastId(value: String) = moe.sui.booksync.validPodcastId(value)

internal fun podcastResumePosition(savedMs: Long, durationSeconds: Double?): Long =
    if (savedMs < 0 || (durationSeconds != null && savedMs >= (durationSeconds * 1000).toLong() - 1000)) 0 else savedMs

package moe.antimony.hoshi.features.podcasts

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import moe.antimony.hoshi.features.sync.http.HttpSyncSettings
import moe.antimony.hoshi.features.sync.http.HttpSyncSettingsRepository
import moe.antimony.hoshi.features.video.MediaStudyKind
import moe.antimony.hoshi.features.video.VideoStudy
import moe.antimony.hoshi.features.video.VideoStudyStore

/** Whether podcasts can be opened, and if not, what the user can do about it. */
internal enum class PodcastConnection { NotSetUp, Checking, Unreachable, Refused, Available }

/**
 * A server that answered will answer the same again: it has no podcasts, does not take this token, or
 * its address cannot be used for them. Anything else may be over by the next attempt.
 */
internal fun podcastConnectionAfter(error: Exception): PodcastConnection =
    if (error is IllegalArgumentException || error is PodcastHttpException && error.status in listOf(401, 403, 404)) {
        PodcastConnection.Refused
    } else {
        PodcastConnection.Unreachable
    }

internal class PodcastRepository(
    private val context: Context,
    private val settingsRepository: HttpSyncSettingsRepository,
    private val foreground: kotlinx.coroutines.flow.StateFlow<Boolean>,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val validation = context.getSharedPreferences(PodcastKeys.ACCESS_PREFS, Context.MODE_PRIVATE)
    val api = PodcastApi.shared
    val files = PodcastFiles(context)
    val study by lazy {
        val store = VideoStudyStore.get(context, MediaStudyKind.Podcast)
        PodcastStudy { item -> VideoStudy(item, store::enqueue, { store.revision }) }
    }
    private val _access = MutableStateFlow(false)
    val access = _access.asStateFlow()
    private val _connection = MutableStateFlow(PodcastConnection.Checking)
    val connection = _connection.asStateFlow()
    private val retries = Channel<Unit>(Channel.CONFLATED)
    /** The validated account fingerprint, or null; the playback service only serves this account's files. */
    private val _account = MutableStateFlow<String?>(null)
    val account = _account.asStateFlow()
    @Volatile var credentials = HttpSyncSettings(baseUrl = "", bearerToken = "")
        private set
    val workManager = WorkManager.getInstance(context)

    init {
        scope.launch(Dispatchers.IO) {
            settingsRepository.settings.map { it.copy(lastSyncedAt = null, useV3Sync = true) }
                .distinctUntilChanged().collectLatest { settings ->
                    val old = credentials
                    credentials = settings
                    val cachedAccount = settings.takeIf { it.isConfigured }?.let(::podcastAccount)
                    _access.value = cachedAccount != null && validation.getString(PodcastKeys.VALIDATED_ACCOUNT, null) == cachedAccount
                    _account.value = cachedAccount.takeIf { _access.value }
                    _connection.value = when {
                        cachedAccount == null -> PodcastConnection.NotSetUp
                        _access.value -> PodcastConnection.Available
                        else -> PodcastConnection.Checking
                    }
                    // Cold startup must leave persisted downloads eligible to resume.
                    if (old.isConfigured) {
                        workManager.cancelAllWorkByTag(PodcastKeys.accountTag(podcastAccount(old)))
                        context.stopService(Intent(context, PodcastPlaybackService::class.java))
                    }
                    if (settings.isConfigured) foreground.collectLatest { visible ->
                        if (!visible) return@collectLatest
                        while (true) {
                            try {
                                _access.value = api.access(settings)
                                _account.value = if (_access.value) podcastAccount(settings) else null
                                if (_access.value) {
                                    validation.edit().putString(PodcastKeys.VALIDATED_ACCOUNT, podcastAccount(settings)).apply()
                                    // Only a pair the server just accepted retires the others' lessons: an
                                    // unvalidated edit of the token (typed one character at a time) or a
                                    // transient rejection must never delete anything.
                                    files.pruneExcept(podcastAccount(settings))
                                }
                                if (_access.value) _connection.value = PodcastConnection.Available else invalidate()
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                if (error is PodcastHttpException && error.status in listOf(401, 403)) invalidate()
                                // Keep an already validated account usable during temporary offline periods.
                                else Log.w(TAG, "Podcast access check failed (${error.javaClass.simpleName})")
                                if (!_access.value) _connection.value = podcastConnectionAfter(error)
                            }
                            withTimeoutOrNull(60_000) { retries.receive() }
                        }
                    }
                }
        }
    }

    companion object {
        private const val TAG = "PodcastRepository"
        fun getInstance(context: Context): PodcastRepository =
            (context.applicationContext as moe.antimony.hoshi.HoshiApplication).podcastRepository
    }

    /** Asks an unreachable server again now, instead of within the next minute. */
    fun retry() {
        _connection.compareAndSet(PodcastConnection.Unreachable, PodcastConnection.Checking)
        retries.trySend(Unit)
    }

    /**
     * The server rejected or disabled the token: stop playback and downloads and hide the tab.
     * Files stay: a rejection can be transient (proxy, maintenance, a flag flipped back) and are
     * unusable without validation anyway; another account validating is what removes them.
     */
    fun invalidate() {
        _access.value = false
        _account.value = null
        _connection.value = if (credentials.isConfigured) PodcastConnection.Refused else PodcastConnection.NotSetUp
        validation.edit().remove(PodcastKeys.VALIDATED_ACCOUNT).apply()
        context.stopService(Intent(context, PodcastPlaybackService::class.java))
        if (credentials.isConfigured) workManager.cancelAllWorkByTag(PodcastKeys.accountTag(podcastAccount(credentials)))
    }

    /** The lesson, or with [transcript] the original recording and its timed transcript. */
    suspend fun download(episode: PodcastEpisode, transcript: Boolean = false): Unit = withContext(Dispatchers.IO) {
        val settings = credentials
        val account = this@PodcastRepository.account.value ?: return@withContext
        if (!access.value || account != podcastAccount(settings) || !validPodcastId(episode.id)) return@withContext
        files.rememberDownload(account, episode)
        if (settings != credentials || account != this@PodcastRepository.account.value) return@withContext
        val request = OneTimeWorkRequestBuilder<PodcastDownloadWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).setRequiresStorageNotLow(true).build())
            .setInputData(workDataOf(
                PodcastKeys.INPUT_ACCOUNT to account, PodcastKeys.INPUT_EPISODE to episode.id,
                PodcastKeys.INPUT_KIND to if (transcript) PodcastKeys.KIND_TRANSCRIPT else null,
            ))
            .addTag(PodcastKeys.accountTag(account))
            .addTag((if (transcript) PodcastKeys.TRANSCRIPT_TAG_PREFIX else PodcastKeys.EPISODE_TAG_PREFIX) + episode.id).build()
        val name = if (transcript) PodcastKeys.transcriptWorkName(account, episode.id) else PodcastKeys.workName(account, episode.id)
        workManager.enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, request)
    }
}
